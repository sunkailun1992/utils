package com.kellen.security.http.servlet;

import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.oauth2.FleetSecurityErrorHandler;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;

/**
 * servlet 服务的 HTTP 身份过滤器（HTTP 启动模式不是 off 时）。过滤器只挂在 Actuator 链与资源服务器链里
 * （{@code ActuatorSecurityConfig}、{@code FleetResourceServerAutoConfiguration}），独立管理端口经同一个 {@code springSecurityFilterChain}
 * 一并覆盖；这里关掉 Spring Boot 把过滤器 Bean 自动注册到 Servlet 容器（否则同一请求先在容器里跑一遍）。
 */
@AutoConfiguration(after = FleetHttpSecurityAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(FleetHttpSecurityAutoConfiguration.OnHttpStartupModeNotOff.class)
public class FleetHttpPeerIdentityAutoConfiguration {

    /**
     * @param policy      判定策略
     * @param environment 环境（取服务名）
     * @return 身份过滤器
     */
    @Bean
    public HttpPeerIdentityFilter httpPeerIdentityFilter(HttpAccessPolicy policy, Environment environment) {
        String serviceName = environment.getProperty("spring.application.name");
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalStateException("内部 HTTP 的安全模式不是 off，但 spring.application.name 未配置");
        }
        return new HttpPeerIdentityFilter(policy, serviceName, new FleetSecurityErrorHandler());
    }

    /**
     * @param filter 身份过滤器
     * @return 不往 Servlet 容器注册的登记
     */
    @Bean
    public FilterRegistrationBean<HttpPeerIdentityFilter> httpPeerIdentityFilterRegistration(HttpPeerIdentityFilter filter) {
        FilterRegistrationBean<HttpPeerIdentityFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
