package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcAccessReason;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Optional;

/**
 * 身份判定的指标与日志：计 {@code fleet.rpc.identity.decisions}；拒绝与“本该拒绝”各记一条 WARN，只记方向、接口、
 * 对端身份与原因，不记证书与私钥。
 */
public final class RpcIdentityDecisions {

    private static final Logger log = LoggerFactory.getLogger(RpcIdentityDecisions.class);

    private RpcIdentityDecisions() {
    }

    /**
     * 记一次判定。
     *
     * @param side    {@code provider} 或 {@code consumer}
     * @param service 接口全名
     * @param result  {@code allowed}、{@code rejected} 或 {@code would_reject}
     * @param reason  原因
     * @param peer    对端身份
     */
    public static void record(String side, String service, String result, RpcAccessReason reason, Optional<SpiffeId> peer) {
        Metrics.globalRegistry.counter("fleet.rpc.identity.decisions", "side", side, "service", service, "result", result,
                "reason", reason.name().toLowerCase(Locale.ROOT)).increment();
        if (!"allowed".equals(result)) {
            log.warn("服务身份{}（{}）：接口 {}，对端身份 {}，原因 {}", "rejected".equals(result) ? "拒绝" : "本该拒绝", side, service,
                    peer.map(String::valueOf).orElse("无"), reason);
        }
    }

    /**
     * 记一次判定（没有对端身份）。
     *
     * @param side    {@code provider} 或 {@code consumer}
     * @param service 接口全名
     * @param result  {@code allowed}、{@code rejected} 或 {@code would_reject}
     * @param reason  原因
     */
    public static void record(String side, String service, String result, RpcAccessReason reason) {
        record(side, service, result, reason, Optional.empty());
    }
}
