package com.kellen.security.txn;

import com.kellen.security.rpc.RpcCallerContext;
import io.micrometer.core.instrument.Metrics;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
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

    /** 不在 Dubbo 调用里时的接口名。 */
    private static final String NONE = "-";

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
        record(link, side, service, result, reason, null);
    }

    /**
     * 按当前线程所在的位置记一次判定：在 Dubbo 提供方调用里（{@link RpcCallerContext} 有值）记 {@code link=rpc}、
     * {@code side=provider}，{@code service} 是当前调用的接口名；否则记 {@code link=http}、{@code side=resource-server}，
     * {@code service} 是 {@code -}。
     *
     * @param result {@code rejected} 或 {@code would_reject}
     * @param reason 原因码
     * @param cause  起因，可为空；日志里只写它的类名（消息可能带地址等）
     */
    static void recordHere(String result, String reason, Throwable cause) {
        boolean rpc = RpcCallerContext.current().isPresent();
        record(rpc ? "rpc" : "http", rpc ? "provider" : "resource-server", rpc ? currentInterface() : NONE, result, reason, cause);
    }

    private static void record(String link, String side, String service, String result, String reason, Throwable cause) {
        Metrics.globalRegistry.counter(METRIC, "link", link, "side", side, "service", service, "result", result, "reason", reason)
                .increment();
        if ("allowed".equals(result)) {
            return;
        }
        String verdict = "rejected".equals(result) ? "拒绝" : "本该拒绝";
        if (cause == null) {
            log.warn("用户上下文{}（{}，{}）：接口 {}，原因 {}", verdict, link, side, service, reason);
        } else {
            log.warn("用户上下文{}（{}，{}）：接口 {}，原因 {}（{}）", verdict, link, side, service, reason, cause.getClass().getSimpleName());
        }
    }

    /**
     * 提供方的 {@code ContextFilter} 把当前调用的 URL 放进服务上下文；只在提供方同步执行期间（{@link RpcCallerContext} 有值）读，
     * 别的时候服务上下文里可能是上一次调用留下的。
     */
    private static String currentInterface() {
        URL url = RpcContext.getServiceContext().getUrl();
        String name = url == null ? null : url.getServiceInterface();
        return name == null || name.isBlank() ? NONE : name;
    }
}
