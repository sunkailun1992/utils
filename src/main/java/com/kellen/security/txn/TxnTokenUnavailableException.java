package com.kellen.security.txn;

/**
 * 暂时拿不到事务令牌：令牌服务不可达、超时或返回 400、401 以外的错误、应答不是事务令牌，或本服务按策略表不申请。不带任何令牌原文。
 */
public class TxnTokenUnavailableException extends RuntimeException {

    /**
     * 没有底层异常的情形（例如应答不是事务令牌）。
     *
     * @param message 说明（不带令牌、来源地址）
     */
    public TxnTokenUnavailableException(String message) {
        super(message);
    }

    /**
     * 由底层异常引起的情形（例如连不上、超时）。
     *
     * @param message 说明（不带令牌、来源地址）
     * @param cause   原因
     */
    public TxnTokenUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
