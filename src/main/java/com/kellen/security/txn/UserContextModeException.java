package com.kellen.security.txn;

import com.kellen.security.identity.SecurityMode;

import java.io.Serial;
import java.util.Locale;

/**
 * 用户上下文模式不能采纳：有模式认不出，或不是 off 而 RPC、HTTP 的实际模式不都是 strict。启动时由
 * {@link UserContextModeFailureAnalyzer} 转成 Spring Boot 的启动失败说明。说明里不带认不出的原值。
 */
final class UserContextModeException extends IllegalStateException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String key;

    private final String action;

    private UserContextModeException(String key, String description, String action) {
        super(description);
        this.key = key;
        this.action = action;
    }

    /**
     * @param userContext 用户上下文模式
     * @param rpc         RPC 的实际模式
     * @param http        HTTP 的实际模式
     * @return 异常
     */
    static UserContextModeException transportNotStrict(SecurityMode userContext, SecurityMode rpc, SecurityMode http) {
        return new UserContextModeException(UserContextModes.KEY,
                "用户上下文 " + name(userContext) + "、RPC " + name(rpc) + "、HTTP " + name(http)
                        + "（RPC 与 HTTP 是实际模式：启动时是 off 就一直是 off，运行中改成 off 按 permissive 算）："
                        + "用户上下文模式不是 off 时，RPC 与 HTTP 的实际模式都必须是 strict",
                "先把 " + UserContextModes.RPC_KEY + " 与 " + UserContextModes.HTTP_KEY + " 都改成 strict（从 off 打开要重启服务），"
                        + "再打开 " + UserContextModes.KEY + "；或者把 " + UserContextModes.KEY + " 改回 \"off\"。");
    }

    /**
     * @param key 认不出的键
     * @return 异常
     */
    static UserContextModeException unreadable(String key) {
        return new UserContextModeException(key, key + " 的值认不出",
                "只许 off、permissive、strict（不分大小写）；YAML 里 off 要加引号，否则读成布尔值。");
    }

    /**
     * @return 出问题的键
     */
    String key() {
        return key;
    }

    /**
     * @return 做法
     */
    String action() {
        return action;
    }

    private static String name(SecurityMode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }
}
