package com.kellen.security.http;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;

import java.util.Objects;
import java.util.Optional;

/**
 * 按策略表的 HTTP 部分判定调用方。不缓存：每次都读策略快照的当前一份，Nacos 推送后立即生效。
 */
public class HttpAccessPolicy {

    /** {@link SecurityStartupModes} 里 HTTP 链路的名字。 */
    public static final String LINK = "http";

    /** 存活探针路径：Spring Boot 健康端点的 liveness 分组，Actuator 用缺省的 {@code /actuator} 前缀。 */
    public static final String LIVENESS_PATH = "/actuator/health/liveness";

    /** 就绪探针路径：健康端点的 readiness 分组。 */
    public static final String READINESS_PATH = "/actuator/health/readiness";

    private final HttpSecurityPolicySource source;

    /**
     * @param source 策略快照
     */
    public HttpAccessPolicy(HttpSecurityPolicySource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    /**
     * 定路由：管理请求（Actuator 端点、独立管理端口上的请求）为 {@code management}；否则取第一条服务相符、路径命中的具名路由；
     * 都不中为 {@code default}。
     *
     * @param service           提供方服务名
     * @param path              请求路径（不含上下文路径）
     * @param managementRequest 是否管理请求
     * @return 路由名
     */
    public String routeOf(String service, String path, boolean managementRequest) {
        if (managementRequest) {
            return HttpSecurityPolicy.MANAGEMENT_ROUTE;
        }
        for (HttpRoute route : source.current().routes()) {
            if (Objects.equals(route.service(), service) && route.matches(path)) {
                return route.name();
            }
        }
        return HttpSecurityPolicy.DEFAULT_ROUTE;
    }

    /**
     * 判定调用方：没有身份、不在本信任域、不在这条路由的白名单，各自拒绝。
     *
     * @param route 路由名（{@link #routeOf} 的结果）
     * @param peer  TLS 握手验过的对端身份
     * @return 判定
     */
    public HttpAccessDecision check(String route, Optional<SpiffeId> peer) {
        HttpSecurityPolicy policy = source.current();
        if (peer.isEmpty()) {
            return new HttpAccessDecision(route, HttpAccessReason.NO_IDENTITY, peer);
        }
        SpiffeId caller = peer.get();
        if (!caller.trustDomain().equals(policy.trustDomain())) {
            return new HttpAccessDecision(route, HttpAccessReason.FOREIGN_TRUST_DOMAIN, peer);
        }
        String callerName = serviceName(caller);
        boolean listed = callerName != null && policy.callersOf(route).contains(callerName);
        return new HttpAccessDecision(route, listed ? HttpAccessReason.ALLOWED : HttpAccessReason.CALLER_NOT_ALLOWED, peer);
    }

    /**
     * 是不是可以不出示客户端证书的探针：策略开了 {@code anonymous-probes}，方法是 GET，路径恰好是存活或就绪探针。路径按原样比对，
     * 多一段、带参数、换了编码都不算，那些请求照旧按调用方身份核对。只在请求没有对端身份时才用得上：出示了证书的照旧走 {@link #check}。
     *
     * @param method 请求方法
     * @param path   请求路径（不含上下文路径，未解码）
     * @return 是否按匿名探针放行
     */
    public boolean anonymousProbe(String method, String path) {
        return source.current().anonymousProbes() && "GET".equals(method)
                && (LIVENESS_PATH.equals(path) || READINESS_PATH.equals(path));
    }

    /**
     * 运行中生效的模式：按本 JVM 的 HTTP 启动模式锁定（没记为 off），同第一期 RPC。
     *
     * @return 生效的模式
     */
    public SecurityMode effectiveMode() {
        return SecurityMode.effective(SecurityStartupModes.of(LINK).orElse(SecurityMode.OFF), source.current().mode());
    }

    private static String serviceName(SpiffeId id) {
        try {
            return id.serviceName();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return null;
        }
    }
}
