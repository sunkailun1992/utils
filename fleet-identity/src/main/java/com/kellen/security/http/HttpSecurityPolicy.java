package com.kellen.security.http;

import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SpiffeId;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 策略表的 HTTP 部分（设计第二期；键名与粒度由第二期计划定），放在 Nacos 的 {@code FLEET_SECURITY/fleet-security-policy.yaml}：
 *
 * <pre>
 * fleet.security.trust-domain: github-dev
 * fleet.security.http:
 *   mode: "off"
 *   management-callers: [prometheus, dev-tools]   # Actuator 端点（含独立管理端口上的全部请求）
 *   default-callers: [gateway, dev-tools]          # 其余业务接口
 *   routes:                                         # 具名路由：某服务上命中路径的请求，按顺序取第一条
 *     ai-agent-api: {service: ai-agent, paths: ["/api/agents/**"], callers: [gateway, ai, dev-tools]}
 * </pre>
 *
 * <p>另有一项 {@code anonymous-probes}（缺省 false）：为 true 时，没有客户端证书的 GET 存活与就绪探针放行，其余照旧。
 * 只给 Kubernetes 用——kubelet 的探针不带客户端证书。</p>
 *
 * @param mode              当前配置里的模式（生效模式另按启动模式算）
 * @param trustDomain       信任域（共用的 {@code fleet.security.trust-domain}）
 * @param managementCallers 管理路由允许的调用方
 * @param defaultCallers    默认路由允许的调用方
 * @param routes            具名路由，按配置顺序
 * @param anonymousProbes   没有客户端证书的存活与就绪探针是否放行
 */
public record HttpSecurityPolicy(SecurityMode mode, String trustDomain, Set<String> managementCallers,
                                 Set<String> defaultCallers, List<HttpRoute> routes, boolean anonymousProbes) {

    /** 配置前缀。 */
    public static final String PREFIX = "fleet.security.http";

    /** 管理路由名（Actuator 端点与独立管理端口上的请求）。 */
    public static final String MANAGEMENT_ROUTE = "management";

    /** 默认路由名。 */
    public static final String DEFAULT_ROUTE = "default";

    /**
     * 复制集合，缺省为空。
     */
    public HttpSecurityPolicy {
        managementCallers = copy(managementCallers);
        defaultCallers = copy(defaultCallers);
        routes = routes == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(routes));
    }

    /**
     * 不放行匿名探针的策略。
     *
     * @param mode              当前配置里的模式
     * @param trustDomain       信任域
     * @param managementCallers 管理路由允许的调用方
     * @param defaultCallers    默认路由允许的调用方
     * @param routes            具名路由，按配置顺序
     */
    public HttpSecurityPolicy(SecurityMode mode, String trustDomain, Set<String> managementCallers,
                              Set<String> defaultCallers, List<HttpRoute> routes) {
        this(mode, trustDomain, managementCallers, defaultCallers, routes, false);
    }

    /**
     * @return 没有配置时的策略（off，空名单）
     */
    public static HttpSecurityPolicy off() {
        return new HttpSecurityPolicy(SecurityMode.OFF, null, Set.of(), Set.of(), List.of());
    }

    /**
     * 从环境现绑一份策略（不校验，校验见 {@link #validate()}）。
     *
     * @param environment 环境
     * @return 策略
     * @throws IllegalArgumentException 模式不是 off、permissive、strict 之一
     */
    public static HttpSecurityPolicy bind(Environment environment) {
        Binder binder = Binder.get(environment);
        SecurityMode mode = binder.bind(PREFIX + ".mode", String.class).map(SecurityMode::parse).orElse(SecurityMode.OFF);
        String trustDomain = binder.bind(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN, String.class).orElse(null);
        Set<String> management = new LinkedHashSet<>(binder.bind(PREFIX + ".management-callers", Bindable.listOf(String.class))
                .orElse(List.of()));
        Set<String> defaults = new LinkedHashSet<>(binder.bind(PREFIX + ".default-callers", Bindable.listOf(String.class))
                .orElse(List.of()));
        Map<String, RouteProperties> configured = binder.bind(PREFIX + ".routes",
                Bindable.mapOf(String.class, RouteProperties.class)).orElse(Map.of());
        List<HttpRoute> routes = new ArrayList<>();
        configured.forEach((name, route) -> routes.add(new HttpRoute(name, route.service(), route.paths(),
                route.callers() == null ? null : new LinkedHashSet<>(route.callers()))));
        // 不是布尔值（例如写成一段文字）时绑定抛异常：启动时按策略不合法处理，运行中的推送按无效处理、继续用上一份
        boolean anonymousProbes = binder.bind(PREFIX + ".anonymous-probes", Boolean.class).orElse(false);
        return new HttpSecurityPolicy(mode, trustDomain, management, defaults, routes, anonymousProbes);
    }

    /**
     * 按判定时的口径校验：信任域、每个调用方与提供方都实际构造一次 SPIFFE ID（服务名恰好一段）；路由名不为空、不重名、不占用
     * {@code management} 与 {@code default}；路径模式能被 Spring 的 {@code PathPatternParser} 解析。
     *
     * @throws IllegalArgumentException 不合法，消息写明哪个键
     */
    public void validate() {
        if (mode == null) {
            throw new IllegalArgumentException(PREFIX + ".mode 未配置");
        }
        if (trustDomain == null || trustDomain.isBlank()) {
            throw new IllegalArgumentException(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN + " 未配置");
        }
        managementCallers.forEach(caller -> requireServiceIdentity(caller, PREFIX + ".management-callers"));
        defaultCallers.forEach(caller -> requireServiceIdentity(caller, PREFIX + ".default-callers"));
        Set<String> names = new HashSet<>();
        for (HttpRoute route : routes) {
            String where = PREFIX + ".routes." + route.name();
            if (route.name() == null || route.name().isBlank()) {
                throw new IllegalArgumentException(PREFIX + ".routes 里有空的路由名");
            }
            if (MANAGEMENT_ROUTE.equals(route.name()) || DEFAULT_ROUTE.equals(route.name())) {
                throw new IllegalArgumentException(where + "：路由名 " + route.name() + " 是保留名");
            }
            if (!names.add(route.name())) {
                throw new IllegalArgumentException(where + "：路由名重复");
            }
            requireServiceIdentity(route.service(), where + ".service");
            if (route.paths().isEmpty()) {
                throw new IllegalArgumentException(where + ".paths 不能为空");
            }
            for (String path : route.paths()) {
                try {
                    // PatternParseException 是 IllegalArgumentException 的子类；空值是 NullPointerException
                    HttpRoute.pattern(path);
                } catch (IllegalArgumentException | NullPointerException e) {
                    throw new IllegalArgumentException(where + ".paths 的写法不合法（" + path + "）：" + e.getMessage(), e);
                }
            }
            route.callers().forEach(caller -> requireServiceIdentity(caller, where + ".callers"));
        }
    }

    /**
     * @param route 路由名
     * @return 这条路由允许的调用方；没有这条具名路由（例如推送后删掉了）按默认路由
     */
    public Set<String> callersOf(String route) {
        if (MANAGEMENT_ROUTE.equals(route)) {
            return managementCallers;
        }
        return routes.stream().filter(candidate -> candidate.name().equals(route)).findFirst()
                .map(HttpRoute::callers).orElse(defaultCallers);
    }

    private void requireServiceIdentity(String serviceName, String where) {
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalArgumentException(where + " 里有空值");
        }
        try {
            SpiffeId.forService(trustDomain, serviceName).serviceName();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new IllegalArgumentException(where + " 不是合法的服务身份（" + serviceName + "）：" + e.getMessage(), e);
        }
    }

    private static Set<String> copy(Set<String> values) {
        return values == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(values));
    }

    /**
     * 绑定用：一条具名路由的配置。
     *
     * @param service 提供方服务名
     * @param paths   路径模式
     * @param callers 允许的调用方
     */
    record RouteProperties(String service, List<String> paths, List<String> callers) {
    }
}
