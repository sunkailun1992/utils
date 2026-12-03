package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.autoconfigure.ConfigurationPropertiesRebinderAutoConfiguration;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.kellen.security.rpc.RpcAccessReason.CALLER_NOT_ALLOWED;
import static com.kellen.security.rpc.RpcAccessReason.INTERFACE_NOT_IN_POLICY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nacos 推送策略后，Spring Cloud 发布 {@link EnvironmentChangeEvent} 重绑配置；删掉的接口与调用方必须立即失效，
 * 不能因为重绑 Map 时合并旧条目而继续放行（计划 Review Focus 1）。
 *
 * <p>本用例直接把 {@link RpcSecurityProperties} 注册成配置属性 bean、按它自己的前缀绑定，所以信任域写在
 * {@code fleet.security.rpc.trust-domain}；生产不这样注册，由策略绑定从共用的 {@code fleet.security.trust-domain} 填入
 * （见 RpcSecurityPolicyRefreshTest）。</p>
 */
class RpcSecurityPropertiesRefreshTest {

    private static final String SECURITY_CONTEXT = "com.kellen.security.oauth2.SecurityContextRpcService";

    private static final String USER_RPC = "com.kellen.rpc.user.UserRpcService";

    private static final String SOURCE = "nacos-fleet-security-policy";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesRebinderAutoConfiguration.class))
            .withUserConfiguration(PolicyConfiguration.class)
            .withInitializer(context -> context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource(SOURCE, initialPolicy())));

    @Test
    void removingAnInterfaceOrCallerTakesEffectAfterRefresh() {
        runner.run(context -> {
            RpcAccessPolicy policy = context.getBean(RpcAccessPolicy.class);
            assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("rag"))).allowed()).isTrue();
            assertThat(policy.checkCaller(USER_RPC, Optional.of(id("message"))).allowed()).isTrue();

            Map<String, Object> refreshed = new LinkedHashMap<>();
            refreshed.put("fleet.security.rpc.mode", "strict");
            refreshed.put("fleet.security.rpc.trust-domain", "github-dev");
            refreshed.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].provider", "user");
            refreshed.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].callers[0]", "ai");
            push(context, refreshed);

            assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("rag"))).reason()).isEqualTo(CALLER_NOT_ALLOWED);
            assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("ai"))).allowed()).isTrue();
            assertThat(policy.checkCaller(USER_RPC, Optional.of(id("message"))).reason()).isEqualTo(INTERFACE_NOT_IN_POLICY);
        });
    }

    @Test
    void bindsBracketedInterfaceNames() {
        runner.run(context -> assertThat(context.getBean(RpcSecurityProperties.class).getServices())
                .containsKeys(SECURITY_CONTEXT, USER_RPC));
    }

    /** 等同 Nacos 推送：换掉属性源，再按变化的键发布 {@link EnvironmentChangeEvent}（事件来源必须是真实的应用上下文，重绑器只认它）。 */
    private static void push(AssertableApplicationContext context, Map<String, Object> policy) {
        MapPropertySource previous = (MapPropertySource) context.getEnvironment().getPropertySources().get(SOURCE);
        Set<String> changed = new HashSet<>(previous.getSource().keySet());
        changed.addAll(policy.keySet());
        context.getEnvironment().getPropertySources().replace(SOURCE, new MapPropertySource(SOURCE, policy));
        context.publishEvent(new EnvironmentChangeEvent(context.getSourceApplicationContext(), changed));
    }

    private static Map<String, Object> initialPolicy() {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("fleet.security.rpc.mode", "strict");
        policy.put("fleet.security.rpc.trust-domain", "github-dev");
        policy.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].provider", "user");
        policy.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].callers[0]", "ai");
        policy.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].callers[1]", "rag");
        policy.put("fleet.security.rpc.services.[" + USER_RPC + "].provider", "user");
        policy.put("fleet.security.rpc.services.[" + USER_RPC + "].callers[0]", "message");
        return policy;
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RpcSecurityProperties.class)
    static class PolicyConfiguration {

        @Bean
        RpcAccessPolicy rpcAccessPolicy(RpcSecurityProperties properties) {
            return new RpcAccessPolicy(() -> properties);
        }
    }
}
