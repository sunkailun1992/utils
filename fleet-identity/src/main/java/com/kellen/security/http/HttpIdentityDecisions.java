package com.kellen.security.http;

import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * HTTP 身份判定的指标与日志：计 {@code fleet.http.identity.decisions}（第二期计划取舍 10，不改第一期的
 * {@code fleet.rpc.identity.decisions}）；拒绝与“本该拒绝”各记一条 WARN，只记链路、路由、对端身份与原因，不记证书、私钥与令牌。
 */
public final class HttpIdentityDecisions {

    private static final Logger log = LoggerFactory.getLogger(HttpIdentityDecisions.class);

    private HttpIdentityDecisions() {
    }

    /**
     * 记一次判定。
     *
     * @param side     {@code server}（服务端核对调用方）或 {@code client}（调用方核对对端）
     * @param decision 判定
     * @param result   {@code allowed}、{@code rejected} 或 {@code would_reject}
     */
    public static void record(String side, HttpAccessDecision decision, String result) {
        Metrics.globalRegistry.counter("fleet.http.identity.decisions", "side", side, "route", decision.route(),
                "result", result, "reason", decision.reason().name().toLowerCase(Locale.ROOT)).increment();
        if (!"allowed".equals(result)) {
            log.warn("HTTP 服务身份{}（{}）：路由 {}，对端身份 {}，原因 {}", "rejected".equals(result) ? "拒绝" : "本该拒绝", side,
                    decision.route(), decision.peer().map(String::valueOf).orElse("无"), decision.reason());
        }
    }
}
