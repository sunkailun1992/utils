package com.kellen.config.dubbo.tls;

import com.kellen.security.SecurityUser;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.SignedContextCodec;
import com.kellen.security.txn.TxnSecurityContextSource;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.VerifiedTxnToken;
import com.kellen.security.txn.test.TestTxnTokens;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 加 mTLS（只在 tlsTest 里跑）：资源服务器经 {@link TxnSecurityContextSource} 凭事务令牌远程调 user 的
 * {@link UserContextRpcService#current()}，取回签名的业务上下文并验签（第三期终审 Important 4：Redis 里没有副本、先访问的不是 user 时走这条路）。
 *
 * <p>策略表同 Nacos 那一行：提供方 user，要求用户上下文，范围 {@code fleet.context}。只带 {@code fleet.context} 的令牌只能由换取它的服务
 * 自己用（{@code req_wl} 等于 mTLS 对端身份），换了调用方按 {@code requester_mismatch} 拒绝；{@code fleet.rpc} 令牌可以转发，下游服务
 * 拿它取上下文照常放行。提供方过滤器对这个接口不再去取业务上下文（否则递归），这里给的来源一调就失败。</p>
 */
@Tag("tls")
class UserContextRpcTlsIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final SignedContextCodec codec = new SignedContextCodec(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);

    private final SigningUserContext provider = new SigningUserContext();

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        RpcSecurityProperties.ServiceRule rule = TlsDubboHarness.rule("user", "ai-memory", "mcp", "ai-agent");
        rule.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        rule.setScope(TxnTokens.SCOPE_CONTEXT);
        Map<String, RpcSecurityProperties.ServiceRule> rules = new LinkedHashMap<>();
        rules.put(UserContextRpcService.class.getName(), rule);
        harness = new TlsDubboHarness(STRICT, rules);
    }

    @AfterEach
    void tearDown() {
        harness.close();
        SecurityStartupModes.resetForTests();
    }

    @Test
    void aContextOnlyTokenFetchesTheSignedContextFromItsRequester() {
        UserContextRpcService rpc = wire("ai-memory");
        String token = tokens.mint(claims -> claims.claim(TxnTokens.TXN, "txn-context-1")
                .claim(TxnTokens.SCOPE, TxnTokens.SCOPE_CONTEXT)
                .claim(TxnTokens.REQUESTING_WORKLOAD, "spiffe://github-dev/ai-memory"));

        SecurityContextResult result = source(rpc).load("u1", "t1", session(token));

        assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(result.getUser().getUserId()).isEqualTo("u1");
        assertThat(result.getUser().getTenantId()).isEqualTo("t1");
        assertThat(result.getUser().getIdpSubject()).isEqualTo("kc-1");
        assertThat(provider.txns).containsExactly("txn-context-1");
    }

    @Test
    void aContextOnlyTokenPresentedByAnotherCallerIsRejectedAsRequesterMismatch() {
        UserContextRpcService rpc = wire("mcp");
        String token = tokens.mint(claims -> claims.claim(TxnTokens.SCOPE, TxnTokens.SCOPE_CONTEXT)
                .claim(TxnTokens.REQUESTING_WORKLOAD, "spiffe://github-dev/ai-memory"));

        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session(token))) {
            assertThatThrownBy(rpc::current).isInstanceOf(RpcException.class).hasMessageContaining("requester_mismatch");
        }
        assertThat(provider.txns).isEmpty();
    }

    /** 转发：ai 换来的 {@code fleet.rpc} 令牌到了 ai-agent，ai-agent 凭它取上下文（{@code req_wl} 是 ai，不核直接调用方）。 */
    @Test
    void aForwardedRpcTokenFetchesTheSignedContextFromAnotherService() {
        UserContextRpcService rpc = wire("ai-agent");
        String token = tokens.mint(claims -> claims.claim(TxnTokens.TXN, "txn-forwarded-1"));

        SecurityContextResult result = source(rpc).load("u1", "t1", session(token));

        assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(result.getUser().getUserId()).isEqualTo("u1");
        assertThat(provider.txns).containsExactly("txn-forwarded-1");
    }

    /**
     * 导出 user 的 {@link UserContextRpcService}、以 caller 的身份建引用。不经 Spring：提供方与消费方的过滤器按模块各一个实例，直接设
     * 协作对象（生产由 Dubbo 按名字从 Spring 注入）。两边都是 strict。
     */
    private UserContextRpcService wire(String caller) {
        ServiceConfig<UserContextRpcService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                UserContextRpcService.class, provider, null);
        TxnTokenProviderFilter providerFilter = (TxnTokenProviderFilter) ((ModuleModel) service.getScopeModel())
                .getExtensionLoader(Filter.class).getExtension("kellenTxnTokenProvider");
        providerFilter.setUserContextModes(TxnTokenProviderFilterTest.modes("strict"));
        providerFilter.setTxnTokenVerifier(new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock));
        providerFilter.setSecurityContextSource((userId, tenant, session) -> {
            throw new IllegalStateException("取签名上下文的接口不该再去取业务上下文");
        });
        ReferenceConfig<UserContextRpcService> reference = harness.reference(harness.withIdentity(caller, harness.identity(caller)),
                UserContextRpcService.class, TlsDubboHarness.address(service));
        ((TxnTokenConsumerFilter) ((ModuleModel) reference.getScopeModel()).getExtensionLoader(Filter.class)
                .getExtension("kellenTxnTokenConsumer")).setUserContextModes(TxnTokenProviderFilterTest.modes("strict"));
        return reference.get();
    }

    /** 资源服务器一侧（生产装配）：本地缓存配得很长、不连 Redis；strict 下不退回旧接口。 */
    private TxnSecurityContextSource source(UserContextRpcService rpc) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("userContextRpcService", rpc);
        ObjectProvider<UserContextRpcService> service = factory.getBeanProvider(UserContextRpcService.class);
        return new TxnSecurityContextSource(TxnTokenProviderFilterTest.modes("strict"), new SecurityUserCache(null, Duration.ofDays(1), codec),
                service, (userId, tenant, session) -> {
                    throw new IllegalStateException("strict 下不退回旧接口");
                });
    }

    private static TxnTokenSession session(String token) {
        return TxnTokenSession.acquiring(new TxnTokenRequest("subject-access-token", "t1", null, "https", null), ignored -> token);
    }

    /** 同 user 的实现：按线程上验过的令牌里的用户、租户与 {@code idp_sub} 签业务上下文（寿命 5 分钟），记下每次的 {@code txn}。 */
    private final class SigningUserContext implements UserContextRpcService {

        private final List<String> txns = new CopyOnWriteArrayList<>();

        @Override
        public SignedSecurityContext current() {
            VerifiedTxnToken token = TxnTokenContext.current().orElseThrow(() ->
                    new RpcException(RpcException.FORBIDDEN_EXCEPTION, "User context rejected: no transaction token"));
            txns.add(token.txn());
            SecurityUser user = SecurityUser.builder().userId(token.userId()).username("name-" + token.userId())
                    .tenantId(token.tenantId()).authorities(List.of("a:b")).enabled(true).tenantIds(List.of(token.tenantId()))
                    .idpSubject(token.idpSubject()).build();
            return SignedSecurityContext.ok(codec.encode(user, clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v1",
                    tokens.signer()));
        }
    }
}
