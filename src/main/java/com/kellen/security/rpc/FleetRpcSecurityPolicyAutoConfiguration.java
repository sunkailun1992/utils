package com.kellen.security.rpc;

import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;

/**
 * 服务间调用的安全策略（{@code fleet.security.rpc}，信任域取共用的 {@code fleet.security.trust-domain}），总是注册。判定读不可变快照；Nacos 推送后整份重新绑定，校验通过才替换，
 * 删掉的接口与调用方立即失效，坏推送保留上一份（见 {@link RpcSecurityPolicySource}）。
 */
@AutoConfiguration
public class FleetRpcSecurityPolicyAutoConfiguration {

    static final String PREFIX = "fleet.security.rpc";

    /**
     * 策略快照，初值取启动时从环境绑定的策略。策略不注册成 {@code @ConfigurationProperties} bean（见 {@link RpcSecurityPolicySource}）。
     *
     * @param environment 环境
     * @return 快照
     */
    @Bean
    @ConditionalOnMissingBean
    public RpcSecurityPolicySource rpcSecurityPolicySource(Environment environment) {
        return new RpcSecurityPolicySource(bind(environment));
    }

    /**
     * 判定用的策略。
     *
     * @param source 策略快照
     * @return 策略
     */
    @Bean
    @ConditionalOnMissingBean
    public RpcAccessPolicy rpcAccessPolicy(RpcSecurityPolicySource source) {
        return new RpcAccessPolicy(source);
    }

    /**
     * Spring Cloud 发布配置变更事件时重新绑定策略。
     *
     * @param source      策略快照
     * @param environment 环境
     * @return 监听器
     */
    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.context.environment.EnvironmentChangeEvent")
    PolicyRefresher rpcSecurityPolicyRefresher(RpcSecurityPolicySource source, ConfigurableEnvironment environment) {
        return new PolicyRefresher(source, environment);
    }

    /**
     * 变更的键里有 {@code fleet.security.rpc.*} 或共用的信任域就从环境里整份重新绑定；坏推送由快照拒收并计数，不抛出，不影响其余监听。
     */
    static final class PolicyRefresher implements ApplicationListener<EnvironmentChangeEvent>, Ordered {

        private final RpcSecurityPolicySource source;

        private final ConfigurableEnvironment environment;

        PolicyRefresher(RpcSecurityPolicySource source, ConfigurableEnvironment environment) {
            this.source = source;
            this.environment = environment;
        }

        @Override
        public void onApplicationEvent(EnvironmentChangeEvent event) {
            if (event.getKeys().stream().anyMatch(key -> key.startsWith(PREFIX)
                    || key.equals(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN))) {
                source.update(() -> bind(environment));
            }
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }

    /**
     * 从环境绑定一份策略；没配就是默认值（off）。信任域只取共用的 {@code fleet.security.trust-domain}（RPC 与 HTTP 一致），
     * 第一期的 {@code fleet.security.rpc.trust-domain} 不再读。
     *
     * @param environment 环境
     * @return 策略
     */
    static RpcSecurityProperties bind(Environment environment) {
        Binder binder = Binder.get(environment);
        RpcSecurityProperties policy = binder.bind(PREFIX, RpcSecurityProperties.class).orElseGet(RpcSecurityProperties::new);
        policy.setTrustDomain(binder.bind(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN, String.class).orElse(null));
        return policy;
    }
}
