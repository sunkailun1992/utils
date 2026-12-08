package com.kellen.security.txn;

import com.kellen.security.SecurityUser;
import com.kellen.utils.json.JsonUtil;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 签名的业务上下文（计划取舍 8）：user 用签事务令牌的同一把 Transit 钥签 {@link SecurityUser}，{@code typ} 为
 * {@value TxnTokens#CONTEXT_TYPE}，下游拿到后不必再向 user 取。与事务令牌靠显式类型区分，互不接受（RFC 8725 第 3.11 节）。
 *
 * <p>载荷：{@code iss}（user）、{@code aud}（信任域）、{@code iat}、{@code exp}、{@code sub}（用户 ID）、{@code tenant_id}，
 * 以及 {@code ctx}（{@link SecurityUser} 的 JSON）。</p>
 */
public final class SignedContextCodec {

    /** {@link SecurityUser} 的 JSON 所在的声明。 */
    static final String CONTEXT_CLAIM = "ctx";

    private final JWKSource<SecurityContext> keys;

    private final String trustDomain;

    private final String issuer;

    private final Clock clock;

    /**
     * 用 user 发布的公钥集合核对业务上下文。
     *
     * @param keys        user 发布的公钥集合
     * @param trustDomain 信任域
     * @param clock       时钟
     */
    public SignedContextCodec(JWKSource<SecurityContext> keys, String trustDomain, Clock clock) {
        this.keys = Objects.requireNonNull(keys, "keys");
        this.trustDomain = Objects.requireNonNull(trustDomain, "trustDomain");
        this.issuer = TxnTokens.issuer(trustDomain);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 签一份业务上下文。
     *
     * @param user     业务上下文
     * @param issuedAt 签发时刻
     * @param lifetime 寿命
     * @param kid      签名钥的 {@code kid}（{@link TxnTokens#keyId}）
     * @param signer   签名器（user 用 Transit 签）
     * @return 紧凑序列化的 JWS
     * @throws IllegalStateException 签名失败
     */
    @SuppressWarnings("unchecked")
    public String encode(SecurityUser user, Instant issuedAt, Duration lifetime, String kid, JWSSigner signer) {
        Objects.requireNonNull(user.getUserId(), "userId");
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType(TxnTokens.CONTEXT_TYPE))
                .keyID(Objects.requireNonNull(kid, "kid")).build();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(trustDomain)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(issuedAt.plus(lifetime)))
                .subject(user.getUserId())
                .claim(TxnTokens.TENANT_ID, user.getTenantId())
                .claim(CONTEXT_CLAIM, JsonUtil.getJsonMapper().convertValue(user, Map.class))
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("签业务上下文失败", e);
        }
        return jwt.serialize();
    }

    /**
     * 核对并取出业务上下文；任何一项不对都返回空。取不到公钥集合是技术故障，不是副本不对：抛出，不返回空。
     *
     * @param jws                  紧凑序列化的 JWS
     * @param expectedUserId       期望的用户 ID
     * @param expectedTenantOrNull 期望的租户 ID；为空时不核租户
     * @return 签名、{@code typ}、{@code iss}、{@code aud}、有效期（各留 60 秒偏差）、用户（与租户）都对时为业务上下文，否则为空
     * @throws TxnTokenRejectedException 取不到公钥集合（{@code keys_unavailable}）
     */
    public Optional<SecurityUser> decode(String jws, String expectedUserId, String expectedTenantOrNull) {
        return verify(jws, expectedUserId, expectedTenantOrNull).map(Verified::user);
    }

    /**
     * 同 {@link #decode}，另给出可用到的最后一刻，供缓存判断验过的副本还能用多久。
     *
     * @param jws                  紧凑序列化的 JWS
     * @param expectedUserId       期望的用户 ID
     * @param expectedTenantOrNull 期望的租户 ID；为空时不核租户
     * @return 各项都对时为业务上下文与它可用到的最后一刻，否则为空
     * @throws TxnTokenRejectedException 取不到公钥集合（{@code keys_unavailable}）：调用方按暂不可用处理，不能当成副本不对（终审 Important 5）
     */
    public Optional<Verified> verify(String jws, String expectedUserId, String expectedTenantOrNull) {
        if (expectedUserId == null) {
            return Optional.empty();
        }
        try {
            Es256Jws parsed = Es256Jws.parse(jws);
            if (!parsed.hasType(TxnTokens.CONTEXT_TYPE)) {
                return Optional.empty();
            }
            parsed.verifySignature(keys);
            parsed.requireIssuerAndAudience(issuer, trustDomain);
            Instant usableUntil = parsed.requireTimes(clock.instant()).plus(TxnTokens.CLOCK_SKEW);
            String tenantId = Es256Jws.optionalString(parsed.claims().getClaims(), TxnTokens.TENANT_ID);
            if (!expectedUserId.equals(parsed.claims().getSubject())
                    || expectedTenantOrNull != null && !expectedTenantOrNull.equals(tenantId)) {
                return Optional.empty();
            }
            return user(parsed.requiredObject(CONTEXT_CLAIM))
                    .filter(user -> expectedUserId.equals(user.getUserId()) && Objects.equals(tenantId, user.getTenantId()))
                    .map(user -> new Verified(user, usableUntil));
        } catch (TxnTokenRejectedException e) {
            if (TxnTokenRejectedException.KEYS_UNAVAILABLE.equals(e.reason())) {
                throw e;
            }
            return Optional.empty();
        }
    }

    /**
     * 核对过的业务上下文此刻还能不能用：与核对时的有效期判断相同，到期加 60 秒偏差的那一刻仍可用。
     *
     * @param verified {@link #verify} 的结果
     * @return 此刻（按本核对器的时钟）不晚于可用的最后一刻时为 {@code true}
     */
    public boolean usable(Verified verified) {
        return !clock.instant().isAfter(verified.usableUntil());
    }

    private static Optional<SecurityUser> user(Map<String, Object> context) {
        try {
            return Optional.ofNullable(JsonUtil.getJsonMapper().convertValue(context, SecurityUser.class));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * 核对通过的业务上下文。
     *
     * @param user        业务上下文
     * @param usableUntil 可用到的最后一刻：到期时刻加 60 秒偏差（{@link TxnTokens#CLOCK_SKEW}）
     */
    public record Verified(SecurityUser user, Instant usableUntil) {
    }
}
