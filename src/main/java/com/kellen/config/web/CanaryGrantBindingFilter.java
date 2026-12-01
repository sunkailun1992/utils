package com.kellen.config.web;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.TrafficGovernanceProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 在 Spring Security 认证之前写入灰度授权与流量治理上下文。
 *
 * <p>资源服务器认证时，缓存未命中就经 Dubbo 调 user 的 {@code resolve} 取业务上下文，{@code DubboCanaryClusterFilter}
 * 按当时的 {@link CanaryContext} 选择灰度或稳定实例。{@link ReqInterceptor} 是 Spring MVC 拦截器，在 DispatcherServlet
 * 里执行，晚于整条安全过滤器链，所以认证阶段的这次调用以前总是按稳定流量路由：本机只有灰度实例时返回 503；有稳定实例时，
 * 灰度用户的认证查询会落到稳定版 user。本过滤器排在安全链之前（Spring Boot 默认 -100），与 Spring Boot 观测过滤器
 * （{@code HIGHEST_PRECEDENCE + 1}）让请求级上下文覆盖认证阶段是同一做法。</p>
 *
 * <p>只写入、不拒绝：授权有效才写入，没带或无效时什么都不写、照常放行，只在请求上留 {@link #GRANT_REJECTED_ATTRIBUTE} 标记，
 * 资源服务器据此不让这个请求的业务上下文经过缓存。拒绝仍由 {@link ReqInterceptor} 在认证之后做，
 * 不带令牌直连仍先回 401，状态码与以前相同。顺序取 {@code HIGHEST_PRECEDENCE + 14}，排在 ai-agent 的
 * {@code AgentCanaryFilter}（+15）之前，后者对 {@code /api/agents/**} 仍有最终决定权。只处理 REQUEST 派发，返回时恢复
 * 进入前的上下文；只经 {@link ReqConfig} 的 {@code FilterRegistrationBean} 注册一次，本身不声明为 Bean。</p>
 *
 * @author 孙凯伦
 */
public class CanaryGrantBindingFilter extends OncePerRequestFilter {

    /**
     * 注册顺序：在 Spring Boot 观测过滤器之后、Spring Security 过滤器链与 ai-agent 的 AgentCanaryFilter 之前。
     */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 14;

    /**
     * 请求属性：值为 {@link Boolean#TRUE} 表示灰度核验没通过（没带授权而本实例要求授权，或授权无效），这个请求随后会被
     * {@link ReqInterceptor} 拒绝。资源服务器见到它就不让业务上下文经过缓存：灰度实例上没有灰度上下文，结果却由本实例的
     * 灰度代码算出（本服务就是提供方时），照常缓存会记进 {@code stable} 一路。
     */
    public static final String GRANT_REJECTED_ATTRIBUTE = CanaryGrantBindingFilter.class.getName() + ".GRANT_REJECTED";

    /**
     * 流量治理配置。
     */
    private final TrafficGovernanceProperties properties;

    /**
     * 构造认证前的灰度授权过滤器。
     *
     * @param properties 流量治理配置
     */
    public CanaryGrantBindingFilter(TrafficGovernanceProperties properties) {
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        CanaryContext.Snapshot previousCanary = CanaryContext.get();
        TrafficGovernanceContext.Snapshot previousTraffic = TrafficGovernanceContext.get();
        CanaryContext.clear();
        TrafficGovernanceContext.clear();
        try {
            CanaryRequestContext.Check check = CanaryRequestContext.check(request, properties.getCanary());
            if (!check.accepted()) {
                request.setAttribute(GRANT_REJECTED_ATTRIBUTE, Boolean.TRUE);
            }
            CanaryContext.set(check.snapshot());
            TrafficGovernanceContext.set(CanaryRequestContext.trafficSnapshot(request, properties));
            chain.doFilter(request, response);
        } finally {
            CanaryContext.set(previousCanary);
            TrafficGovernanceContext.set(previousTraffic);
        }
    }
}
