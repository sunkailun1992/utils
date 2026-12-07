package com.kellen.config.dubbo.tls;

import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.UserContextModes;
import com.kellen.security.txn.VerifiedTxnToken;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.utils.context.TenantContextHolder;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.config.spring.extension.SpringExtensionInjector;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 提供方的事务令牌过滤器（设计第三期“提供方：验证与授权”；计划取舍 12）：读出并删掉 {@code txn-token} 附件；接口要求用户上下文时
 * 验令牌、核范围与发起方、核租户，绑定令牌，再取业务上下文、核方法权限码，写进用户与租户上下文，结束后恢复；不通过时 strict 拒绝、
 * permissive 记“本该拒绝”后不带用户上下文照常执行。
 */
@ExtendWith(OutputCaptureExtension.class)
class TxnTokenProviderFilterTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    /** 要求用户上下文、范围 {@code fleet.rpc}，{@code ping} 要求权限码 {@code test:ping}。 */
    private static final String PROBE = "com.kellen.test.ProbeRpcService";

    /** 要求用户上下文、范围 {@code fleet.rpc}（同生产策略表的 rag 检索接口）。 */
    private static final String RAG = "com.kellen.rpc.rag.RagRetrievalRpcService";

    /** 业务上下文接口：要求用户上下文、范围 {@code fleet.context}。 */
    private static final String CONTEXT = UserContextRpcService.class.getName();

    /** 表里有、但不要求用户上下文。 */
    private static final String PLAIN = "com.kellen.test.PlainRpcService";

    private static final SpiffeId AI = SpiffeId.parse("spiffe://github-dev/ai");

    private static final SpiffeId AI_AGENT = SpiffeId.parse("spiffe://github-dev/ai-agent");

    private static final SpiffeId MCP = SpiffeId.parse("spiffe://github-dev/mcp");

    private static final SpiffeId RAG_SERVICE = SpiffeId.parse("spiffe://github-dev/rag");

    private final TestPki pki = TestPki.create("github-dev");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final StubContextSource contexts = new StubContextSource();

    private final TxnTokenProviderFilter filter = new TxnTokenProviderFilter();

    private FrameworkModel framework;

    private ApplicationModel application;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        Metrics.globalRegistry.add(registry);
        install();
        filter.setTxnTokenVerifier(new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock));
        filter.setSecurityContextSource(contexts);
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
        DubboIdentityBridge.clear();
        SecurityStartupModes.resetForTests();
        RpcContext.removeServerAttachment();
        UserContextHolder.clear();
        TenantContextHolder.clear();
        framework.destroy();
    }

    @Test
    void strictRequiredWithoutTokenNeverReachesTheMethod() {
        filter.setUserContextModes(modes("strict"));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        assertThatThrownBy(() -> call(AI, invoker, invocation("read", null)))
                .isInstanceOfSatisfying(RpcException.class, e -> assertThat(e.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION))
                .hasMessageContaining("missing_token");

        assertThat(invoker.seen).isEmpty();
        assertThat(decisions(PROBE, "rejected", "missing_token")).isEqualTo(1);
    }

    @Test
    void permissiveRequiredWithoutTokenRunsWithoutAUserContext() {
        filter.setUserContextModes(modes("permissive"));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        call(AI, invoker, invocation("read", null));

        assertThat(invoker.seen).hasSize(1);
        assertThat(invoker.seen.getFirst().user()).isNull();
        assertThat(invoker.seen.getFirst().token()).isNull();
        assertThat(contexts.calls).isEmpty();
        assertThat(decisions(PROBE, "would_reject", "missing_token")).isEqualTo(1);
    }

    @Test
    void validTokenBindsUserAndTenantAndRestoresAfterwards() {
        filter.setUserContextModes(modes("strict"));
        String token = tokens.mint(claims -> claims.claim("txn", "txn-1"));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        call(AI, invoker, invocation("read", token));

        Seen seen = invoker.seen.getFirst();
        assertThat(seen.user().getUserId()).isEqualTo("u1");
        assertThat(seen.tenant()).isEqualTo("t1");
        assertThat(seen.token().txn()).isEqualTo("txn-1");
        assertThat(contexts.calls).containsExactly("u1/t1");
        assertThat(contexts.sessions.getFirst().token()).isEqualTo(token);
        assertThat(UserContextHolder.get()).isNull();
        assertThat(TenantContextHolder.getTenantId()).isNull();
        assertThat(TxnTokenContext.current()).isEmpty();
        assertThat(decisions(PROBE, "allowed", "allowed")).isEqualTo(1);
    }

    /** 放行只计数，不写日志（每次调用一行 WARN 会淹没真正的拒绝）。 */
    @Test
    void allowedCallsAreCountedButNotLogged(CapturedOutput output) {
        filter.setUserContextModes(modes("strict"));

        call(AI, new RecordingInvoker(PROBE), invocation("read", tokens.mint(claims -> {
        })));

        assertThat(decisions(PROBE, "allowed", "allowed")).isEqualTo(1);
        assertThat(output.getOut() + output.getErr()).doesNotContain("（rpc，provider）");
    }

    /** injvm 调用在调用方线程上执行：结束后恢复进来时的用户、租户与令牌，不是一律清掉。 */
    @Test
    void theCallersContextsAreRestoredAfterAnInProcessCall() {
        filter.setUserContextModes(modes("strict"));
        SecurityUser outer = user("u0", "t1", List.of());
        VerifiedTxnToken outerToken = verified(tokens.mint(claims -> claims.claim("txn", "txn-outer")));
        UserContextHolder.set(outer);
        TenantContextHolder.setTenantId("t1");
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        try (TxnTokenContext.Scope ignored = TxnTokenContext.bind(outerToken)) {
            call(AI, invoker, invocation("read", tokens.mint(claims -> claims.claim("txn", "txn-inner"))));

            assertThat(invoker.seen.getFirst().token().txn()).isEqualTo("txn-inner");
            assertThat(TxnTokenContext.current()).containsSame(outerToken);
        }
        assertThat(UserContextHolder.get()).isSameAs(outer);
        assertThat(TenantContextHolder.getTenantId()).isEqualTo("t1");
        assertThat(TxnTokenContext.current()).isEmpty();
    }

    @Test
    void attachmentTenantDifferentFromTheTokenIsRejected() {
        filter.setUserContextModes(modes("strict"));
        TenantContextHolder.setTenantId("t2");
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        assertThatThrownBy(() -> call(AI, invoker, invocation("read", tokens.mint(claims -> {
        })))).isInstanceOf(RpcException.class).hasMessageContaining("tenant_mismatch");

        assertThat(invoker.seen).isEmpty();
        assertThat(contexts.calls).isEmpty();
        assertThat(TenantContextHolder.getTenantId()).isEqualTo("t2");
        assertThat(decisions(PROBE, "rejected", "tenant_mismatch")).isEqualTo(1);
    }

    @Test
    void missingMethodAuthorityIsRejected() {
        filter.setUserContextModes(modes("strict"));
        String token = tokens.mint(claims -> {
        });
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        contexts.answer = (userId, tenant) -> SecurityContextResult.ok(user(userId, tenant, List.of("other:code")));
        assertThatThrownBy(() -> call(AI, invoker, invocation("ping", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("missing_authority");
        assertThat(invoker.seen).isEmpty();

        call(AI, invoker, invocation("read", token));
        assertThat(invoker.seen).hasSize(1);

        contexts.answer = (userId, tenant) -> SecurityContextResult.ok(user(userId, tenant, List.of("test:ping")));
        call(AI, invoker, invocation("ping", token));
        assertThat(invoker.seen).hasSize(2);
        assertThat(decisions(PROBE, "rejected", "missing_authority")).isEqualTo(1);
        assertThat(decisions(PROBE, "allowed", "allowed")).isEqualTo(2);
    }

    @Test
    void contextScopedTokenOnlyServesTheRequesterItself() {
        filter.setUserContextModes(modes("strict"));
        String token = tokens.mint(claims -> claims.claim("scope", "fleet.context").claim("req_wl", MCP.toString()));
        RecordingInvoker invoker = new RecordingInvoker(CONTEXT);

        call(MCP, invoker, invocation("current", token));
        assertThat(invoker.seen).hasSize(1);

        assertThatThrownBy(() -> call(RAG_SERVICE, invoker, invocation("current", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("requester_mismatch");
        assertThat(invoker.seen).hasSize(1);
        assertThat(decisions(CONTEXT, "rejected", "requester_mismatch")).isEqualTo(1);
    }

    @Test
    void rpcScopedTokenTravelsDownstream() {
        filter.setUserContextModes(modes("strict"));
        String token = tokens.mint(claims -> claims.claim("scope", "fleet.rpc").claim("req_wl", AI.toString()));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        call(AI_AGENT, invoker, invocation("read", token));

        assertThat(invoker.seen).hasSize(1);
        assertThat(invoker.seen.getFirst().user().getUserId()).isEqualTo("u1");
        assertThat(decisions(PROBE, "allowed", "allowed")).isEqualTo(1);
    }

    @Test
    void contextScopedTokenCannotCallAnRpcInterface() {
        filter.setUserContextModes(modes("strict"));
        String token = tokens.mint(claims -> claims.claim("scope", "fleet.context").claim("req_wl", AI.toString()));
        RecordingInvoker invoker = new RecordingInvoker(RAG);

        assertThatThrownBy(() -> call(AI, invoker, invocation("retrieve", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("insufficient_scope");

        assertThat(invoker.seen).isEmpty();
        assertThat(decisions(RAG, "rejected", "insufficient_scope")).isEqualTo(1);
    }

    @Test
    void contextInterfaceOnlyVerifiesAndBinds() {
        filter.setUserContextModes(modes("strict"));
        RecordingInvoker invoker = new RecordingInvoker(CONTEXT);

        call(AI, invoker, invocation("current", tokens.mint(claims -> claims.claim("txn", "txn-ctx"))));

        Seen seen = invoker.seen.getFirst();
        assertThat(seen.token().txn()).isEqualTo("txn-ctx");
        assertThat(seen.user()).isNull();
        assertThat(seen.tenant()).isNull();
        assertThat(contexts.calls).isEmpty();
        assertThat(TxnTokenContext.current()).isEmpty();
        assertThat(decisions(CONTEXT, "allowed", "allowed")).isEqualTo(1);
    }

    @Test
    void userDisabledSinceIssuanceIsRejected() {
        filter.setUserContextModes(modes("strict"));
        contexts.answer = (userId, tenant) -> SecurityContextResult.of(SecurityContextResult.Status.DISABLED);
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        assertThatThrownBy(() -> call(AI, invoker, invocation("read", tokens.mint(claims -> {
        })))).isInstanceOf(RpcException.class).hasMessageContaining("context_denied");

        assertThat(invoker.seen).isEmpty();
        assertThat(decisions(PROBE, "rejected", "context_denied")).isEqualTo(1);
    }

    /** 业务方法里读不到令牌：调用与服务端附件里都删了（不分大小写），{@code off} 也删，免得 Dubbo 把服务端附件带给下游。 */
    @Test
    void theAttachmentIsRemovedAfterReading() {
        RecordingInvoker invoker = new RecordingInvoker(PROBE);
        String token = tokens.mint(claims -> {
        });

        for (String mode : List.of("off", "strict")) {
            filter.setUserContextModes(modes(mode));
            Invocation invocation = invocation("read", token);
            RpcContext.getServerAttachment().setObjectAttachment("txn-token", token);
            RpcContext.getServerAttachment().setObjectAttachment("Txn-Token", token);

            call(AI, invoker, invocation);
        }

        assertThat(invoker.seen).hasSize(2).allSatisfy(seen -> {
            assertThat(seen.invocationTokens()).isEmpty();
            assertThat(seen.serverTokens()).isEmpty();
        });
        assertThat(invoker.seen.get(0).token()).isNull();
        assertThat(invoker.seen.get(1).token()).isNotNull();
    }

    @Test
    void rejectionLogsCarryTheTxnButNeverTheToken(CapturedOutput output) {
        filter.setUserContextModes(modes("strict"));
        TenantContextHolder.setTenantId("t2");
        String token = tokens.mint(claims -> claims.claim("txn", "txn-log-1"));

        assertThatThrownBy(() -> call(AI, new RecordingInvoker(PROBE), invocation("read", token))).isInstanceOf(RpcException.class);

        assertThat(output.getOut() + output.getErr()).contains("txn-log-1").contains(AI.toString()).contains(PROBE)
                .contains("tenant_mismatch");
        for (String segment : token.split("\\.")) {
            assertThat(output.getOut() + output.getErr()).doesNotContain(segment);
        }
    }

    /** {@code txn} 不是可打印 ASCII（比如带换行，能伪造日志行）：日志里写 {@code -}。 */
    @Test
    void anUnprintableTxnIsNotLogged(CapturedOutput output) {
        filter.setUserContextModes(modes("strict"));
        TenantContextHolder.setTenantId("t2");
        String token = tokens.mint(claims -> claims.claim("txn", "txn-forged\n用户上下文拒绝"));

        assertThatThrownBy(() -> call(AI, new RecordingInvoker(PROBE), invocation("read", token))).isInstanceOf(RpcException.class);

        assertThat(output.getOut() + output.getErr()).contains("tenant_mismatch").doesNotContain("txn-forged");
    }

    /** permissive 下验过令牌之后的核对不通过：照常执行，但什么都不绑定（令牌、用户、租户都不写）。 */
    @Test
    void permissiveFailuresAfterVerificationBindNothing() {
        filter.setUserContextModes(modes("permissive"));
        TenantContextHolder.setTenantId("t2");
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        call(AI, invoker, invocation("read", tokens.mint(claims -> {
        })));

        Seen seen = invoker.seen.getFirst();
        assertThat(seen.token()).isNull();
        assertThat(seen.user()).isNull();
        assertThat(seen.tenant()).isEqualTo("t2");
        assertThat(decisions(PROBE, "would_reject", "tenant_mismatch")).isEqualTo(1);
    }

    @Test
    void anInvalidTokenIsRejectedWithTheVerifiersReason() {
        filter.setUserContextModes(modes("strict"));
        String expired = tokens.mint(claims -> claims.issueTime(Date.from(NOW.minusSeconds(900)))
                .expirationTime(Date.from(NOW.minusSeconds(600))));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);

        assertThatThrownBy(() -> call(AI, invoker, invocation("read", expired)))
                .isInstanceOf(RpcException.class).hasMessageContaining("expired");
        assertThatThrownBy(() -> call(AI, invoker, invocation("read", "not-a-token")))
                .isInstanceOf(RpcException.class).hasMessageContaining("malformed");

        assertThat(invoker.seen).isEmpty();
        assertThat(decisions(PROBE, "rejected", "expired")).isEqualTo(1);
        assertThat(decisions(PROBE, "rejected", "malformed")).isEqualTo(1);
    }

    /** 取业务上下文的技术故障与公钥来源的意外异常：strict 拒绝，原因分别是 context_unavailable 与 keys_unavailable；日志写起因的类名。 */
    @Test
    void technicalFailuresAreRejectedInStrict(CapturedOutput output) {
        filter.setUserContextModes(modes("strict"));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);
        String token = tokens.mint(claims -> {
        });

        contexts.answer = (userId, tenant) -> {
            throw new FleetSecurityContextUnavailableException("user 不可用", null);
        };
        assertThatThrownBy(() -> call(AI, invoker, invocation("read", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("context_unavailable");

        JWKSource<SecurityContext> broken = (selector, context) -> {
            throw new IllegalStateException("公钥来源坏了");
        };
        filter.setTxnTokenVerifier(new TxnTokenVerifier(broken, TestTxnTokens.TRUST_DOMAIN, clock));
        assertThatThrownBy(() -> call(AI, invoker, invocation("read", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("keys_unavailable");

        assertThat(invoker.seen).isEmpty();
        assertThat(decisions(PROBE, "rejected", "context_unavailable")).isEqualTo(1);
        assertThat(decisions(PROBE, "rejected", "keys_unavailable")).isEqualTo(1);
        assertThat(output.getOut() + output.getErr()).contains("原因 context_unavailable（FleetSecurityContextUnavailableException）");
    }

    /** 没注入验证器或业务上下文来源（没在 Spring 里、自动配置没装）：不信任何令牌，strict 拒绝。 */
    @Test
    void withoutAVerifierOrAContextSourceNothingIsTrusted() {
        filter.setUserContextModes(modes("strict"));
        RecordingInvoker invoker = new RecordingInvoker(PROBE);
        String token = tokens.mint(claims -> {
        });

        filter.setSecurityContextSource(null);
        assertThatThrownBy(() -> call(AI, invoker, invocation("read", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("context_unavailable");
        filter.setTxnTokenVerifier(null);
        assertThatThrownBy(() -> call(AI, invoker, invocation("read", token)))
                .isInstanceOf(RpcException.class).hasMessageContaining("keys_unavailable");

        assertThat(invoker.seen).isEmpty();
    }

    /** 不要求用户上下文的接口（含表里没有的、身份没装的）：删掉附件后直接执行，不验、不绑、不计。 */
    @Test
    void interfacesWithoutTheRequirementAreLeftAlone() {
        filter.setUserContextModes(modes("strict"));
        RecordingInvoker plain = new RecordingInvoker(PLAIN);
        RecordingInvoker unlisted = new RecordingInvoker("com.kellen.test.UnlistedRpcService");

        call(AI, plain, invocation("read", "not-a-token"));
        call(AI, unlisted, invocation("read", null));
        DubboIdentityBridge.clear();
        call(AI, new RecordingInvoker(PROBE), invocation("read", null));

        assertThat(plain.seen.getFirst().token()).isNull();
        assertThat(plain.seen.getFirst().invocationTokens()).isEmpty();
        assertThat(unlisted.seen).hasSize(1);
        assertThat(registry.find("fleet.user.context.decisions").counters().stream().mapToDouble(Counter::count).sum()).isZero();
    }

    /** 登记名 {@code kellenTxnTokenProvider}，只在提供方默认启用，排在服务身份（-20000）与上下文传递（0）之后。 */
    @Test
    void dubboActivatesTheFilterOnProvidersOnlyAfterIdentityAndContextPropagation() {
        ModuleModel module = application.newModule();
        URL url = URL.valueOf("tri://localhost:50051/" + PROBE + "?interface=" + PROBE).setScopeModel(module);
        ExtensionLoader<Filter> loader = module.getExtensionLoader(Filter.class);

        List<Filter> provider = loader.getActivateExtension(url, "service.filter", CommonConstants.PROVIDER);
        assertThat(provider).hasAtLeastOneElementOfType(TxnTokenProviderFilter.class);
        List<String> order = provider.stream().map(f -> f.getClass().getSimpleName()).toList();
        assertThat(order.indexOf("TxnTokenProviderFilter")).isGreaterThan(order.indexOf("ServiceIdentityFilter"))
                .isGreaterThan(order.indexOf("DubboContextPropagationFilter"));
        assertThat(loader.getActivateExtension(url, "reference.filter", CommonConstants.CONSUMER))
                .noneMatch(TxnTokenProviderFilter.class::isInstance);
    }

    /**
     * 按 Dubbo 运行时的方式创建过滤器：Dubbo 按 setter 名到 Spring 取 bean（{@code userContextModes}、{@code txnTokenVerifier}、
     * {@code securityContextSource}），不按类型找。
     */
    @Test
    void dubboInjectsTheCollaboratorsFromSpringByName() {
        TxnTokenVerifier verifier = new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);
        new ApplicationContextRunner()
                .withBean("userContextModes", UserContextModes.class, () -> modes("strict"))
                .withBean("txnTokenVerifier", TxnTokenVerifier.class, () -> verifier)
                .withBean("securityContextSource", SecurityContextSource.class, () -> contexts)
                .run(context -> {
                    ModuleModel module = application.newModule();
                    SpringExtensionInjector.get(application).init(context);
                    SpringExtensionInjector.get(module).init(context);
                    Filter injected = module.getExtensionLoader(Filter.class).getExtension("kellenTxnTokenProvider");
                    RecordingInvoker invoker = new RecordingInvoker(PROBE);

                    try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(AI)) {
                        injected.invoke(invoker, invocation("read", tokens.mint(claims -> {
                        })));
                    }

                    assertThat(invoker.seen.getFirst().user().getUserId()).isEqualTo("u1");
                    assertThat(contexts.calls).containsExactly("u1/t1");
                });
    }

    private void call(SpiffeId caller, RecordingInvoker invoker, Invocation invocation) {
        try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(caller)) {
            filter.invoke(invoker, invocation);
        }
    }

    private VerifiedTxnToken verified(String token) {
        return new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock).verify(token);
    }

    private void install() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain("github-dev");
        Map<String, RpcSecurityProperties.ServiceRule> services = new LinkedHashMap<>();
        RpcSecurityProperties.ServiceRule probe = required("user", null, "ai", "ai-agent");
        RpcSecurityProperties.MethodRule ping = new RpcSecurityProperties.MethodRule();
        ping.setAuthority("test:ping");
        probe.setMethods(new LinkedHashMap<>(Map.of("ping", ping)));
        services.put(PROBE, probe);
        services.put(RAG, required("rag", null, "ai"));
        services.put(CONTEXT, required("user", "fleet.context", "ai", "mcp", "rag"));
        services.put(PLAIN, TlsDubboHarness.rule("user", "ai"));
        properties.setServices(services);
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "user"),
                new RpcAccessPolicy(() -> properties), RpcSecurityMode.STRICT));
    }

    private static RpcSecurityProperties.ServiceRule required(String provider, String scope, String... callers) {
        RpcSecurityProperties.ServiceRule rule = TlsDubboHarness.rule(provider, callers);
        rule.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        rule.setScope(scope);
        return rule;
    }

    static UserContextModes modes(String userContext) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("modes", Map.of("fleet.security.user-context.mode",
                userContext, "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
        return new UserContextModes(environment);
    }

    static SecurityUser user(String userId, String tenantId, List<String> authorities) {
        return new SecurityUser(userId, "name-" + userId, tenantId, "d1", "ALL", List.of(), authorities, true, List.of(tenantId));
    }

    private double decisions(String service, String result, String reason) {
        Counter counter = registry.find("fleet.user.context.decisions").tags("link", "rpc", "side", "provider", "service", service,
                "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private static Invocation invocation(String method, String token) {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName(method);
        invocation.setParameterTypes(new Class<?>[]{String.class});
        invocation.setArguments(new Object[]{"k"});
        if (token != null) {
            invocation.setObjectAttachment("txn-token", token);
        }
        return invocation;
    }

    /** 业务方法执行时看到的上下文。 */
    private record Seen(SecurityUser user, String tenant, VerifiedTxnToken token, Map<String, Object> invocationTokens,
                        Map<String, Object> serverTokens) {
    }

    /** 记下每次执行时线程上的用户、租户、令牌，以及调用与服务端附件里的令牌（不分大小写）。 */
    private final class RecordingInvoker implements Invoker<Object> {

        private final URL url;

        private final List<Seen> seen = new ArrayList<>();

        private RecordingInvoker(String serviceInterface) {
            this.url = URL.valueOf("tri://localhost:50051/" + serviceInterface + "?interface=" + serviceInterface + "&side=provider")
                    .setScopeModel(application);
        }

        @Override
        public Class<Object> getInterface() {
            return Object.class;
        }

        @Override
        public Result invoke(Invocation invocation) {
            seen.add(new Seen(UserContextHolder.get(), TenantContextHolder.getTenantId(), TxnTokenContext.current().orElse(null),
                    tokens(invocation.getObjectAttachments()), tokens(RpcContext.getServerAttachment().getObjectAttachments())));
            return new AppResponse("ok");
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void destroy() {
        }

        private static Map<String, Object> tokens(Map<String, Object> attachments) {
            Map<String, Object> found = new LinkedHashMap<>();
            attachments.forEach((key, value) -> {
                if ("txn-token".equalsIgnoreCase(key)) {
                    found.put(key, value);
                }
            });
            return found;
        }
    }

    /** 业务上下文来源：记下每次的用户与租户和会话，按 {@link #answer} 回答（缺省是令牌的用户、没有权限码）。 */
    private static final class StubContextSource implements SecurityContextSource {

        private final List<String> calls = new ArrayList<>();

        private final List<TxnTokenSession> sessions = new ArrayList<>();

        private BiFunction<String, String, SecurityContextResult> answer =
                (userId, tenant) -> SecurityContextResult.ok(user(userId, tenant, List.of()));

        @Override
        public SecurityContextResult load(String userId, String requestedTenantId, TxnTokenSession session) {
            calls.add(userId + "/" + requestedTenantId);
            sessions.add(session);
            return answer.apply(userId, requestedTenantId);
        }
    }
}
