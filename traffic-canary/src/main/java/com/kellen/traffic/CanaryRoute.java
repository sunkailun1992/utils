package com.kellen.traffic;

/**
 * 一次调用的去向：去目标服务的灰度实例还是正常实例，以及要不要带路由凭据。
 *
 * <p>灰度请求去没有灰度实例的服务时，走正常实例但照样带凭据，再往下一跳还能回到灰度。</p>
 *
 * @param service 目标服务名
 * @param tag     去灰度实例时的标签；去正常实例时为 null
 * @param token   签给目标服务的凭据；普通请求为 null
 */
public record CanaryRoute(String service, String tag, String token) {

    static CanaryRoute normal(String service) {
        return new CanaryRoute(service, null, null);
    }

    /**
     * 是否去灰度实例。
     *
     * @return 去灰度实例为 true
     */
    public boolean canary() {
        return tag != null;
    }

    /**
     * 目标实例在注册中心的服务名。
     *
     * @return 灰度实例是 {@code <服务>-canary-<标签>}，正常实例是服务名本身
     */
    public String discoveryName() {
        return tag == null ? service : CanaryRules.discoveryName(service, tag);
    }

    /**
     * 熔断与指标用的泳道：灰度实例与正常实例分开算。
     *
     * @return 灰度标签或 {@link CanaryRules#STABLE_LANE}
     */
    public String lane() {
        return tag == null ? CanaryRules.STABLE_LANE : tag;
    }

    /** 不带凭据，可以直接写日志。 */
    @Override
    public String toString() {
        return discoveryName() + (token == null ? "" : "（带灰度凭据）");
    }
}
