package com.kellen.security.http;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;

/**
 * 内部 HTTP 的环境后处理器，在配置导入（Nacos 等）之后运行：第一次运行时按 {@code fleet.security.http.mode} 锁定本 JVM 的 HTTP 启动
 * 模式（记进 {@link SecurityStartupModes}），以后配置刷新重跑时沿用记下的模式（设计：启动时 off 就一直是 off）。
 */
public class FleetHttpSecurityEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 模式的配置键。 */
    public static final String MODE = HttpSecurityPolicy.PREFIX + ".mode";

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 10;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (SecurityStartupModes.of(HttpAccessPolicy.LINK).isEmpty()) {
            SecurityStartupModes.record(HttpAccessPolicy.LINK, startupMode(environment));
        }
    }

    /**
     * 按这个环境的配置算 HTTP 启动模式：{@code fleet.security.http.mode}，没配就是 off。
     *
     * @param environment 环境
     * @return 启动模式
     * @throws IllegalStateException 取值不是 off、permissive、strict 之一
     */
    public static SecurityMode startupMode(Environment environment) {
        String value = environment.getProperty(MODE);
        try {
            return SecurityMode.parse(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(MODE + " 只能是 off、permissive、strict（YAML 里 off 要加引号）：" + value, e);
        }
    }
}
