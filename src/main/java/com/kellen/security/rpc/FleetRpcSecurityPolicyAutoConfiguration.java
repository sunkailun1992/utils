package com.kellen.security.rpc;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * 服务间调用的安全策略（{@code fleet.security.rpc}），总是注册。判定读不可变快照；Nacos 推送后整份重新绑定，校验通过才替换，
 * 删掉的接口与调用方立即失效，坏推送保留上一份（见 {@link RpcSecurityPolicySource}）。
 */
@AutoConfiguration
@EnableConfigurationProperties(RpcSecurityProperties.class)
public class FleetRpcSecurityPolicyAutoConfiguration {

    static final String PREFIX = "fleet.security.rpc";

    /**
     * 策略快照，初值取启动时绑定的配置。
     *
     * @param properties 启动时绑定的配置
     * @return 快照
     */
    @Bean
    @ConditionalOnMissingBean
    public RpcSecurityPolicySource rpcSecurityPolicySource(RpcSecurityProperties properties) {
        return new RpcSecurityPolicySource(properties);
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
     * 变更的键里有 {@code fleet.security.rpc.*} 就从环境里整份重新绑定。排在 Spring Cloud 的配置重绑之前：
     * 坏推送时那边会抛异常、中断后面的监听，这里要先记下拒收。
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
            if (event.getKeys().stream().anyMatch(key -> key.startsWith(PREFIX))) {
                source.update(() -> Binder.get(environment).bind(PREFIX, RpcSecurityProperties.class)
                        .orElseGet(RpcSecurityProperties::new));
            }
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }
}
