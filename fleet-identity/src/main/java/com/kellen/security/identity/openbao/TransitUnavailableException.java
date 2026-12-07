package com.kellen.security.identity.openbao;

/**
 * OpenBao Transit 暂不可用：网络错误、非 2xx 响应，或返回的签名版本、长度不对，或读钥的返回无法解析。
 * 调用方按“暂不可用”处理（令牌端点回 503），不当成拒绝。
 */
public class TransitUnavailableException extends RuntimeException {

    /**
     * 只有说明。
     *
     * @param message 说明
     */
    public TransitUnavailableException(String message) {
        super(message);
    }

    /**
     * 说明与原因。
     *
     * @param message 说明
     * @param cause   原因
     */
    public TransitUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
