package com.kellen.security.http;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 策略快照：判定读不可变副本；Nacos 推送后整份重绑，校验通过才替换（删掉的路由与调用方立即失效），坏推送保留上一份并计数；
 * 启动模式按 JVM 锁定；启动模式不是 off 而策略不合法时启动失败。
 */
class HttpSecurityPolicySourceTest {

    private static final String SOURCE = "nacos-fleet-security-policy";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ApplicationContextRunner runner = runner(policy("strict"));

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void stop() {
        Metrics.globalRegistry.remove(registry);
        SecurityStartupModes.resetForTests();
    }

    @Test
    void removingARouteOrCallerTakesEffectAfterRefresh() {
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        runner.run(context -> {
            HttpAccessPolicy access = context.getBean(HttpAccessPolicy.class);
            assertThat(access.check("ai-agent-api", peer("ai")).allowed()).isTrue();

            Map<String, Object> pushed = policy("strict");
            pushed.remove("fleet.security.http.routes.ai-agent-api.callers[1]");
            push(context, pushed);

            assertThat(access.check("ai-agent-api", peer("ai")).reason()).isEqualTo(HttpAccessReason.CALLER_NOT_ALLOWED);
            assertThat(access.check("ai-agent-api", peer("gateway")).allowed()).isTrue();
            assertThat(counter("applied")).isEqualTo(1.0);

            Map<String, Object> withoutRoute = policy("strict");
            withoutRoute.keySet().removeIf(key -> key.startsWith("fleet.security.http.routes."));
            push(context, withoutRoute);
            assertThat(access.routeOf("ai-agent", "/api/agents/model", false)).isEqualTo("default");
        });
    }

    @Test
    void trustDomainChangeAloneTriggersARebind() {
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        runner.run(context -> {
            Map<String, Object> pushed = policy("strict");
            pushed.put("fleet.security.trust-domain", "github-test");
            push(context, pushed, Set.of("fleet.security.trust-domain"));

            assertThat(context.getBean(HttpSecurityPolicySource.class).current().trustDomain()).isEqualTo("github-test");
        });
    }

    @Test
    void invalidPushKeepsThePreviousPolicyAndCountsRejected() {
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        runner.run(context -> {
            HttpSecurityPolicySource source = context.getBean(HttpSecurityPolicySource.class);
            HttpSecurityPolicy before = source.current();

            Map<String, Object> pushed = policy("strict");
            pushed.put("fleet.security.http.default-callers[0]", "Not A Service");
            push(context, pushed);

            assertThat(source.current()).isSameAs(before);
            assertThat(counter("rejected")).isEqualTo(1.0);

            Map<String, Object> badMode = policy("stirct");
            push(context, badMode);
            assertThat(source.current()).isSameAs(before);
            assertThat(counter("rejected")).isEqualTo(2.0);
        });
    }

    @Test
    void startupOffStaysOffWhenNacosLaterSaysStrict() {
        FleetHttpSecurityEnvironmentPostProcessor processor = new FleetHttpSecurityEnvironmentPostProcessor();
        processor.postProcessEnvironment(new MockEnvironment().withProperty("fleet.security.http.mode", "off"), new SpringApplication());
        processor.postProcessEnvironment(new MockEnvironment().withProperty("fleet.security.http.mode", "strict"), new SpringApplication());

        assertThat(SecurityStartupModes.of("http")).contains(SecurityMode.OFF);
        HttpAccessPolicy access = new HttpAccessPolicy(new HttpSecurityPolicySource(
                HttpSecurityPolicy.bind(HttpAccessPolicyTest.policyEnvironment("strict")), SecurityMode.OFF));
        assertThat(access.effectiveMode()).isEqualTo(SecurityMode.OFF);
    }

    @Test
    void invalidPolicyFailsStartupWhenTheStartupModeIsNotOff() {
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);
        Map<String, Object> invalid = policy("permissive");
        invalid.put("fleet.security.http.routes.ai-agent-api.paths[0]", "/api/{unclosed");

        runner(invalid).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("fleet.security.http.routes.ai-agent-api.paths");
        });
    }

    @Test
    void invalidPolicyIsToleratedWhenTheStartupModeIsOff() {
        SecurityStartupModes.record("http", SecurityMode.OFF);
        Map<String, Object> invalid = policy("off");
        invalid.put("fleet.security.http.default-callers[0]", "Not A Service");

        runner(invalid).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void routeNamesMayNotShadowTheBuiltInRoutes() {
        MockEnvironment environment = HttpAccessPolicyTest.policyEnvironment("strict")
                .withProperty("fleet.security.http.routes.management.service", "user")
                .withProperty("fleet.security.http.routes.management.paths[0]", "/api/**")
                .withProperty("fleet.security.http.routes.management.callers[0]", "rag");

        assertThatThrownBy(() -> HttpSecurityPolicy.bind(environment).validate())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("management");
    }

    @Test
    void missingTrustDomainIsInvalid() {
        MockEnvironment environment = HttpAccessPolicyTest.policyEnvironment("strict");
        environment.setProperty("fleet.security.trust-domain", "");

        assertThatThrownBy(() -> HttpSecurityPolicy.bind(environment).validate())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("fleet.security.trust-domain");
    }

    /** HTTP 启动模式不是 off 时自动配置要登记证书包，生产里身份来源一定在（FleetWorkloadIdentityAutoConfiguration），这里用替身。 */
    private static ApplicationContextRunner runner(Map<String, Object> initial) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FleetHttpSecurityAutoConfiguration.class))
                .withBean(WorkloadIdentitySource.class, () -> new FakeIdentitySource(TestPki.create("github-dev"), "user"))
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource(SOURCE, initial)));
    }

    /** 等同 Nacos 推送：换掉属性源，再按变化的键发布 {@link EnvironmentChangeEvent}。 */
    private static void push(AssertableApplicationContext context, Map<String, Object> policy) {
        MapPropertySource previous = (MapPropertySource) context.getEnvironment().getPropertySources().get(SOURCE);
        Set<String> changed = new HashSet<>(previous.getSource().keySet());
        changed.addAll(policy.keySet());
        push(context, policy, changed);
    }

    private static void push(AssertableApplicationContext context, Map<String, Object> policy, Set<String> changed) {
        context.getEnvironment().getPropertySources().replace(SOURCE, new MapPropertySource(SOURCE, policy));
        context.publishEvent(new EnvironmentChangeEvent(context.getSourceApplicationContext(), changed));
    }

    private static Map<String, Object> policy(String mode) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("fleet.security.trust-domain", "github-dev");
        policy.put("fleet.security.http.mode", mode);
        policy.put("fleet.security.http.management-callers[0]", "prometheus");
        policy.put("fleet.security.http.default-callers[0]", "gateway");
        policy.put("fleet.security.http.routes.ai-agent-api.service", "ai-agent");
        policy.put("fleet.security.http.routes.ai-agent-api.paths[0]", "/api/agents/**");
        policy.put("fleet.security.http.routes.ai-agent-api.callers[0]", "gateway");
        policy.put("fleet.security.http.routes.ai-agent-api.callers[1]", "ai");
        return policy;
    }

    private double counter(String result) {
        Counter counter = registry.find("fleet.http.identity.policy.updates").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static Optional<SpiffeId> peer(String service) {
        return Optional.of(SpiffeId.forService("github-dev", service));
    }
}
