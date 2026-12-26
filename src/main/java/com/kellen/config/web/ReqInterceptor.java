package com.kellen.config.web;

import com.kellen.observability.fleet.TrafficRouteObservation;

import com.kellen.security.config.TenantProperties;
import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.TrafficGovernanceProperties;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryRules;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.commons.lang3.StringUtils;
import com.kellen.observability.TraceContextSnapshot;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.ModelAndView;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * HTTP 请求上下文拦截器。
 *
 * <p>租户只取认证上下文：资源服务器按访问令牌与 {@code X-Tenant-Id}（经 user 服务校验归属）给出活动租户，
 * 任何 HTTP 头都不能覆盖或补足租户；没有认证用户的请求（公开入口、机器调用）不带租户上下文。
 * Dubbo/MQ 的上下文协议不由此 MVC 拦截器修改。请求结束后清理上下文。</p>
 *
 * <p>灰度：认证之前已由 {@link CanaryGrantBindingFilter} 核对凭据并写入上下文（只写入、不拒绝），让认证阶段的 Dubbo 调用
 * 按灰度路由；这里在认证之后按同一次核对的结果（{@link CanaryRequestContext}）拒绝没通过的请求，并再写入一次。</p>
 *
 * @author 孙凯伦
 */
public class ReqInterceptor implements AsyncHandlerInterceptor {

    /**
     * 租户配置属性。
     */
    private final TenantProperties tenantProperties;

    /**
     * 流量治理配置属性。
     */
    private final TrafficGovernanceProperties trafficGovernanceProperties;

    /**
     * 灰度规则。
     */
    private final CanaryPolicy canaryPolicy;

    /**
     * 构造 HTTP 请求上下文拦截器。
     *
     * @param tenantProperties            租户配置属性
     * @param trafficGovernanceProperties 流量治理配置属性
     * @param canaryPolicy                灰度规则
     */
    public ReqInterceptor(TenantProperties tenantProperties, TrafficGovernanceProperties trafficGovernanceProperties,
                          CanaryPolicy canaryPolicy) {
        this.tenantProperties = tenantProperties; // 保存租户配置，决定是否建立租户上下文。
        this.trafficGovernanceProperties = trafficGovernanceProperties; // 保存流量治理配置，供请求头解析使用。
        this.canaryPolicy = canaryPolicy;
    }

    /**
     * 请求进入 Controller 前初始化上下文。
     *
     * @param request  当前HTTP请求
     * @param response 当前HTTP响应
     * @param handler  处理器对象
     * @return true 表示继续执行请求
     * @throws Exception 拦截器异常
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        CanaryContext.clear();
        if (!bindCanaryContext(request)) {
            TrafficRouteObservation.record("http_provider", lane(), "rejected");
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        if (!initTenantContext()) {
            TenantContextHolder.clear();
            TrafficGovernanceContext.clear();
            CanaryContext.clear();
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        if (CanaryContext.get() != null) {
            TrafficRouteObservation.record("http_provider", lane(), "selected");
        }
        initTrafficGovernanceContext(request); // 从请求头初始化发布版本、泳道和灰度 tag 上下文。
        String traceId = TraceContextSnapshot.capture().traceId();
        if (traceId != null) response.setHeader("traceId", traceId);
        return AsyncHandlerInterceptor.super.preHandle(request, response, handler); // 继续执行后续处理链。
    }

    /**
     * Controller 执行后处理。
     *
     * @param request      当前HTTP请求
     * @param response     当前HTTP响应
     * @param handler      处理器对象
     * @param modelAndView 模型视图
     * @throws Exception 拦截器异常
     */
    @Override
    public void postHandle(HttpServletRequest request, HttpServletResponse response, Object handler, ModelAndView modelAndView) throws Exception {
        AsyncHandlerInterceptor.super.postHandle(request, response, handler, modelAndView); // 保留 Spring 默认后置处理行为。
    }

    /**
     * 请求完成后清理上下文。
     *
     * @param request  当前HTTP请求
     * @param response 当前HTTP响应
     * @param handler  处理器对象
     * @param ex       请求异常
     * @throws Exception 拦截器异常
     */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) throws Exception {
        TenantContextHolder.clear(); // 请求完成后清理租户上下文，避免线程复用串租户。
        CanaryContext.clear();
        TrafficGovernanceContext.clear(); // 请求完成后清理流量治理上下文，避免线程复用串版本或泳道。
        AsyncHandlerInterceptor.super.afterCompletion(request, response, handler, ex); // 保留 Spring 默认完成处理行为。
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                               Object handler) {
        CanaryContext.clear();
    }

    /**
     * 按入口核对的结果写入灰度上下文。
     *
     * @param request 当前HTTP请求
     * @return false 表示核对没通过，应拒绝请求
     */
    private boolean bindCanaryContext(HttpServletRequest request) {
        CanaryRequestContext.Check check = CanaryRequestContext.check(request, canaryPolicy);
        if (check.snapshot() != null) {
            CanaryContext.set(check.snapshot());
        }
        return check.accepted();
    }

    /**
     * @return 本实例所在的泳道，观测用
     */
    private String lane() {
        return canaryPolicy.rules().instance() ? CanaryRules.CANARY_LANE : CanaryRules.STABLE_LANE;
    }

    /**
     * 按认证上下文初始化租户上下文。
     *
     * @return false 表示已认证用户没有活动租户，应拒绝请求
     */
    private boolean initTenantContext() {
        if (!tenantProperties.isEnabled()) {
            return true; // 未开启租户时不建立租户上下文。
        }
        SecurityUser user = UserContextHolder.get();
        if (user == null) {
            // 未认证的受保护请求已由资源服务器过滤链拒绝；公开入口与机器调用不带租户上下文，不能从 HTTP 请求头补租户。
            TenantContextHolder.clear();
            return true;
        }
        if (StringUtils.isBlank(user.getTenantId())) {
            return false; // 已认证但没有活动租户的用户不能用请求头补足租户。
        }
        TenantContextHolder.setTenantId(user.getTenantId()); // 活动租户已由 user 服务按 X-Tenant-Id 校验，HTTP 头不得覆盖。
        return true;
    }

    /**
     * 从请求头初始化流量治理上下文。
     *
     * @param request 当前HTTP请求
     */
    private void initTrafficGovernanceContext(HttpServletRequest request) {
        TrafficGovernanceContext.Snapshot snapshot = CanaryRequestContext.trafficSnapshot(request, trafficGovernanceProperties);
        if (snapshot != null) {
            TrafficGovernanceContext.set(snapshot);
        }
    }
}
