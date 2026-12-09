package com.kellen.security.oauth2;

import com.kellen.security.SecurityUser;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.FleetTxnTokenAutoConfiguration;
import com.kellen.security.txn.FleetUserContextAutoConfiguration;
import com.kellen.security.txn.SignedContextCodec;
import com.kellen.security.txn.TxnSecurityContextSource;
import com.kellen.security.txn.TxnTokenSessions;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.test.TestTxnTokens;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 资源服务器按第三期接线（计划任务 8）：有用户上下文模式时，缺省的业务上下文来源（bean 名 {@code securityContextSource}，Dubbo
 * 提供方过滤器按这个名字注入）凭事务令牌取，没有时照旧 resolve；服务自己提供同名的来源时缺省的不建；转换器用的就是这个来源，
 * 以及事务令牌自动配置注册的会话工厂。
 */
class FleetResourceServerTxnWiringTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FleetResourceServerAutoConfiguration.class,
                    OAuth2ResourceServerAutoConfiguration.class, OAuth2ResourceServerWebSecurityAutoConfiguration.class))
            .withPropertyValues("spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:1/realms/github-dev")
            .withBean(SecurityContextRpcService.class,
                    () -> (userId, tenantId) -> SecurityContextResult.of(SecurityContextResult.Status.USER_NOT_FOUND));

    /**
     * 启动模式按 JVM 先记先得（测试规范）：同一 JVM 里先跑的 Spring 应用测试会留下它记的模式，起上下文前清掉。
     */
    @BeforeEach
    void clearBefore() {
        clear();
    }

    @AfterEach
    void clearAfter() {
        clear();
    }

    private static void clear() {
        SecurityStartupModes.resetForTests();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void withoutUserContextModesTheSourceIsResolve() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean("securityContextSource")).isInstanceOf(ResolveSecurityContextSource.class);
        });
    }

    @Test
    void userContextModesSwitchTheSourceToTxnTokens() {
        runner.withConfiguration(AutoConfigurations.of(FleetUserContextAutoConfiguration.class)).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean("securityContextSource")).isInstanceOf(TxnSecurityContextSource.class);
        });
    }

    /**
     * user 自己算业务上下文（任务 12）：同名的本地来源替掉缺省的，转换器用的也是它。
     */
    @Test
    void aServiceSourceNamedSecurityContextSourceReplacesTheDefault() {
        SecurityContextSource local = (userId, tenantId, session) -> SecurityContextResult.ok(SecurityUser.builder().userId(userId)
                .username("local").tenantId("t1").authorities(List.of()).enabled(true).tenantIds(List.of("t1")).idpSubject("kc-1")
                .build());
        runner.withConfiguration(AutoConfigurations.of(FleetUserContextAutoConfiguration.class))
                .withBean("securityContextSource", SecurityContextSource.class, () -> local)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(SecurityContextSource.class)).containsOnlyKeys("securityContextSource");
                    assertThat(context.getBean("securityContextSource")).isSameAs(local);
                    FleetAuthenticationToken token = (FleetAuthenticationToken) context.getBean(FleetJwtAuthenticationConverter.class)
                            .convert(jwt());
                    assertThat(token.getUser().getUsername()).isEqualTo("local");
                });
    }

    /**
     * 转换器拿到的是自动配置注册的会话工厂与模式：strict 下别的用户的入站头被拒。
     */
    @Test
    void theConverterChecksInboundTxnTokensWithTheWiredSessions() {
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        MutableClock clock = new MutableClock(NOW);
        TestTxnTokens tokens = new TestTxnTokens(clock);
        runner.withConfiguration(AutoConfigurations.of(FleetUserContextAutoConfiguration.class, FleetTxnTokenAutoConfiguration.class))
                .withPropertyValues("fleet.security.trust-domain=" + TestTxnTokens.TRUST_DOMAIN, "spring.application.name=ai",
                        "fleet.security.user-context.mode=strict", "fleet.security.rpc.mode=strict", "fleet.security.http.mode=strict")
                .withBean(TxnTokenVerifier.class, () -> new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock))
                .withBean(RpcAccessPolicy.class, FleetResourceServerTxnWiringTest::policy)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(TxnTokenSessions.class);
                    MockHttpServletRequest request = new MockHttpServletRequest();
                    request.addHeader(TxnTokens.HTTP_HEADER, tokens.mint(claims -> claims.subject("u2")));
                    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

                    FleetAuthenticationToken token = (FleetAuthenticationToken) context.getBean(FleetJwtAuthenticationConverter.class)
                            .convert(jwt());

                    assertThat(token.getStatus()).isEqualTo(SecurityContextResult.Status.TXN_TOKEN_REJECTED);
                });
    }

    /**
     * 配了信任域（有签名业务上下文的编解码器）时，缓存带上它：凭令牌取到的签名形式在读出时验签；没有时签名缓存不可用。
     */
    @Test
    void theCacheGetsTheSignedContextCodecWhenThereIsOne() {
        MutableClock clock = new MutableClock(NOW);
        TestTxnTokens tokens = new TestTxnTokens(clock);
        IllegalStateException loaderRan = new IllegalStateException("加载器被调用");
        Supplier<SignedSecurityContext> loader = () -> {
            throw loaderRan;
        };
        runner.withBean(SignedContextCodec.class, () -> new SignedContextCodec(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock))
                .run(context -> assertThatThrownBy(() -> context.getBean(SecurityUserCache.class)
                        .getSigned("u1", null, SecurityUserCache.route(null), loader)).isSameAs(loaderRan));
        runner.run(context -> assertThatThrownBy(() -> context.getBean(SecurityUserCache.class)
                .getSigned("u1", null, SecurityUserCache.route(null), loader))
                .isInstanceOf(IllegalStateException.class).isNotSameAs(loaderRan));
    }

    /**
     * 转换器拿到的是容器里的用户上下文模式：不是 off 时，认证阶段取不到业务上下文记一次 rejected（context_unavailable）。
     */
    @Test
    void theConverterRecordsAnUnavailableContextWithTheWiredModes() {
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        SecurityContextSource down = (userId, tenantId, session) -> {
            throw new FleetSecurityContextUnavailableException("user 暂不可用", null);
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(registry);
        try {
            runner.withConfiguration(AutoConfigurations.of(FleetUserContextAutoConfiguration.class))
                    .withPropertyValues("fleet.security.user-context.mode=strict", "fleet.security.rpc.mode=strict",
                            "fleet.security.http.mode=strict")
                    .withBean("securityContextSource", SecurityContextSource.class, () -> down)
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThatThrownBy(() -> context.getBean(FleetJwtAuthenticationConverter.class).convert(jwt()))
                                .isInstanceOf(FleetSecurityContextUnavailableException.class);
                        Counter rejected = registry.find("fleet.user.context.decisions").tag("side", "resource-server")
                                .tag("result", "rejected").tag("reason", "context_unavailable").counter();
                        assertThat(rejected).isNotNull();
                        assertThat(rejected.count()).isEqualTo(1.0);
                    });
        } finally {
            Metrics.globalRegistry.remove(registry);
        }
    }

    private static RpcAccessPolicy policy() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain(TestTxnTokens.TRUST_DOMAIN);
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider("rag");
        rule.setCallers(List.of("ai"));
        rule.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        properties.setServices(Map.of("com.kellen.rpc.rag.RagRetrievalRpcService", rule));
        return new RpcAccessPolicy(() -> properties);
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue("t").header("alg", "RS256").subject("kc-1").claim("user_id", "u1").build();
    }
}
