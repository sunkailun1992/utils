package com.kellen.security.identity;

/**
 * 向签发方取证失败。信息里不带令牌、凭据与私钥。
 */
public class CertificateAuthorityException extends RuntimeException {

    /**
     * 失败的原因。
     */
    public enum Reason {

        /**
         * 连不上签发方、超时或 TLS 握手失败，或签发方回 5xx（未解封、存储故障；OpenBao 的证书认证遇到过期等无效证书时也回 500）。
         * 签发方的原话在说明里。
         */
        UNREACHABLE,

        /** 登录被拒。 */
        LOGIN_DENIED,

        /** 签发被拒。 */
        SIGN_DENIED,

        /** 响应缺字段或证书解析失败。 */
        BAD_RESPONSE,

        /** 私有目录里没有 AppRole 凭据。 */
        NO_BOOTSTRAP_CREDENTIAL
    }

    private final Reason reason;

    /**
     * 带原因与说明。
     *
     * @param reason  原因
     * @param message 说明
     */
    public CertificateAuthorityException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    /**
     * 带原因、说明与底层异常。
     *
     * @param reason  原因
     * @param message 说明
     * @param cause   底层异常
     */
    public CertificateAuthorityException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /**
     * 失败的原因。
     *
     * @return 原因
     */
    public Reason reason() {
        return reason;
    }
}
