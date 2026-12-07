package com.kellen.security.txn;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * 用户上下文模式与业务核对守卫，总是注册（同服务间调用的安全策略）：没配时模式是 off，什么也不做；配了不是 off 而传输层不都是 strict 时
 * 启动失败。Nacos 推送后按 {@link UserContextModes#refresh} 重读，坏推送保留上一份。
 */
@AutoConfiguration
public class FleetUserContextAutoConfiguration {

    /**
     * 用户上下文模式，初值取启动时的配置。
     *
     * @param environment 环境
     * @return 用户上下文模式
     */
    @Bean
    @ConditionalOnMissingBean
    public UserContextModes userContextModes(Environment environment) {
        return new UserContextModes(environment);
    }

    /**
     * 给业务代码做核对用的守卫。
     *
     * @param modes 用户上下文模式
     * @return 守卫
     */
    @Bean
    @ConditionalOnMissingBean
    public UserContextGuard userContextGuard(UserContextModes modes) {
        return new UserContextGuard(modes);
    }

    /**
     * Spring Cloud 发布配置变更事件时重读三个模式。
     *
     * @param modes       用户上下文模式
     * @param environment 环境
     * @return 监听器
     */
    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.context.environment.EnvironmentChangeEvent")
    ModesRefresher userContextModesRefresher(UserContextModes modes, Environment environment) {
        return new ModesRefresher(modes, environment);
    }

    /**
     * 变更的键里有三个模式之一（或 {@code fleet.security.user-context.*}）就从环境里重读；坏推送由 {@link UserContextModes} 拒收并记
     * ERROR，不抛出，不影响其余监听。
     */
    static final class ModesRefresher implements ApplicationListener<EnvironmentChangeEvent> {

        private static final String PREFIX = "fleet.security.user-context.";

        private final UserContextModes modes;

        private final Environment environment;

        ModesRefresher(UserContextModes modes, Environment environment) {
            this.modes = modes;
            this.environment = environment;
        }

        @Override
        public void onApplicationEvent(EnvironmentChangeEvent event) {
            if (event.getKeys().stream().anyMatch(key -> key.startsWith(PREFIX) || key.equals(UserContextModes.RPC_KEY)
                    || key.equals(UserContextModes.HTTP_KEY))) {
                modes.refresh(environment);
            }
        }
    }
}
