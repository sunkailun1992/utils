package com.kellen.security.txn;

import com.nimbusds.jose.Header;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.kellen.security.txn.TxnTokenRejectedException.BAD_ALGORITHM;
import static com.kellen.security.txn.TxnTokenRejectedException.BAD_SIGNATURE;
import static com.kellen.security.txn.TxnTokenRejectedException.EXPIRED;
import static com.kellen.security.txn.TxnTokenRejectedException.ISSUED_IN_FUTURE;
import static com.kellen.security.txn.TxnTokenRejectedException.KEYS_UNAVAILABLE;
import static com.kellen.security.txn.TxnTokenRejectedException.MALFORMED;
import static com.kellen.security.txn.TxnTokenRejectedException.MISSING_CLAIM;
import static com.kellen.security.txn.TxnTokenRejectedException.UNKNOWN_KEY;
import static com.kellen.security.txn.TxnTokenRejectedException.WRONG_AUDIENCE;
import static com.kellen.security.txn.TxnTokenRejectedException.WRONG_ISSUER;

/**
 * 事务令牌与签名业务上下文共用的 JWS 检查：严格解析紧凑序列化、核对 {@code typ}、只许 ES256、按 {@code kid} 选钥验签、核对签发方、受众与有效期。
 * 每项不通过抛 {@link TxnTokenRejectedException}；调用方按自己的顺序调用（事务令牌照设计第三期第 4 节的顺序）。
 */
final class Es256Jws {

    /**
     * 紧凑序列化：三段 base64url（不带填充、空白和其他字符，RFC 7515 第 5.2 节第 2 步）；签名段可为空，留给算法检查按 {@code alg=none} 拒绝。
     */
    private static final Pattern COMPACT = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*");

    private static final String MEDIA_TYPE_PREFIX = "application/";

    private final String signingInput;

    private final Header header;

    private final JWTClaimsSet claims;

    private final Base64URL signature;

    private Es256Jws(String signingInput, Header header, JWTClaimsSet claims, Base64URL signature) {
        this.signingInput = signingInput;
        this.header = header;
        this.claims = claims;
        this.signature = signature;
    }

    /**
     * @param compact 紧凑序列化的 JWS
     * @return 解析结果（还没验签）
     * @throws TxnTokenRejectedException {@code malformed}：不是三段式，或头部、载荷不能解析
     */
    static Es256Jws parse(String compact) {
        if (compact == null || !COMPACT.matcher(compact).matches()) {
            throw new TxnTokenRejectedException(MALFORMED);
        }
        int firstDot = compact.indexOf('.');
        int secondDot = compact.indexOf('.', firstDot + 1);
        try {
            Header header = Header.parse(new Base64URL(compact.substring(0, firstDot)));
            JWTClaimsSet claims = JWTClaimsSet.parse(new Base64URL(compact.substring(firstDot + 1, secondDot)).decodeToString());
            return new Es256Jws(compact.substring(0, secondDot), header, claims, new Base64URL(compact.substring(secondDot + 1)));
        } catch (ParseException | RuntimeException e) {
            // 不带原因：解析器的消息可能带上令牌内容的片段
            throw new TxnTokenRejectedException(MALFORMED);
        }
    }

    /**
     * @param type 期望的 {@code typ}（不带 {@code application/} 前缀）
     * @return {@code typ} 是它，或是它带 {@code application/} 前缀的媒体类型写法；不区分大小写（RFC 7515 第 4.1.9 节）
     */
    boolean hasType(String type) {
        JOSEObjectType actual = header.getType();
        if (actual == null) {
            return false;
        }
        String value = actual.getType().toLowerCase(Locale.ROOT);
        return (value.indexOf('/') < 0 ? MEDIA_TYPE_PREFIX + value : value).equals(MEDIA_TYPE_PREFIX + type);
    }

    /**
     * @return 头部
     * @throws TxnTokenRejectedException {@code bad_algorithm}：不是 JWS，或 {@code alg} 不是 ES256
     */
    JWSHeader requireEs256() {
        if (header instanceof JWSHeader jwsHeader && JWSAlgorithm.ES256.equals(jwsHeader.getAlgorithm())) {
            return jwsHeader;
        }
        throw new TxnTokenRejectedException(BAD_ALGORITHM);
    }

    /**
     * 按 {@code kid} 选钥（不认识时由公钥来源重取一次），用 {@link ECDSAVerifier} 验签。
     *
     * @param keys 公钥来源
     * @throws TxnTokenRejectedException {@code bad_algorithm}、{@code unknown_key}（没有 {@code kid}、重取后仍不认识、重取受频率限制）、
     *                                   {@code keys_unavailable}（取公钥集合失败）、{@code bad_signature}
     */
    void verifySignature(JWKSource<SecurityContext> keys) {
        JWSHeader jwsHeader = requireEs256();
        if (jwsHeader.getKeyID() == null) {
            throw new TxnTokenRejectedException(UNKNOWN_KEY);
        }
        List<JWK> candidates;
        try {
            candidates = keys.get(new JWKSelector(JWKMatcher.forJWSHeader(jwsHeader)), null);
        } catch (RateLimitReachedException e) {
            // 30 秒内已经重取过（OIDC Core 第 10.1.1 节的重取频率限制）且那次取到了：这个 kid 就是不认识
            // （那次没取到时 TxnJwkSources 改抛 JWKSetUnavailableException，走下面的 keys_unavailable）
            throw new TxnTokenRejectedException(UNKNOWN_KEY);
        } catch (KeySourceException e) {
            throw new TxnTokenRejectedException(KEYS_UNAVAILABLE, e);
        }
        boolean known = false;
        for (JWK candidate : candidates == null ? List.<JWK>of() : candidates) {
            if (candidate instanceof ECKey key) {
                known = true;
                if (verifies(key, jwsHeader)) {
                    return;
                }
            }
        }
        throw new TxnTokenRejectedException(known ? BAD_SIGNATURE : UNKNOWN_KEY);
    }

    /**
     * @param issuer   期望的签发方
     * @param audience 期望的受众（{@code aud} 是数组时含它即可，RFC 7519 第 4.1.3 节）
     * @throws TxnTokenRejectedException {@code wrong_issuer}、{@code wrong_audience}
     */
    void requireIssuerAndAudience(String issuer, String audience) {
        if (!issuer.equals(claims.getIssuer())) {
            throw new TxnTokenRejectedException(WRONG_ISSUER);
        }
        List<String> audiences = claims.getAudience();
        if (audiences == null || !audiences.contains(audience)) {
            throw new TxnTokenRejectedException(WRONG_AUDIENCE);
        }
    }

    /**
     * {@code exp}、{@code iat} 必须都有，各留 {@link TxnTokens#CLOCK_SKEW} 偏差：到期加偏差的那一刻仍有效。
     *
     * @param now 现在
     * @return 到期时刻
     * @throws TxnTokenRejectedException {@code missing_claim}、{@code expired}、{@code issued_in_future}
     */
    Instant requireTimes(Instant now) {
        Date expiration = claims.getExpirationTime();
        Date issuedAt = claims.getIssueTime();
        if (expiration == null || issuedAt == null) {
            throw new TxnTokenRejectedException(MISSING_CLAIM);
        }
        if (now.isAfter(expiration.toInstant().plus(TxnTokens.CLOCK_SKEW))) {
            throw new TxnTokenRejectedException(EXPIRED);
        }
        if (issuedAt.toInstant().isAfter(now.plus(TxnTokens.CLOCK_SKEW))) {
            throw new TxnTokenRejectedException(ISSUED_IN_FUTURE);
        }
        return expiration.toInstant();
    }

    /**
     * @return 载荷（{@link #verifySignature} 通过之后才可信）
     */
    JWTClaimsSet claims() {
        return claims;
    }

    /**
     * @param name 声明名
     * @return 不空的字符串
     * @throws TxnTokenRejectedException {@code missing_claim}：没有或为空；{@code malformed}：不是字符串
     */
    String requiredString(String name) {
        return requiredString(claims.getClaims(), name);
    }

    /**
     * @param name 声明名
     * @return 对象声明
     * @throws TxnTokenRejectedException {@code missing_claim}：没有；{@code malformed}：不是对象
     */
    Map<String, Object> requiredObject(String name) {
        Object value = claims.getClaim(name);
        if (value == null) {
            throw new TxnTokenRejectedException(MISSING_CLAIM);
        }
        try {
            return claims.getJSONObjectClaim(name);
        } catch (ParseException e) {
            throw new TxnTokenRejectedException(MALFORMED);
        }
    }

    /**
     * @param values 对象
     * @param name   成员名
     * @return 不空的字符串
     * @throws TxnTokenRejectedException {@code missing_claim}：没有或为空；{@code malformed}：不是字符串
     */
    static String requiredString(Map<String, Object> values, String name) {
        String value = optionalString(values, name);
        if (value == null || value.isBlank()) {
            throw new TxnTokenRejectedException(MISSING_CLAIM);
        }
        return value;
    }

    /**
     * @param values 对象
     * @param name   成员名
     * @return 字符串；没有时为 {@code null}
     * @throws TxnTokenRejectedException {@code malformed}：不是字符串
     */
    static String optionalString(Map<String, Object> values, String name) {
        Object value = values.get(name);
        if (value == null || value instanceof String) {
            return (String) value;
        }
        throw new TxnTokenRejectedException(MALFORMED);
    }

    private boolean verifies(ECKey key, JWSHeader jwsHeader) {
        try {
            return new ECDSAVerifier(key).verify(jwsHeader, signingInput.getBytes(StandardCharsets.US_ASCII), signature);
        } catch (JOSEException e) {
            // 钥的曲线与 ES256 不符等：这把钥验不了它
            return false;
        }
    }
}
