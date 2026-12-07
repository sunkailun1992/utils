package com.kellen.security.txn;

import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 用户上下文判定的指标与日志：计 {@code fleet.user.context.decisions}；拒绝与“本该拒绝”各记一条 WARN，只记链路、方向、接口与原因，
 * 不记令牌与业务数据。
 */
public final class UserContextDecisions {

    /** 判定计数器。 */
    static final String METRIC = "fleet.user.context.decisions";

    private static final Logger log = LoggerFactory.getLogger(UserContextDecisions.class);

    private UserContextDecisions() {
    }

    /**
     * 记一次判定。
     *
     * @param link    {@code rpc} 或 {@code http}
     * @param side    {@code provider}、{@code consumer} 或 {@code resource-server}
     * @param service 接口全名；不在 Dubbo 调用里为 {@code -}
     * @param result  {@code allowed}、{@code rejected} 或 {@code would_reject}
     * @param reason  原因码
     */
    public static void record(String link, String side, String service, String result, String reason) {
        Metrics.globalRegistry.counter(METRIC, "link", link, "side", side, "service", service, "result", result, "reason", reason)
                .increment();
        if (!"allowed".equals(result)) {
            log.warn("用户上下文{}（{}，{}）：接口 {}，原因 {}", "rejected".equals(result) ? "拒绝" : "本该拒绝", link, side, service, reason);
        }
    }
}
