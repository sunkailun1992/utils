package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.http.internal.FleetInternalHttpAutoConfiguration;
import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.traffic.CanaryAutoConfiguration;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.discovery.composite.CompositeDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.composite.reactive.ReactiveCompositeDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.simple.SimpleDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.simple.reactive.SimpleReactiveDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.loadbalancer.reactive.ReactorLoadBalancerClientAutoConfiguration;
import org.springframework.cloud.loadbalancer.config.BlockingLoadBalancerClientAutoConfiguration;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * 远端公钥集合：经内部 HTTP 客户端从 user 的固定路径取，按本实例所在的泳道选 user（任务 18 取舍，修正计划取舍 9）——正常实例取正常 user，
 * 灰度实例取灰度 user（没起来不回落；user 没有灰度实例时取正常的，两边用同一把签名钥）；都不看请求的灰度（公钥缓存是全局的，
 * 不能随触发它的那个请求走灰度）。
 * 取的结果按 {@code fleet.txn.jwks.fetches{result}} 计数，失败以 {@link KeySourceException} 交给 Nimbus。
 * 用 SimpleDiscoveryClient 登记稳定与灰度两个 user 实例（HTTP 模式 off，明文 MockWebServer），记下每个实例收到几次请求。
 */
class RemoteTxnJwkSetSourceTest {

    private final List<MockWebServer> servers = new ArrayList<>();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final TestTxnTokens tokens = new TestTxnTokens();

    private MockWebServer stable;

    private MockWebServer canary;

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("http", SecurityMode.OFF);
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void stop() {
        servers.forEach(MockWebServer::close);
        CanaryContext.clear();
        SecurityStartupModes.resetForTests();
        Metrics.globalRegistry.remove(registry);
    }

    /** Review Focus 2：稳定实例上请求带着灰度授权时，取公钥集合仍落到稳定 user，灰度实例一个也收不到。 */
    @Test
    void jwksFetchIgnoresTheRequestCanary() throws Exception {
        stable = server(jwks());
        canary = server(jwks());

        runner().run(context -> {
            FleetInternalHttp http = context.getBean(FleetInternalHttp.class);
            int control = withCanary(() -> http.restClient("user").build().get().uri("/probe").retrieve().toBodilessEntity()
                    .getStatusCode().value());
            assertThat(control).isEqualTo(200);
            assertThat(canary.getRequestCount()).as("对照：同样的灰度授权下普通调用落到灰度 user").isEqualTo(1);

            JWKSet fetched = withCanary(() -> fetch(source(context)));

            assertThat(fetched.getKeys()).hasSize(1);
            assertThat(stable.getRequestCount()).isEqualTo(1);
            assertThat(stable.takeRequest(5, TimeUnit.SECONDS).getUrl().encodedPath()).isEqualTo(TxnTokens.JWKS_PATH);
            assertThat(canary.getRequestCount()).as("取公钥集合不看灰度").isEqualTo(1);
            assertThat(fetches("success")).isEqualTo(1.0);
            assertThat(CanaryContext.get()).as("取完不改动调用方线程上的灰度授权").isNull();
        });
    }

    /** 灰度实例取公钥走自己的泳道（这时线程上没有请求）：落到灰度 user，带签给 user 的凭据，正常 user 收不到。 */
    @Test
    void aCanaryInstanceFetchesFromTheCanaryUser() throws Exception {
        stable = server(jwks());
        canary = server(jwks());

        canaryInstance().run(context -> {
            assertThat(keyV1(context)).hasSize(1);

            assertThat(stable.getRequestCount()).isZero();
            assertThat(canary.getRequestCount()).isEqualTo(1);
            RecordedRequest request = canary.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request.getUrl().encodedPath()).isEqualTo(TxnTokens.JWKS_PATH);
            CanaryGrant grant = CanaryGrant.verify(request.getHeaders().get(CanaryGrant.HEADER), CanaryTestPolicies.KEY,
                    Instant.now());
            assertThat(grant).as("带签给 user 的凭据").isNotNull();
            assertThat(grant.service()).isEqualTo("user");
            assertThat(fetches("success")).isEqualTo(1.0);
        });
    }

    /** user 没有灰度实例时，灰度实例取正常 user 的公钥：只给一个服务上灰度，它照样验得了事务令牌。 */
    @Test
    void aCanaryInstanceUsesTheNormalUserWhenUserHasNoCanary() throws Exception {
        stable = server(jwks());
        canary = server(jwks());

        canaryInstance().withPropertyValues("traffic.governance.canary.services=ai").run(context -> {
            assertThat(keyV1(context)).hasSize(1);

            assertThat(stable.getRequestCount()).isEqualTo(1);
            assertThat(canary.getRequestCount()).isZero();
        });
    }

    /** 清单里写着 user 有灰度实例、实际没起来：取不到就失败（交给 Nimbus 的缓存与限频层），不回落正常 user。 */
    @Test
    void aCanaryInstanceDoesNotFallBackWhenTheCanaryUserIsNotRunning() throws Exception {
        stable = server(jwks());
        canary = server(jwks());

        canaryInstance().withPropertyValues("traffic.governance.canary.tag=missing").run(context -> {
            assertThatThrownBy(() -> keyV1(context)).hasCauseInstanceOf(KeySourceException.class);

            assertThat(stable.getRequestCount()).isZero();
            assertThat(canary.getRequestCount()).isZero();
            assertThat(fetches("failure")).isEqualTo(1.0);
        });
    }

    @Test
    void fetchFailuresAreCountedAndSurfaceAsKeySourceErrors() throws Exception {
        stable = server(new MockResponse.Builder().code(500).body("{}").build(),
                new MockResponse.Builder().code(200).body("not json").build());
        canary = server(jwks());

        runner().run(context -> {
            RemoteTxnJwkSetSource source = source(context);

            assertThatThrownBy(() -> source.getJWKSet(JWKSetCacheRefreshEvaluator.noRefresh(), System.currentTimeMillis(), null))
                    .as("500").isInstanceOf(KeySourceException.class);
            assertThat(fetches("failure")).isEqualTo(1.0);
            assertThatThrownBy(() -> source.getJWKSet(JWKSetCacheRefreshEvaluator.noRefresh(), System.currentTimeMillis(), null))
                    .as("不是公钥集合").isInstanceOf(KeySourceException.class);
            assertThat(fetches("failure")).isEqualTo(2.0);
            assertThat(fetches("success")).isZero();
        });
    }

    @Test
    void autoConfigurationProvidesTheRemoteKeySourceTheVerifierAndTheCodec() throws Exception {
        stable = server(jwks());
        canary = server(jwks());

        runner().run(context -> {
            assertThat(context).hasBean("txnJwkSource").hasSingleBean(TxnTokenVerifier.class).hasSingleBean(SignedContextCodec.class);
            @SuppressWarnings("unchecked")
            JWKSource<SecurityContext> keys = context.getBean("txnJwkSource", JWKSource.class);
            assertThat(keys.get(new JWKSelector(new JWKMatcher.Builder().keyID("fleet-txn-token.v1").build()), null)).hasSize(1);
            assertThat(context.getBean(TxnTokenVerifier.class).verify(tokens.mint(c -> {
            })).userId()).isEqualTo("u1");
            assertThat(stable.getRequestCount()).as("两次用钥只取一次：缓存").isEqualTo(1);
        });
    }

    /** user 自己提供本地的 {@code txnJwkSource}（直接取发布中的公钥集合，不走网络），远端的那个不再创建。 */
    @Test
    void aLocalKeySourceReplacesTheRemoteOne() throws Exception {
        stable = server(jwks());
        canary = server(jwks());

        runner().withBean("txnJwkSource", JWKSource.class, tokens::jwkSource).run(context -> {
            assertThat(context.getBean(TxnTokenVerifier.class).verify(tokens.mint(c -> {
            })).userId()).isEqualTo("u1");
            assertThat(stable.getRequestCount()).isZero();
        });
    }

    /** user 收下请求却一直不应答：到时限按取不到失败（交给 Nimbus 的缓存与限频层），不让验证线程一直等。 */
    @Test
    void aStalledUserFailsWithinTheTimeout() throws Exception {
        stable = server(new MockResponse.Builder().onResponseStart(SocketEffect.Stall.INSTANCE).build());
        canary = server(jwks());

        runner().run(context -> {
            RemoteTxnJwkSetSource source = source(context);

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThatThrownBy(
                    () -> source.getJWKSet(JWKSetCacheRefreshEvaluator.noRefresh(), System.currentTimeMillis(), null))
                    .isInstanceOf(KeySourceException.class));
            assertThat(fetches("failure")).isEqualTo(1.0);
        });
    }

    /** ai 的正常实例，user 有灰度实例。 */
    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(org.springframework.cloud.commons.util.UtilAutoConfiguration.class,
                        SimpleDiscoveryClientAutoConfiguration.class, CompositeDiscoveryClientAutoConfiguration.class,
                        SimpleReactiveDiscoveryClientAutoConfiguration.class, ReactiveCompositeDiscoveryClientAutoConfiguration.class,
                        org.springframework.cloud.client.loadbalancer.LoadBalancerAutoConfiguration.class,
                        org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration.class,
                        BlockingLoadBalancerClientAutoConfiguration.class, ReactorLoadBalancerClientAutoConfiguration.class,
                        FleetHttpSecurityAutoConfiguration.class, CanaryAutoConfiguration.class,
                        FleetInternalHttpAutoConfiguration.class, FleetTxnTokenAutoConfiguration.class))
                .withPropertyValues("spring.application.name=ai", "fleet.security.trust-domain=github-dev",
                        "traffic.governance.canary.enabled=true", "traffic.governance.canary.tag=" + CanaryTestPolicies.TAG,
                        "traffic.governance.canary.signing-key=" + CanaryTestPolicies.KEY,
                        "traffic.governance.canary.services=user", "spring.cloud.loadbalancer.cache.enabled=false",
                        "spring.cloud.discovery.client.simple.instances.user[0].uri=http://localhost:" + stable.getPort(),
                        "spring.cloud.discovery.client.simple.instances.user-canary-gray[0].uri=http://localhost:"
                                + canary.getPort());
    }

    private static RemoteTxnJwkSetSource source(AssertableApplicationContext context) {
        return new RemoteTxnJwkSetSource(context.getBean(FleetInternalHttp.class), context.getBean(CanaryPolicy.class)::ownLane);
    }

    /** ai 的灰度实例。 */
    private ApplicationContextRunner canaryInstance() {
        return runner().withPropertyValues("spring.cloud.nacos.discovery.metadata.[traffic.lane]=canary");
    }

    /** 经自动配置的 {@code txnJwkSource} 取 v1 那把钥（第一次用才真的去取）；取不到时把 {@link KeySourceException} 包成非受检异常。 */
    private static List<JWK> keyV1(AssertableApplicationContext context) {
        @SuppressWarnings("unchecked")
        JWKSource<SecurityContext> keys = context.getBean("txnJwkSource", JWKSource.class);
        try {
            return keys.get(new JWKSelector(new JWKMatcher.Builder().keyID("fleet-txn-token.v1").build()), null);
        } catch (KeySourceException e) {
            throw new IllegalStateException(e);
        }
    }

    private MockResponse jwks() throws Exception {
        JWKSet keys = new JWKSet(tokens.jwkSource().get(new JWKSelector(new JWKMatcher.Builder().build()), null));
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/jwk-set+json")
                .body(keys.toString()).build();
    }

    private MockWebServer server(MockResponse... responses) throws Exception {
        MockWebServer server = new MockWebServer();
        for (int i = 0; i < 4; i++) {
            server.enqueue(responses[Math.min(i, responses.length - 1)]);
        }
        server.start(InetAddress.getLoopbackAddress(), 0);
        servers.add(server);
        return server;
    }

    private static JWKSet fetch(RemoteTxnJwkSetSource source) {
        try {
            return source.getJWKSet(JWKSetCacheRefreshEvaluator.noRefresh(), System.currentTimeMillis(), null);
        } catch (KeySourceException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T withCanary(Supplier<T> action) {
        return CanaryContext.callWith(CanaryTestPolicies.MARKED, action);
    }

    private double fetches(String result) {
        Counter counter = registry.find("fleet.txn.jwks.fetches").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }
}
