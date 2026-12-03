package com.kellen.security.http.servlet;

import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.oauth2.FleetSecurityErrorHandler;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;

import java.util.List;

/**
 * servlet 服务的 HTTP 身份过滤器（HTTP 启动模式不是 off 时）。
 *
 * <ul>
 *   <li>挂到每一条安全链：发布 {@code Customizer<HttpSecurity>}，Spring Security 7 把它应用到每个 {@link HttpSecurity}，
 *   utils 的 Actuator 链、资源服务器链与服务自己加的链都覆盖到（终审 I1）；独立管理端口经同一个 {@code springSecurityFilterChain} 一并覆盖。</li>
 *   <li>启动守卫：{@link FilterChainProxy} 里每条链（含 {@code web.ignoring()} 生成的空链）都必须有身份过滤器，否则启动失败——
 *   漏挂就等于这条链上的请求不核对调用方（同第一期：Dubbo 的 filter 去掉身份过滤器即启动失败）。</li>
 *   <li>关掉 Spring Boot 把过滤器 Bean 自动注册到 Servlet 容器（否则同一请求先在容器里跑一遍）。</li>
 * </ul>
 */
@AutoConfiguration(after = FleetHttpSecurityAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(FleetHttpSecurityAutoConfiguration.OnHttpStartupModeNotOff.class)
public class FleetHttpPeerIdentityAutoConfiguration {

    /** Spring Security 的过滤器链 Bean 名（{@code WebSecurityConfiguration}）。 */
    static final String FILTER_CHAIN_BEAN = "springSecurityFilterChain";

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

    /**
     * 每条用 {@link HttpSecurity} 建的安全链都在 {@link SecurityContextHolderFilter} 之前挂身份过滤器（令牌校验与运维令牌之前）。
     *
     * @param filter 身份过滤器
     * @return 应用到每个 HttpSecurity 的定制
     */
    @Bean
    public Customizer<HttpSecurity> httpPeerIdentityCustomizer(HttpPeerIdentityFilter filter) {
        return http -> http.addFilterBefore(filter, SecurityContextHolderFilter.class);
    }

    /**
     * @param beanFactory 取 {@code springSecurityFilterChain}
     * @return 启动守卫：任一条链缺身份过滤器、或找不到 Spring Security 的过滤器链，都启动失败
     */
    @Bean
    public SmartInitializingSingleton httpPeerIdentityChainGuard(BeanFactory beanFactory) {
        return () -> {
            Object proxy = beanFactory.containsBean(FILTER_CHAIN_BEAN) ? beanFactory.getBean(FILTER_CHAIN_BEAN) : null;
            if (!(proxy instanceof FilterChainProxy chains)) {
                throw new IllegalStateException("内部 HTTP 的安全模式不是 off，但找不到 Spring Security 的过滤器链，身份过滤器无处可挂");
            }
            List<String> missing = chains.getFilterChains().stream()
                    .filter(chain -> chain.getFilters().stream().noneMatch(HttpPeerIdentityFilter.class::isInstance))
                    .map(FleetHttpPeerIdentityAutoConfiguration::describe)
                    .toList();
            if (!missing.isEmpty()) {
                throw new IllegalStateException("内部 HTTP 的安全模式不是 off，但这些安全链没有身份过滤器（请求会不核对调用方）："
                        + String.join("；", missing) + "。安全链请用注入的 HttpSecurity 构建，不要用 web.ignoring() 绕开 Spring Security");
            }
        };
    }

    private static String describe(SecurityFilterChain chain) {
        return chain instanceof DefaultSecurityFilterChain defaults ? String.valueOf(defaults.getRequestMatcher())
                : chain.getClass().getName();
    }
}
