package com.kellen.security.identity;

/**
 * 向签发方取证失败。信息里不带令牌、凭据与私钥。
 */
public class CertificateAuthorityException extends RuntimeException {

    /**
     * 失败的原因。
     */
    public enum Reason {

        /** 连不上签发方或超时。 */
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
