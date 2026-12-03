package com.kellen.security.rpc;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 服务间 Dubbo 调用的安全策略（设计第一期第 3 节），放在 Nacos 的 {@code FLEET_SECURITY} 分组，改了不用重启。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "fleet.security.rpc")
public class RpcSecurityProperties {

    /**
     * 模式：off、permissive、strict。off 与非 off 之间切换要重启；permissive 与 strict 之间对新连接生效。
     */
    private RpcSecurityMode mode = RpcSecurityMode.OFF;

    /**
     * 信任域，dev 为 {@code github-dev}，与 Nacos 命名空间同名。由策略绑定从共用的 {@code fleet.security.trust-domain} 填入
     * （RPC 与 HTTP 共用；第一期的 {@code fleet.security.rpc.trust-domain} 不再读）。
     */
    private String trustDomain;

    /**
     * 键是接口全名（配置里写成 {@code [接口全名]}），值是期望的提供方与允许的调用方。表里没有的接口两个方向都拒绝。
     */
    @Setter(AccessLevel.NONE)
    private Map<String, ServiceRule> services = new LinkedHashMap<>();

    /**
     * 每次复制成新的 Map，调用方拿到的旧引用不会被改。
     *
     * @param services 接口到规则的映射
     */
    public void setServices(Map<String, ServiceRule> services) {
        this.services = services == null ? new LinkedHashMap<>() : new LinkedHashMap<>(services);
    }

    /**
     * 一个接口的规则。
     */
    @Getter
    @Setter
    public static class ServiceRule {

        /**
         * 期望的提供方服务名（{@code spring.application.name}）。
         */
        private String provider;

        /**
         * 允许调用的服务名。
         */
        private List<String> callers = List.of();
    }
}
