package com.kellen.security.http.servlet;

import com.kellen.security.http.HttpAccessDecision;
import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.http.HttpAccessReason;
import com.kellen.security.http.HttpIdentityDecisions;
import com.kellen.security.http.HttpSecurityPolicy;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SpiffeId;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按策略表的 HTTP 部分核对调用方身份（设计第二期；计划取舍 4：同一个过滤器加进 Actuator 链与资源服务器链，排在
 * {@code SecurityContextHolderFilter} 之前，不用 {@code x509()}——那会把证书当成认证主体，而主体是用户令牌）。
 *
 * <ol>
 *   <li>对端身份只取 TLS 握手验过的客户端证书（{@code jakarta.servlet.request.X509Certificate}），不取请求头。</li>
 *   <li>路由：Actuator 端点与独立管理端口上的请求为管理路由；其余按服务名与路径取具名路由，都不中为默认路由。</li>
 *   <li>放行：记 {@code allowed}，身份放进请求属性（{@link HttpCallerIdentity}）。不放行时按实时生效的模式：strict 交给统一的
 *   403 处理，permissive 记 {@code would_reject} 后照常往下走。</li>
 *   <li>匿名探针：策略开了 {@code anonymous-probes} 时，没有客户端证书的 GET 存活、就绪探针（Actuator 端点）在第 2 步之前放行，
 *   记 {@code allowed} 与原因 {@code anonymous_probe}；出示了证书的照旧按上面核对。缺省关，只给 Kubernetes 的 kubelet 探针用。</li>
 * </ol>
 *
 * <p>原有的应用层认证（访问令牌、运维令牌）都在它之后照旧，mTLS 是在它们之下多加的一层。HTTP 启动模式是 off 时不注册。</p>
 */
public class HttpPeerIdentityFilter extends OncePerRequestFilter implements ApplicationListener<WebServerInitializedEvent> {

    private static final String PEER_CERTIFICATES = "jakarta.servlet.request.X509Certificate";

    private final HttpAccessPolicy policy;

    private final String serviceName;

    private final AccessDeniedHandler denied;

    private final RequestMatcher endpoints = EndpointRequest.toAnyEndpoint();

    private final AtomicInteger managementPort = new AtomicInteger(-1);

    /**
     * @param policy      判定策略
     * @param serviceName 本服务名（{@code spring.application.name}）
     * @param denied      strict 下拒绝时的 403 处理
     */
    public HttpPeerIdentityFilter(HttpAccessPolicy policy, String serviceName, AccessDeniedHandler denied) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.serviceName = Objects.requireNonNull(serviceName, "serviceName");
        this.denied = Objects.requireNonNull(denied, "denied");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<SpiffeId> peer = peer(request);
        String path = path(request);
        boolean management = isManagement(request);
        if (peer.isEmpty() && management && policy.anonymousProbe(request.getMethod(), path)) {
            // Kubernetes 的 kubelet 探针不带客户端证书：策略开了才放行，只认 Actuator 的存活与就绪两个路径；请求属性里不放调用方身份。
            HttpIdentityDecisions.record("server", new HttpAccessDecision(HttpSecurityPolicy.MANAGEMENT_ROUTE,
                    HttpAccessReason.ANONYMOUS_PROBE, peer), "allowed");
            chain.doFilter(request, response);
            return;
        }
        String route = policy.routeOf(serviceName, path, management);
        HttpAccessDecision decision = policy.check(route, peer);
        if (decision.allowed()) {
            HttpIdentityDecisions.record("server", decision, "allowed");
            request.setAttribute(HttpCallerIdentity.ATTRIBUTE, peer.orElseThrow());
            chain.doFilter(request, response);
            return;
        }
        if (policy.effectiveMode() == SecurityMode.STRICT) {
            HttpIdentityDecisions.record("server", decision, "rejected");
            denied.handle(request, response, new AccessDeniedException("调用方身份不被允许访问路由 " + route + "（" + decision.reason() + "）"));
            return;
        }
        HttpIdentityDecisions.record("server", decision, "would_reject");
        chain.doFilter(request, response);
    }

    /**
     * 记下独立管理端口（其子上下文的 Web 服务器初始化时发布，事件会传到本上下文）：那个端口上的请求都算管理路由。
     */
    @Override
    public void onApplicationEvent(WebServerInitializedEvent event) {
        if ("management".equals(event.getApplicationContext().getServerNamespace())) {
            managementPort.set(event.getWebServer().getPort());
        }
    }

    private boolean isManagement(HttpServletRequest request) {
        int port = managementPort.get();
        return (port > 0 && request.getLocalPort() == port) || endpoints.matches(request);
    }

    private static Optional<SpiffeId> peer(HttpServletRequest request) {
        if (request.getAttribute(PEER_CERTIFICATES) instanceof X509Certificate[] chain && chain.length > 0) {
            return SpiffeId.fromCertificate(chain[0]);
        }
        return Optional.empty();
    }

    private static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        return context != null && !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
    }
}
