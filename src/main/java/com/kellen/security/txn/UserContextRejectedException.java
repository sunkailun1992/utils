package com.kellen.security.txn;

/**
 * 用户上下文模式为 strict 时，业务核对没通过（{@link UserContextGuard#check}）。消息只含原因码。
 */
public final class UserContextRejectedException extends RuntimeException {

    /** 原因码。 */
    private final String reason;

    /**
     * 用原因码建异常，消息就是原因码。
     *
     * @param reason 原因码
     */
    public UserContextRejectedException(String reason) {
        super(reason);
        this.reason = reason;
    }

    /**
     * 没通过的原因。
     *
     * @return 原因码
     */
    public String reason() {
        return reason;
    }
}
