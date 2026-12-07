package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.UserContextHolder;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.UserContextModes;
import com.kellen.security.txn.VerifiedTxnToken;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.nested.TripleConfig;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 加 mTLS（只在 tlsTest 里跑）：消费方绑定的事务令牌作为附件 {@code txn-token} 到达提供方，提供方验过后建立用户上下文；
 * 并发调用互不串用；响应式线程上绑定后调用同样带上；strict 下没带令牌，业务方法不执行；令牌离 Triple 的头部上限很远。
 */
@Tag("tls")
class TxnTokenTlsIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final ContextEchoProvider provider = new ContextEchoProvider();

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        Map<String, RpcSecurityProperties.ServiceRule> rules = TlsDubboHarness.rules("user", "ai");
        rules.get(TlsDubboHarness.SERVICE).setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        harness = new TlsDubboHarness(STRICT, rules);
    }

    @AfterEach
    void tearDown() {
        harness.close();
        SecurityStartupModes.resetForTests();
    }

    @Test
    void theBoundTokenArrivesAsTheTxnTokenAttachment() {
        RetryProbeService probe = wire(TxnTokenProviderFilterTest.modes("strict"));
        String token = tokens.mint(claims -> claims.claim("txn", "txn-tls-1"));

        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session(token))) {
            assertThat(probe.read("x")).isEqualTo("u1|t1|txn-tls-1");
        }
    }

    @Test
    void concurrentCallsWithDifferentTokensDoNotMix() throws Exception {
        RetryProbeService probe = wire(TxnTokenProviderFilterTest.modes("strict"));
        String first = tokens.mint(claims -> claims.subject("u1").claim("txn", "txn-u1"));
        String second = tokens.mint(claims -> claims.subject("u2").claim("txn", "txn-u2")
                .claim("tctx", Map.of("tenant_id", "t2", "idp_sub", "kc-2")));
        List<Callable<String[]>> calls = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            boolean even = i % 2 == 0;
            String token = even ? first : second;
            String expected = even ? "u1|t1|txn-u1" : "u2|t2|txn-u2";
            calls.add(() -> {
                try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session(token))) {
                    return new String[]{expected, probe.read("k")};
                }
            });
        }
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            for (Future<String[]> result : pool.invokeAll(calls, 60, TimeUnit.SECONDS)) {
                String[] pair = result.get();
                assertThat(pair[1]).isEqualTo(pair[0]);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(provider.invocations.get()).isEqualTo(100);
    }

    /** 设计测试 8：ai、ai-agent 的 Dubbo 调用在响应式流里执行，在那条线程上绑定会话后调用，令牌照样带上。 */
    @Test
    void aCallFromAReactorThreadCarriesTheTokenWhenBound() {
        RetryProbeService probe = wire(TxnTokenProviderFilterTest.modes("strict"));
        TxnTokenSession session = session(tokens.mint(claims -> claims.claim("txn", "txn-reactor")));
        AtomicReference<String> thread = new AtomicReference<>();

        String result = Mono.fromCallable(() -> {
            thread.set(Thread.currentThread().getName());
            try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session)) {
                return probe.read("r");
            }
        }).subscribeOn(Schedulers.boundedElastic()).block(Duration.ofSeconds(30));

        assertThat(result).isEqualTo("u1|t1|txn-reactor");
        assertThat(thread.get()).startsWith("boundedElastic");
    }

    /** 消费方 permissive 照常发出（没绑定会话），提供方 strict：在业务方法之前拒绝。 */
    @Test
    void strictRequiredInterfaceWithoutTokenIsRejectedBeforeTheMethod() {
        RetryProbeService probe = wire(TxnTokenProviderFilterTest.modes("permissive"));

        assertThatThrownBy(() -> probe.read("x")).isInstanceOf(RpcException.class).hasMessageContaining("missing_token");

        assertThat(provider.invocations.get()).isZero();
    }

    /** 令牌约 1 KB：按各项声明取到常见的最长写法也不超过 4096 字节，Triple 缺省的 HTTP/2 头部上限是 32768 字节；真实调用照常通过。 */
    @Test
    void tokenLeavesAmpleHeadroomUnderTheTripleHeaderLimit() {
        RetryProbeService probe = wire(TxnTokenProviderFilterTest.modes("strict"));
        String uuid = "123e4567-e89b-42d3-a456-426614174000";
        String token = tokens.mint(claims -> claims.subject(uuid).claim("txn", uuid)
                .claim("req_wl", "spiffe://github-dev/ai-agent")
                .claim("tctx", Map.of("tenant_id", uuid, "idp_sub", uuid))
                .claim("rctx", Map.of("req_ip", "2001:db8:ffff:ffff:ffff:ffff:ffff:ffff", "authn", "keycloak", "transport", "https")));

        assertThat(token.getBytes(StandardCharsets.US_ASCII).length).isLessThanOrEqualTo(4096);
        assertThat(TripleConfig.DEFAULT_MAX_HEADER_LIST_SIZE).isEqualTo(32_768);
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session(token))) {
            assertThat(probe.read("x")).isEqualTo(uuid + "|" + uuid + "|" + uuid);
        }
    }

    /**
     * 导出 user 的探针接口、建 ai 的引用。不经 Spring：提供方与消费方的过滤器按模块各一个实例，直接设协作对象（生产由 Dubbo 按名字从
     * Spring 注入）。提供方是 strict；业务上下文来源按令牌的用户与租户回答。
     */
    private RetryProbeService wire(UserContextModes consumerModes) {
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        TxnTokenProviderFilter providerFilter = (TxnTokenProviderFilter) ((ModuleModel) service.getScopeModel())
                .getExtensionLoader(Filter.class).getExtension("kellenTxnTokenProvider");
        providerFilter.setUserContextModes(TxnTokenProviderFilterTest.modes("strict"));
        providerFilter.setTxnTokenVerifier(new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock));
        providerFilter.setSecurityContextSource((userId, tenant, session) ->
                SecurityContextResult.ok(TxnTokenProviderFilterTest.user(userId, tenant, List.of())));
        ReferenceConfig<RetryProbeService> reference = harness.reference(harness.withIdentity("ai", harness.identity("ai")),
                RetryProbeService.class, TlsDubboHarness.address(service));
        ((TxnTokenConsumerFilter) ((ModuleModel) reference.getScopeModel()).getExtensionLoader(Filter.class)
                .getExtension("kellenTxnTokenConsumer")).setUserContextModes(consumerModes);
        return reference.get();
    }

    private static TxnTokenSession session(String token) {
        return TxnTokenSession.acquiring(new TxnTokenRequest("subject-access-token", "t1", null, "https", null), ignored -> token);
    }

    /** 回答业务方法看到的用户、租户与令牌的 {@code txn}。 */
    private static final class ContextEchoProvider implements RetryProbeService {

        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public String read(String key) {
            invocations.incrementAndGet();
            return UserContextHolder.getUserId() + "|" + TenantContextHolder.getTenantId() + "|"
                    + TxnTokenContext.current().map(VerifiedTxnToken::txn).orElse("-");
        }

        @Override
        public String write(String key) {
            return read(key);
        }

        @Override
        public CompletableFuture<String> readAsync(String key) {
            return CompletableFuture.completedFuture(read(key));
        }
    }
}
