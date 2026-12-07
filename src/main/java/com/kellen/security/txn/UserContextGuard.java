package com.kellen.security.txn;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.rpc.RpcCallerContext;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;

import java.util.Objects;

/**
 * 给业务代码做核对用（例如 user 的 {@code getUserById} 核对参数租户与令牌租户），按用户上下文模式处置不通过：
 * <ul>
 *     <li>off：什么也不做；</li>
 *     <li>permissive：记 {@code would_reject}，照常往下走；</li>
 *     <li>strict：记 {@code rejected}，抛 {@link UserContextRejectedException}（消息只含原因码）。</li>
 * </ul>
 * 在 Dubbo 提供方调用里（{@link RpcCallerContext} 有值）记 {@code link=rpc}、{@code side=provider}，{@code service} 是当前调用的接口名；
 * 否则记 {@code link=http}、{@code side=resource-server}，{@code service} 是 {@code -}。
 */
public final class UserContextGuard {

    private static final String NONE = "-";

    private final UserContextModes modes;

    /**
     * 按用户上下文模式处置核对结果。
     *
     * @param modes 用户上下文模式
     */
    public UserContextGuard(UserContextModes modes) {
        this.modes = Objects.requireNonNull(modes, "modes");
    }

    /**
     * 处置一次业务核对的结果。
     *
     * @param reason 原因码（不通过时记进指标、放进异常消息）
     * @param ok     核对是否通过
     * @throws UserContextRejectedException strict 且没通过
     */
    public void check(String reason, boolean ok) {
        if (ok) {
            return;
        }
        SecurityMode mode = modes.current();
        if (mode == SecurityMode.OFF) {
            return;
        }
        boolean rpc = RpcCallerContext.current().isPresent();
        String link = rpc ? "rpc" : "http";
        String side = rpc ? "provider" : "resource-server";
        String service = rpc ? currentInterface() : NONE;
        if (mode == SecurityMode.PERMISSIVE) {
            UserContextDecisions.record(link, side, service, "would_reject", reason);
            return;
        }
        UserContextDecisions.record(link, side, service, "rejected", reason);
        throw new UserContextRejectedException(reason);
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
