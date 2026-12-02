package com.kellen.security.identity;

/**
 * 服务身份文件不可用。启动时抛出即启动失败，原因交给 FailureAnalyzer 翻成“原因与做法”。
 */
public class InvalidWorkloadIdentityException extends RuntimeException {

    /**
     * 不可用的原因。
     */
    public enum Reason {

        /** 证书、私钥或信任包文件缺失。 */
        MISSING,

        /** 私钥与证书不是一对。 */
        KEY_MISMATCH,

        /** 证书链不到信任包里的根。 */
        UNTRUSTED_CHAIN,

        /** 证书已过期。 */
        EXPIRED,

        /** 证书还没生效。 */
        NOT_YET_VALID,

        /** 证书不是恰好一个合法的 SPIFFE URI SAN。 */
        URI_SAN_COUNT,

        /** 证书里的身份不是本服务的身份。 */
        IDENTITY_MISMATCH,

        /** 信任包与配置的指纹不符（信任包文件可能被换掉）。 */
        BUNDLE_FINGERPRINT_MISMATCH,

        /** 目录不是 0700，或证书、私钥、AppRole 凭据不是 0600。 */
        INSECURE_PERMISSIONS
    }

    private final Reason reason;

    /**
     * 带原因与说明。
     *
     * @param reason  原因
     * @param message 说明，不含私钥与凭据
     */
    public InvalidWorkloadIdentityException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    /**
     * 带原因、说明与底层异常。
     *
     * @param reason  原因
     * @param message 说明，不含私钥与凭据
     * @param cause   底层异常
     */
    public InvalidWorkloadIdentityException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /**
     * 不可用的原因。
     *
     * @return 原因
     */
    public Reason reason() {
        return reason;
    }
}
