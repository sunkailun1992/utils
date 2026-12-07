package com.kellen.security.txn;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.rpc.RpcCallerContext;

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
        if (mode == SecurityMode.PERMISSIVE) {
            UserContextDecisions.recordHere("would_reject", reason, null);
            return;
        }
        UserContextDecisions.recordHere("rejected", reason, null);
        throw new UserContextRejectedException(reason);
    }
}
