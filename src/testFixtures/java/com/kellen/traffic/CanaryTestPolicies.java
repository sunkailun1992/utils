package com.kellen.traffic;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 测试用的灰度规则：标签固定 {@value #TAG}，密钥是 32 个零字节，各服务的测试用它造正常实例和灰度实例。
 */
public final class CanaryTestPolicies {

    /** 灰度标签。 */
    public static final String TAG = "gray";

    /** 签名密钥：32 个零字节的 base64url，只在测试里用；写成字面量，注解里也能引用。 */
    public static final String KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    /** 灰度请求的上下文。 */
    public static final CanaryContext.Snapshot MARKED = new CanaryContext.Snapshot(TAG);

    private CanaryTestPolicies() {
    }

    /**
     * 正常实例的规则。
     *
     * @param service        本服务名
     * @param canaryServices 有灰度实例的服务
     * @return 灰度规则
     */
    public static CanaryPolicy stable(String service, String... canaryServices) {
        return new CanaryPolicy(rules(service, false, Set.of(canaryServices)));
    }

    /**
     * 灰度实例的规则，本服务自动算在有灰度实例的服务里。
     *
     * @param service       本服务名
     * @param otherServices 另外有灰度实例的服务
     * @return 灰度规则
     */
    public static CanaryPolicy canary(String service, String... otherServices) {
        Set<String> services = new LinkedHashSet<>(List.of(otherServices));
        services.add(service);
        return new CanaryPolicy(rules(service, true, services));
    }

    /**
     * 一组开着的规则，没有名单，比例为 0。
     *
     * @param service        本服务名
     * @param instance       本实例是不是灰度实例
     * @param canaryServices 有灰度实例的服务
     * @return 规则
     */
    public static CanaryRules rules(String service, boolean instance, Set<String> canaryServices) {
        return new CanaryRules(true, instance, service, TAG, KEY, canaryServices, Set.of(), 0);
    }

    /**
     * 一张签给目标服务、30 秒后到期的凭据。
     *
     * @param service 目标服务
     * @return 凭据
     */
    public static String grantFor(String service) {
        return CanaryGrant.issue(service, TAG, Instant.now().plus(Duration.ofSeconds(30)), KEY);
    }
}
