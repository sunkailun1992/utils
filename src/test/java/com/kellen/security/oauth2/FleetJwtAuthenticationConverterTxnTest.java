package com.kellen.security.oauth2;

import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import com.kellen.security.SecurityUser;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.SignedContextCodec;
import com.kellen.security.txn.TxnSecurityContextSource;
import com.kellen.security.txn.TxnTokenDeniedException;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenServiceClient;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenSessions;
import com.kellen.security.txn.TxnTokenUnavailableException;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextModes;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 资源服务器凭事务令牌取业务上下文（计划任务 8）：不是 off 时，带 {@code user_id} 的访问令牌先开本请求的事务令牌会话（入站
 * {@code Txn-Token} 头按取舍 10 核对，通过就沿用），再经 {@link TxnSecurityContextSource} 取 user 签的业务上下文，会话随认证结果
 * 交给上下文过滤器。入站头不通过：strict 回 403“事务令牌无效”，permissive 记“本该拒绝”后自己申请；令牌服务明确拒绝沿用现有 403
 * 文案；技术故障 strict 回 503（记一次 rejected 与一行 ERROR），permissive 退回 resolve。
 */
@ExtendWith(OutputCaptureExtension.class)
class FleetJwtAuthenticationConverterTxnTest {

    private static final String METRIC = "fleet.user.context.decisions";

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    /** 外部请求的访问令牌原文（申请事务令牌时换出去的主体令牌）。 */
    private static final String ACCESS_TOKEN = "access-token-of-u1";

    /** 策略表里要求用户上下文的接口，调用方是 ai：ai 是申请方（{@code fleet.rpc}），user 不是。 */
    private static final String REQUIRED = "com.kellen.rpc.rag.RagRetrievalRpcService";

    /** 判定日志里资源服务器一侧的标记。 */
    private static final String RESOURCE_SERVER = "（http，resource-server）";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final MutableClock clock = new MutableClock(NOW);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final SignedContextCodec codec = new SignedContextCodec(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);

    private final StubUserContextRpcService userContext = new StubUserContextRpcService();

    private final StubSecurityContextRpcService resolve = new StubSecurityContextRpcService();

    private final RecordingClient client = new RecordingClient();

    private MockHttpServletRequest request;

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        Metrics.globalRegistry.add(registry);
        userContext.answer(signed("t1"));
        resolve.linkedUser("u1", "kc-1", List.of("perm:read"));
        newRequest();
    }

    @AfterEach
    void stop() {
        Metrics.globalRegistry.remove(registry);
        SecurityStartupModes.resetForTests();
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
        CanaryContext.clear();
    }

    /**
     * off：照旧走 resolve，不申请令牌，也不看入站头（不验证、不计数）。
     */
    @Test
    void offKeepsTheResolvePathAndNeverAcquires() {
        request.addHeader(TxnTokens.HTTP_HEADER, "not-a-token");

        FleetAuthenticationToken token = fleet(converter("off").convert(jwt()));

        assertThat(token.isActive()).isTrue();
        assertThat(token.getUser().getUsername()).isEqualTo("u1-name");
        assertThat(resolve.calls()).containsExactly("u1|null");
        assertThat(client.requests()).isEmpty();
        assertThat(userContext.boundSessions()).isEmpty();
        assertThat(total()).isZero();
    }

    /**
     * off：resolve 暂不可用照旧回 503，不记用户上下文判定（指标与日志都是第三期之前的样子）。
     */
    @Test
    void offRecordsNothingWhenResolveIsUnavailable(CapturedOutput output) {
        resolve.failWith(new RpcException(RpcException.TIMEOUT_EXCEPTION, "调 user 超时"));

        assertThatThrownBy(() -> converter("off").convert(jwt())).isInstanceOf(FleetSecurityContextUnavailableException.class);

        assertThat(total()).isZero();
        assertThat(decisionLines(output, "ERROR")).isEmpty();
        assertThat(client.requests()).isEmpty();
    }

    /**
     * strict：取的是 user 签的业务上下文；申请带访问令牌原文、租户头、来源地址、入口方式与灰度快照；会话随认证结果交出去，
     * 调 user 时绑在线程上的就是它。
     */
    @Test
    void strictLoadsTheSignedContextAndCarriesTheSession() {
        request.addHeader(FleetJwtAuthenticationConverter.TENANT_HEADER, "t1");
        request.setRemoteAddr("192.0.2.10");
        CanaryContext.Snapshot canary = new CanaryContext.Snapshot(new CanaryGrant("probe", "gray", NOW.plusSeconds(30)), "synthetic-grant");
        CanaryContext.set(canary);

        FleetAuthenticationToken token = fleet(converter("strict").convert(jwt()));

        assertThat(token.isActive()).isTrue();
        assertThat(token.getUser().getUsername()).isEqualTo("name-u1");
        assertThat(token.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("a:b");
        assertThat(resolve.calls()).isEmpty();
        TxnTokenSession session = token.txnSession().orElseThrow();
        assertThat(userContext.boundSessions()).singleElement().satisfies(bound -> assertThat(bound).containsSame(session));
        assertThat(client.requests()).singleElement().satisfies(sent -> {
            assertThat(sent.subjectToken()).isEqualTo(ACCESS_TOKEN);
            assertThat(sent.requestedTenantId()).isEqualTo("t1");
            assertThat(sent.clientIp()).isEqualTo("192.0.2.10");
            assertThat(sent.transport()).isEqualTo("http");
            assertThat(sent.canary()).isSameAs(canary);
        });
        assertThat(session.token()).isEqualTo(client.issued().getFirst());
        assertThat(total()).isZero();
    }

    /**
     * 入站头属于同一用户（sub、idp_sub、租户都对得上，范围含 fleet.rpc）：沿用这张，不再申请；没有租户头时不核租户。放行计 allowed，
     * 不写日志。
     */
    @Test
    void inboundTxnTokenOfTheSameUserIsReused(CapturedOutput output) {
        for (String tenantHeader : new String[]{"t1", null}) {
            newRequest();
            String inbound = tokens.mint(claims -> claims.claim(TxnTokens.TXN, "txn-inbound"));
            request.addHeader(TxnTokens.HTTP_HEADER, inbound);
            if (tenantHeader != null) {
                request.addHeader(FleetJwtAuthenticationConverter.TENANT_HEADER, tenantHeader);
            }

            FleetAuthenticationToken token = fleet(converter("strict").convert(jwt()));

            assertThat(token.isActive()).as("租户头 %s", tenantHeader).isTrue();
            TxnTokenSession session = token.txnSession().orElseThrow();
            assertThat(session.token()).isEqualTo(inbound);
            assertThat(session.acquired()).isFalse();
            assertThat(userContext.boundSessions().getLast()).containsSame(session);
        }
        assertThat(client.requests()).isEmpty();
        assertThat(count("allowed", "allowed")).isEqualTo(2.0);
        assertThat(decisionLines(output, "WARN")).isEmpty();
    }

    /**
     * 入站头的 sub 不是访问令牌的 user_id，或 idp_sub 不是访问令牌的 sub：strict 回 403“事务令牌无效”，不申请、不取上下文；
     * permissive 记“本该拒绝”，忽略这个头，自己申请。
     */
    @Test
    void inboundTxnTokenOfAnotherUserIsRejected() throws IOException {
        List<Consumer<JWTClaimsSet.Builder>> others = List.of(
                claims -> claims.subject("u2"),
                claims -> claims.claim(TxnTokens.TRANSACTION_CONTEXT, Map.of(TxnTokens.TENANT_ID, "t1", TxnTokens.IDP_SUBJECT, "kc-2")));
        for (Consumer<JWTClaimsSet.Builder> other : others) {
            newRequest();
            request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(other));

            FleetAuthenticationToken token = fleet(converter("strict").convert(jwt()));

            assertRejected(token);
        }
        assertThat(client.requests()).isEmpty();
        assertThat(userContext.boundSessions()).isEmpty();
        assertThat(count("rejected", "subject_mismatch")).isEqualTo(2.0);

        assertPermissiveAcquiresItsOwn(tokens.mint(others.getFirst()), null, "subject_mismatch");
    }

    /**
     * 租户头 t2、入站令牌的租户 t1：同上，原因 tenant_mismatch；permissive 自己申请时带的是租户头的 t2。
     */
    @Test
    void inboundTxnTokenOfAnotherTenantIsRejected() throws IOException {
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> {
        }));
        request.addHeader(FleetJwtAuthenticationConverter.TENANT_HEADER, "t2");

        assertRejected(fleet(converter("strict").convert(jwt())));
        assertThat(client.requests()).isEmpty();
        assertThat(count("rejected", "tenant_mismatch")).isEqualTo(1.0);

        userContext.answer(signed("t2"));
        assertPermissiveAcquiresItsOwn(tokens.mint(claims -> {
        }), "t2", "tenant_mismatch");
        assertThat(client.requests().getLast().requestedTenantId()).isEqualTo("t2");
    }

    /**
     * 入站令牌只有 fleet.context：不能沿用（取舍 10 要求含 fleet.rpc），原因 insufficient_scope。
     */
    @Test
    void inboundContextOnlyTokenIsNotReused() throws IOException {
        String contextOnly = tokens.mint(claims -> claims.claim(TxnTokens.SCOPE, TxnTokens.SCOPE_CONTEXT));
        request.addHeader(TxnTokens.HTTP_HEADER, contextOnly);

        assertRejected(fleet(converter("strict").convert(jwt())));
        assertThat(client.requests()).isEmpty();
        assertThat(count("rejected", "insufficient_scope")).isEqualTo(1.0);

        assertPermissiveAcquiresItsOwn(contextOnly, null, "insufficient_scope");
    }

    /**
     * 入站头验不了签（公钥集合暂不可用）是技术故障：strict 按业务上下文暂不可用回 503，记一次 rejected（keys_unavailable）与一行
     * ERROR；permissive 记“本该拒绝”后自己申请。
     */
    @Test
    void inboundTxnTokenThatCannotBeVerifiedIs503InStrict(CapturedOutput output) {
        JWKSource<SecurityContext> down = (selector, context) -> {
            throw new KeySourceException("公钥集合暂不可用");
        };
        String inbound = tokens.mint(claims -> {
        });
        request.addHeader(TxnTokens.HTTP_HEADER, inbound);

        assertThatThrownBy(() -> converter("strict", "ai", new FleetOAuth2Properties(), down).convert(jwt()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(count("rejected", "keys_unavailable")).isEqualTo(1.0);
        assertThat(client.requests()).isEmpty();
        assertThat(decisionLines(output, "ERROR")).singleElement().asString()
                .contains("原因 keys_unavailable（KeySourceException）");

        newRequest();
        request.addHeader(TxnTokens.HTTP_HEADER, inbound);
        FleetAuthenticationToken token = fleet(converter("permissive", "ai", new FleetOAuth2Properties(), down).convert(jwt()));
        assertThat(token.isActive()).isTrue();
        assertThat(token.txnSession().orElseThrow().acquired()).isTrue();
        assertThat(count("would_reject", "keys_unavailable")).isEqualTo(1.0);
        assertThat(decisionLines(output, "WARN")).singleElement().asString()
                .contains("本该拒绝")
                .contains("原因 keys_unavailable（KeySourceException）");
        assertThat(output.getAll()).doesNotContain(inbound);
    }

    /**
     * 没有事务令牌验证器（公钥集合没配上）：格式对的入站头验不了，按公钥集合暂不可用处理（strict 503，ERROR 不带起因；permissive
     * 本该拒绝后自己申请）；空白的头仍按格式不对回 403，不当成本服务的故障。
     */
    @Test
    void withoutAVerifierInboundHeadersCannotBeVerified(CapturedOutput output) throws IOException {
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> {
        }));
        assertThatThrownBy(() -> converter("strict", "ai", new FleetOAuth2Properties(), null, client).convert(jwt()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(count("rejected", "keys_unavailable")).isEqualTo(1.0);
        assertThat(decisionLines(output, "ERROR")).singleElement().asString().contains("原因 keys_unavailable（-）");

        newRequest();
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> {
        }));
        FleetAuthenticationToken own = fleet(converter("permissive", "ai", new FleetOAuth2Properties(), null, client).convert(jwt()));
        assertThat(own.txnSession().orElseThrow().acquired()).isTrue();
        assertThat(count("would_reject", "keys_unavailable")).isEqualTo(1.0);

        newRequest();
        request.addHeader(TxnTokens.HTTP_HEADER, " ");
        assertRejected(fleet(converter("strict", "ai", new FleetOAuth2Properties(), null, client).convert(jwt())));
        assertThat(count("rejected", "malformed")).isEqualTo(1.0);
        assertThat(client.requests()).hasSize(1);
    }

    /**
     * 公钥来源抛了意外的运行时异常（不是 KeySourceException）：同样按公钥集合暂不可用，strict 回 503、ERROR 写起因的类名，
     * 异常不漏出认证流程。
     */
    @Test
    void anUnexpectedVerifierFailureIsTreatedAsKeysUnavailable(CapturedOutput output) {
        JWKSource<SecurityContext> broken = (selector, context) -> {
            throw new IllegalStateException("公钥来源坏了");
        };
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> {
        }));

        assertThatThrownBy(() -> converter("strict", "ai", new FleetOAuth2Properties(), broken).convert(jwt()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(count("rejected", "keys_unavailable")).isEqualTo(1.0);
        assertThat(decisionLines(output, "ERROR")).singleElement().asString()
                .contains("原因 keys_unavailable（IllegalStateException）");
    }

    /**
     * 没有令牌服务客户端（内部 HTTP 没配上）：会话拿不到令牌，strict 按业务上下文暂不可用回 503，permissive 退回 resolve；
     * 不在认证时抛别的异常。
     */
    @Test
    void withoutATokenServiceClientNoTokenIsAcquired() {
        assertThatThrownBy(() -> converter("strict", "ai", new FleetOAuth2Properties(), verifier(tokens.jwkSource()), null)
                .convert(jwt())).isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(count("rejected", "context_unavailable")).isEqualTo(1.0);

        FleetAuthenticationToken token = fleet(converter("permissive", "ai", new FleetOAuth2Properties(), verifier(tokens.jwkSource()),
                null).convert(jwt()));

        assertThat(token.getUser().getUsername()).isEqualTo("u1-name");
        assertThat(token.txnSession()).contains(TxnTokenSession.unavailable());
        assertThat(count("would_reject", "context_unavailable")).isEqualTo(1.0);
    }

    /**
     * 同一请求带了两个 {@code Txn-Token} 头，或头是空白：按格式不对（malformed）拒绝，不挑其中一个用。
     */
    @Test
    void repeatedOrBlankTxnTokenHeadersAreRejected() throws IOException {
        String valid = tokens.mint(claims -> {
        });
        request.addHeader(TxnTokens.HTTP_HEADER, valid);
        request.addHeader(TxnTokens.HTTP_HEADER, valid);
        assertRejected(fleet(converter("strict").convert(jwt())));

        newRequest();
        request.addHeader(TxnTokens.HTTP_HEADER, " ");
        assertRejected(fleet(converter("strict").convert(jwt())));

        assertThat(count("rejected", "malformed")).isEqualTo(2.0);
        assertThat(client.requests()).isEmpty();
    }

    /**
     * 令牌服务明确拒绝（账号停用）：两档都用现有的 403 文案，不退回 resolve，不记判定。
     */
    @Test
    void ttsDenialUsesTheExisting403Messages() throws IOException {
        client.failWith(new TxnTokenDeniedException("invalid_request", "user_disabled"));

        for (String mode : List.of("strict", "permissive")) {
            FleetAuthenticationToken token = fleet(converter(mode).convert(jwt()));

            assertThat(token.getStatus()).as(mode).isEqualTo(SecurityContextResult.Status.DISABLED);
            assertThat(token.isActive()).isFalse();
            assertThat(deniedBody(token)).contains("账号已停用");
        }
        assertThat(resolve.calls()).isEmpty();
        assertThat(total()).isZero();
    }

    /**
     * 令牌服务暂不可用：strict 抛暂不可用（503），rejected 只计一次，只有一行 ERROR，不含令牌；permissive 结果来自 resolve，
     * would_reject 计一次，一行 WARN。
     */
    @Test
    void ttsTechnicalFailureIs503InStrictAndFallsBackInPermissive(CapturedOutput output) {
        client.failWith(new TxnTokenUnavailableException("令牌服务暂不可用"));

        assertThatThrownBy(() -> converter("strict").convert(jwt())).isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(count("rejected", "context_unavailable")).isEqualTo(1.0);
        assertThat(total()).isEqualTo(1.0);
        assertThat(decisionLines(output, "ERROR")).singleElement().asString()
                .contains("txn -")
                .contains("原因 context_unavailable（TxnTokenUnavailableException）");
        assertThat(decisionLines(output, "WARN")).isEmpty();

        FleetAuthenticationToken token = fleet(converter("permissive").convert(jwt()));

        assertThat(token.getUser().getUsername()).isEqualTo("u1-name");
        assertThat(resolve.calls()).containsExactly("u1|null");
        assertThat(count("would_reject", "context_unavailable")).isEqualTo(1.0);
        assertThat(total()).isEqualTo(2.0);
        assertThat(decisionLines(output, "WARN")).hasSize(1);
        assertThat(decisionLines(output, "ERROR")).hasSize(1);
        assertThat(output.getAll()).doesNotContain(ACCESS_TOKEN);
    }

    /**
     * 申请到令牌之后调 user 失败：ERROR 写这张令牌的 txn 与起因的类名，不写令牌。
     */
    @Test
    void strictContextFailureLogsTheTxnButNotTheToken(CapturedOutput output) {
        userContext.failWith(new RpcException(RpcException.TIMEOUT_EXCEPTION, "调 user 超时"));

        assertThatThrownBy(() -> converter("strict").convert(jwt())).isInstanceOf(FleetSecurityContextUnavailableException.class);

        String issued = client.issued().getFirst();
        assertThat(decisionLines(output, "ERROR")).singleElement().asString()
                .contains("txn txn-own-1")
                .contains("原因 context_unavailable（RpcException）");
        assertThat(output.getAll()).doesNotContain(issued).doesNotContain(ACCESS_TOKEN);
    }

    /**
     * 入口方式取 {@code X-Forwarded-Proto} 最后一个值（逗号分隔或多个头都算），没有这个头取请求的 scheme。
     */
    @Test
    void transportIsTheLastForwardedProtoOrTheScheme() {
        assertThat(transportFor(r -> r.addHeader("X-Forwarded-Proto", "http, https"))).isEqualTo("https");
        assertThat(transportFor(r -> {
            r.addHeader("X-Forwarded-Proto", "https");
            r.addHeader("X-Forwarded-Proto", "http");
        })).isEqualTo("http");
        assertThat(transportFor(r -> r.setScheme("https"))).isEqualTo("https");
        assertThat(transportFor(r -> {
        })).isEqualTo("http");
    }

    /**
     * 机器令牌照旧：不开会话，不看入站头。
     */
    @Test
    void machineTokensOpenNoSession() {
        FleetOAuth2Properties properties = new FleetOAuth2Properties();
        properties.setMachineClients(List.of("report-job"));
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> claims.subject("u2")));
        Jwt machine = Jwt.withTokenValue(ACCESS_TOKEN).header("alg", "RS256").subject("svc").claim("azp", "report-job").build();

        AbstractAuthenticationToken token = converter("strict", "ai", properties, tokens.jwkSource()).convert(machine);

        assertThat(token).isInstanceOf(MachineAuthenticationToken.class);
        assertThat(client.requests()).isEmpty();
        assertThat(userContext.boundSessions()).isEmpty();
        assertThat(total()).isZero();
    }

    /**
     * 本服务不是申请方（策略表里不是任何 required 行的调用方，如 user）：会话总是拿不到令牌，入站头不看、不计数。
     */
    /**
     * 沿用入站令牌而请求没带租户头：业务上下文按令牌里的租户取，不按缺省租户（{@code _} 键）取（终审 Important 6）。否则令牌租户
     * 不是缺省租户时，会把它的上下文写进各服务共用的 {@code _} 键，或读到缺省租户的上下文、被下游按 tenant_mismatch 拒绝。
     */
    @Test
    void aReusedInboundTokenWithoutATenantHeaderLoadsTheTokensTenant() {
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> claims.claim(TxnTokens.TRANSACTION_CONTEXT,
                Map.of(TxnTokens.TENANT_ID, "t2", TxnTokens.IDP_SUBJECT, "kc-1"))));
        List<String> tenants = new ArrayList<>();
        SecurityContextSource local = (userId, tenantId, session) -> {
            tenants.add(tenantId);
            return SecurityContextResult.ok(user("t2"));
        };
        UserContextModes modes = modes("strict");
        FleetJwtAuthenticationConverter converter = new FleetJwtAuthenticationConverter(new FleetOAuth2Properties(), local,
                new TxnTokenSessions(modes, verifier(tokens.jwkSource()), client, policy(), "ai"), modes);

        FleetAuthenticationToken token = fleet(converter.convert(jwt()));

        assertThat(token.isActive()).isTrue();
        assertThat(token.txnSession().orElseThrow().acquired()).as("沿用入站令牌，不申请").isFalse();
        assertThat(tenants).containsExactly("t2");
    }

    @Test
    void nonRequestersOpenNoSessionAndIgnoreTheHeader() {
        request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> claims.subject("u2")));
        List<TxnTokenSession> seen = new ArrayList<>();
        SecurityContextSource local = (userId, tenantId, session) -> {
            seen.add(session);
            return SecurityContextResult.ok(user("t1"));
        };
        UserContextModes modes = modes("strict");
        FleetJwtAuthenticationConverter converter = new FleetJwtAuthenticationConverter(new FleetOAuth2Properties(), local,
                new TxnTokenSessions(modes, verifier(tokens.jwkSource()), client, policy(), "user"), modes);

        FleetAuthenticationToken token = fleet(converter.convert(jwt()));

        assertThat(token.isActive()).isTrue();
        assertThat(seen).containsExactly(TxnTokenSession.unavailable());
        assertThat(client.requests()).isEmpty();
        assertThat(total()).isZero();
    }

    private void assertRejected(FleetAuthenticationToken token) throws IOException {
        assertThat(token.getStatus()).isEqualTo(SecurityContextResult.Status.TXN_TOKEN_REJECTED);
        assertThat(token.isActive()).isFalse();
        assertThat(token.getAuthorities()).isEmpty();
        assertThat(deniedBody(token)).contains("事务令牌无效");
    }

    /**
     * permissive：同样的入站头记一次“本该拒绝”，忽略它，自己申请一张，业务上下文照常取到。
     */
    private void assertPermissiveAcquiresItsOwn(String inbound, String tenantHeader, String reason) {
        newRequest();
        request.addHeader(TxnTokens.HTTP_HEADER, inbound);
        if (tenantHeader != null) {
            request.addHeader(FleetJwtAuthenticationConverter.TENANT_HEADER, tenantHeader);
        }
        int before = client.requests().size();

        FleetAuthenticationToken token = fleet(converter("permissive").convert(jwt()));

        assertThat(token.isActive()).isTrue();
        TxnTokenSession session = token.txnSession().orElseThrow();
        assertThat(session.acquired()).isTrue();
        assertThat(session.token()).isEqualTo(client.issued().getLast()).isNotEqualTo(inbound);
        assertThat(client.requests()).hasSize(before + 1);
        assertThat(count("would_reject", reason)).isEqualTo(1.0);
    }

    private String transportFor(Consumer<MockHttpServletRequest> setup) {
        newRequest();
        setup.accept(request);
        converter("strict").convert(jwt());
        return client.requests().getLast().transport();
    }

    /**
     * 统一错误处理给这个认证结果的 403 响应体。
     */
    private static String deniedBody(FleetAuthenticationToken token) throws IOException {
        SecurityContextHolder.getContext().setAuthentication(token);
        try {
            MockHttpServletResponse response = new MockHttpServletResponse();
            new FleetSecurityErrorHandler().handle(new MockHttpServletRequest(), response, new AccessDeniedException("denied"));
            assertThat(response.getStatus()).isEqualTo(403);
            return response.getContentAsString(StandardCharsets.UTF_8);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void newRequest() {
        request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private FleetJwtAuthenticationConverter converter(String mode) {
        return converter(mode, "ai", new FleetOAuth2Properties(), tokens.jwkSource());
    }

    /**
     * 每次新建：本地缓存是新的，结果只由本次输入决定（缓存时长配得很长，不因测试跑得慢而过期）。
     */
    private FleetJwtAuthenticationConverter converter(String mode, String serviceName, FleetOAuth2Properties properties,
                                                      JWKSource<SecurityContext> keys) {
        return converter(mode, serviceName, properties, verifier(keys), client);
    }

    /**
     * 同上，验证器与令牌服务客户端可以为空（没配上的情形）。
     */
    private FleetJwtAuthenticationConverter converter(String mode, String serviceName, FleetOAuth2Properties properties,
                                                      TxnTokenVerifier verifier, TxnTokenServiceClient tokenService) {
        UserContextModes modes = modes(mode);
        SecurityUserCache cache = new SecurityUserCache(null, Duration.ofDays(1), codec);
        SecurityContextSource source = new TxnSecurityContextSource(modes, cache, provider(UserContextRpcService.class, userContext),
                new ResolveSecurityContextSource(cache, provider(SecurityContextRpcService.class, resolve)));
        TxnTokenSessions sessions = new TxnTokenSessions(modes, verifier, tokenService, policy(), serviceName);
        return new FleetJwtAuthenticationConverter(properties, source, sessions, modes);
    }

    private TxnTokenVerifier verifier(JWKSource<SecurityContext> keys) {
        return new TxnTokenVerifier(keys, TestTxnTokens.TRUST_DOMAIN, clock);
    }

    private static RpcAccessPolicy policy() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain(TestTxnTokens.TRUST_DOMAIN);
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider("rag");
        rule.setCallers(List.of("ai"));
        rule.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        properties.setServices(Map.of(REQUIRED, rule));
        return new RpcAccessPolicy(() -> properties);
    }

    private static UserContextModes modes(String mode) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("modes", Map.of(UserContextModes.KEY, mode,
                "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
        return new UserContextModes(environment);
    }

    private static <T> ObjectProvider<T> provider(Class<T> type, T bean) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton(type.getSimpleName(), bean);
        return factory.getBeanProvider(type);
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue(ACCESS_TOKEN).header("alg", "RS256").subject("kc-1").claim("user_id", "u1").build();
    }

    private static FleetAuthenticationToken fleet(AbstractAuthenticationToken token) {
        assertThat(token).isInstanceOf(FleetAuthenticationToken.class);
        return (FleetAuthenticationToken) token;
    }

    private SignedSecurityContext signed(String tenantId) {
        return SignedSecurityContext.ok(codec.encode(user(tenantId), clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v1",
                tokens.signer()));
    }

    private static SecurityUser user(String tenantId) {
        return SecurityUser.builder().userId("u1").username("name-u1").tenantId(tenantId).authorities(List.of("a:b"))
                .enabled(true).tenantIds(List.of(tenantId)).idpSubject("kc-1").build();
    }

    /**
     * 本测试里资源服务器一侧的判定日志（按级别）：只认带“（http，resource-server）”的行，别的线程留下的输出不算。
     */
    private static List<String> decisionLines(CapturedOutput output, String level) {
        return output.getAll().lines().filter(line -> line.contains(RESOURCE_SERVER) && line.contains(" " + level + " ")).toList();
    }

    /**
     * 全局注册表是组合注册表：加入本测试的注册表时会把前面测试登记过的计数器（计数为 0）带进来，所以按计数之和断言。
     */
    private double total() {
        return registry.find(METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double count(String result, String reason) {
        Counter counter = registry.find(METRIC).tag("link", "http").tag("side", "resource-server").tag("service", "-")
                .tag("result", result).tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    /**
     * 记下申请的令牌服务客户端：签的令牌 txn 依次为 txn-own-1、txn-own-2……；登记了失败就抛它。
     */
    private final class RecordingClient implements TxnTokenServiceClient {

        private final List<TxnTokenRequest> requests = new CopyOnWriteArrayList<>();

        private final List<String> issued = new CopyOnWriteArrayList<>();

        private volatile RuntimeException failure;

        @Override
        public String request(TxnTokenRequest request) {
            requests.add(request);
            RuntimeException current = failure;
            if (current != null) {
                throw current;
            }
            String token = tokens.mint(claims -> claims.claim(TxnTokens.TXN, "txn-own-" + (issued.size() + 1)));
            issued.add(token);
            return token;
        }

        void failWith(RuntimeException failure) {
            this.failure = failure;
        }

        List<TxnTokenRequest> requests() {
            return List.copyOf(requests);
        }

        List<String> issued() {
            return List.copyOf(issued);
        }
    }
}
