package com.kellen.config.web;

import com.kellen.security.config.TenantProperties;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.TrafficGovernanceProperties;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web MVC 请求拦截器配置。
 *
 * <p>这里注册的拦截器只作用于业务 Controller 的 HandlerMapping，Actuator 端点由 Boot 独立的
 * HandlerMapping 处理、不会经过这些拦截器；Actuator 访问保护见 {@code ActuatorSecurityConfig}。</p>
 *
 * <p>另外注册认证之前的灰度过滤器 {@link CanaryGrantBindingFilter}：它是 Servlet 过滤器，所有路径（含 Actuator）
 * 都会经过，但只写入有效凭据的上下文、不拒绝，不带凭据头的请求（如 Prometheus 抓取）不受影响。</p>
 *
 * @author 孙凯伦
 */
@Configuration
@EnableConfigurationProperties({TenantProperties.class, TrafficGovernanceProperties.class})
public class ReqConfig implements WebMvcConfigurer {

    /**
     * 租户配置属性。
     */
    private final TenantProperties tenantProperties;

    /**
     * 流量治理配置属性。
     */
    private final TrafficGovernanceProperties trafficGovernanceProperties;

    /**
     * 灰度规则，由 {@code CanaryAutoConfiguration} 提供。
     */
    private final CanaryPolicy canaryPolicy;

    /**
     * 构造 Web MVC 请求拦截器配置。
     *
     * @param tenantProperties            租户配置属性
     * @param trafficGovernanceProperties 流量治理配置属性
     * @param canaryPolicy                灰度规则
     */
    public ReqConfig(TenantProperties tenantProperties, TrafficGovernanceProperties trafficGovernanceProperties,
                     CanaryPolicy canaryPolicy) {
        this.tenantProperties = tenantProperties; // 保存租户配置，供请求拦截器使用。
        this.trafficGovernanceProperties = trafficGovernanceProperties; // 保存流量治理配置，供请求拦截器使用。
        this.canaryPolicy = canaryPolicy;
    }

    /**
     * 认证之前写入灰度与流量治理上下文的过滤器：排在 Spring Security 过滤器链之前，只处理 REQUEST 派发。
     * 过滤器实例在这里创建、本身不声明为 Bean，避免 Spring Boot 把它再注册一次。
     *
     * @return 过滤器注册
     */
    @Bean
    public FilterRegistrationBean<CanaryGrantBindingFilter> canaryGrantBindingFilter() {
        FilterRegistrationBean<CanaryGrantBindingFilter> registration =
                new FilterRegistrationBean<>(new CanaryGrantBindingFilter(trafficGovernanceProperties, canaryPolicy));
        registration.setOrder(CanaryGrantBindingFilter.ORDER);
        registration.setDispatcherTypes(DispatcherType.REQUEST);
        registration.addUrlPatterns("/*");
        return registration;
    }

    /**
     * 注册 Web MVC 请求拦截器。
     *
     * @param registry 拦截器注册器
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ReqInterceptor(tenantProperties, trafficGovernanceProperties, canaryPolicy)).addPathPatterns("/**");
    }
}
