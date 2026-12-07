package com.kellen.security.txn;

/**
 * 事务令牌没通过验证。{@link #reason()} 是原因码，消息只带原因码，不带令牌的任何一段。
 */
public final class TxnTokenRejectedException extends RuntimeException {

    /** 不是三段式 JWS，或头部、载荷不能解析，或声明的类型不对。 */
    public static final String MALFORMED = "malformed";

    /** {@code typ} 不是事务令牌。 */
    public static final String BAD_TYPE = "bad_type";

    /** {@code alg} 不是 ES256。 */
    public static final String BAD_ALGORITHM = "bad_algorithm";

    /** 没有 {@code kid}，或重取公钥集合后仍不认识它。 */
    public static final String UNKNOWN_KEY = "unknown_key";

    /** 取公钥集合本身失败（user 不可用），是技术故障。 */
    public static final String KEYS_UNAVAILABLE = "keys_unavailable";

    /** 签名不对。 */
    public static final String BAD_SIGNATURE = "bad_signature";

    /** {@code iss} 不是 user。 */
    public static final String WRONG_ISSUER = "wrong_issuer";

    /** {@code aud} 不含本信任域。 */
    public static final String WRONG_AUDIENCE = "wrong_audience";

    /** 过了 {@code exp} 加偏差。 */
    public static final String EXPIRED = "expired";

    /** {@code iat} 晚于现在加偏差。 */
    public static final String ISSUED_IN_FUTURE = "issued_in_future";

    /** 缺必需的声明。 */
    public static final String MISSING_CLAIM = "missing_claim";

    /** 原因码。 */
    private final String reason;

    /**
     * 用原因码建异常。
     *
     * @param reason 原因码
     */
    public TxnTokenRejectedException(String reason) {
        this(reason, null);
    }

    /**
     * 用原因码与技术原因建异常。
     *
     * @param reason 原因码
     * @param cause  技术原因（不能带令牌内容）
     */
    public TxnTokenRejectedException(String reason, Throwable cause) {
        super("事务令牌没通过验证：" + reason, cause);
        this.reason = reason;
    }

    /**
     * 没通过验证的原因。
     *
     * @return 原因码
     */
    public String reason() {
        return reason;
    }
}
