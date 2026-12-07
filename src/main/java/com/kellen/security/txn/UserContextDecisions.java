package com.kellen.security.txn;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcCallerContext;
import io.micrometer.core.instrument.Metrics;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * 用户上下文判定的指标与日志：计 {@code fleet.user.context.decisions}；拒绝与“本该拒绝”各记一条 WARN，只记链路、方向、接口与原因
 * （Dubbo 提供方另记直接调用方与 {@code txn}，资源服务器核对入站令牌另记 {@code txn}），不记令牌与业务数据。资源服务器在认证阶段
 * 拿不到事务令牌或业务上下文（strict 回 503）记一条 ERROR。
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

    /**
     * 记 Dubbo 提供方的一次判定（提供方过滤器用）：指标同 {@link #record(String, String, String, String, String)}
     * （{@code link=rpc}、{@code side=provider}）；拒绝与“本该拒绝”的 WARN 另带直接调用方身份与 {@code txn}，不带令牌。
     *
     * @param service 接口全名
     * @param result  {@code allowed}、{@code rejected} 或 {@code would_reject}
     * @param reason  原因码
     * @param caller  直接调用方（mTLS 身份），可为空
     * @param txn     验过的令牌的 {@code txn}；没带令牌或没验过时为 {@code null}
     * @param cause   起因，可为空；日志里只写它的类名
     */
    public static void recordProvider(String service, String result, String reason, Optional<SpiffeId> caller, String txn,
                                      Throwable cause) {
        count("rpc", "provider", service, result, reason);
        if ("allowed".equals(result)) {
            return;
        }
        String verdict = "rejected".equals(result) ? "拒绝" : "本该拒绝";
        String who = caller.map(String::valueOf).orElse(NONE);
        // 令牌由 user 签发，txn 仍只在是可打印 ASCII 时写进日志（防伪造日志行）
        String shown = loggedTxn(txn);
        if (cause == null) {
            log.warn("用户上下文{}（rpc，provider）：接口 {}，直接调用方 {}，txn {}，原因 {}", verdict, service, who, shown, reason);
        } else {
            log.warn("用户上下文{}（rpc，provider）：接口 {}，直接调用方 {}，txn {}，原因 {}（{}）", verdict, service, who, shown, reason,
                    cause.getClass().getSimpleName());
        }
    }

    /**
     * 记资源服务器核对入站事务令牌（{@value TxnTokens#HTTP_HEADER} 头）的一次判定：指标 {@code link=http}、
     * {@code side=resource-server}、{@code service=-}；拒绝与“本该拒绝”记一行 WARN，带原因与验过的令牌的 {@code txn}，不带令牌。
     *
     * @param result {@code allowed}、{@code rejected} 或 {@code would_reject}
     * @param reason 原因码
     * @param txn    验过的令牌的 {@code txn}；没验过时为 {@code null}
     * @param cause  起因，可为空；日志里只写它的类名
     */
    public static void recordResourceServer(String result, String reason, String txn, Throwable cause) {
        count("http", "resource-server", NONE, result, reason);
        if ("allowed".equals(result)) {
            return;
        }
        String verdict = "rejected".equals(result) ? "拒绝" : "本该拒绝";
        if (cause == null) {
            log.warn("用户上下文{}（http，resource-server）：txn {}，原因 {}", verdict, loggedTxn(txn), reason);
        } else {
            log.warn("用户上下文{}（http，resource-server）：txn {}，原因 {}（{}）", verdict, loggedTxn(txn), reason,
                    cause.getClass().getSimpleName());
        }
    }

    /**
     * 记资源服务器在认证阶段拿不到事务令牌或业务上下文（strict，回 503）：计 {@code rejected}，记一行 ERROR（设计：这说明配置不一致），
     * 只写原因、{@code txn} 与起因的类名，不写令牌与业务数据。
     *
     * @param reason 原因码
     * @param txn    本请求事务令牌的 {@code txn}；还没有令牌时为 {@code null}
     * @param cause  起因，可为空
     */
    public static void recordUnavailable(String reason, String txn, Throwable cause) {
        count("http", "resource-server", NONE, "rejected", reason);
        log.error("用户上下文拒绝（http，resource-server）：业务上下文暂不可用，txn {}，原因 {}（{}）", loggedTxn(txn), reason,
                cause == null ? NONE : cause.getClass().getSimpleName());
    }

    /**
     * {@code txn} 只在是可打印 ASCII 时写进日志（防伪造日志行），否则写 {@code -}。
     */
    private static String loggedTxn(String txn) {
        return txn == null || !TxnTokenSession.printable(txn) ? NONE : txn;
    }

    private static void count(String link, String side, String service, String result, String reason) {
        Metrics.globalRegistry.counter(METRIC, "link", link, "side", side, "service", service, "result", result, "reason", reason)
                .increment();
    }

    private static void record(String link, String side, String service, String result, String reason, Throwable cause) {
        count(link, side, service, result, reason);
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
