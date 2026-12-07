package com.kellen.security.txn;

import com.kellen.security.identity.SpiffeId;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.kellen.security.txn.TxnTokenRejectedException.BAD_TYPE;
import static com.kellen.security.txn.TxnTokenRejectedException.MALFORMED;
import static com.kellen.security.txn.TxnTokenRejectedException.MISSING_CLAIM;

/**
 * 验证事务令牌（设计第三期第 4 节）。按下面的顺序逐项核对，不交给框架的缺省流程，每种不通过给出自己的原因码：
 * <ol>
 *     <li>能解析：三段式 JWS，头部与载荷是 JSON（{@code malformed}）；</li>
 *     <li>{@code typ} 是 {@value TxnTokens#TYPE} 或 {@value TxnTokens#MEDIA_TYPE}（{@code bad_type}）；</li>
 *     <li>{@code alg} 只许 ES256（{@code bad_algorithm}）；</li>
 *     <li>按 {@code kid} 选钥，不认识时公钥来源重取一次、重取有频率上限（{@code unknown_key}、{@code keys_unavailable}），
 *     用 {@code ECDSAVerifier} 验签（{@code bad_signature}）；</li>
 *     <li>{@code iss} 是 user，{@code aud} 含本信任域（{@code wrong_issuer}、{@code wrong_audience}）；</li>
 *     <li>{@code exp}、{@code iat} 各留 60 秒偏差（{@code expired}、{@code issued_in_future}）；</li>
 *     <li>{@code txn}、{@code sub}、{@code scope}、{@code req_wl}、{@code tctx.tenant_id} 都有（{@code missing_claim}），
 *     {@code req_wl} 是 SPIFFE ID（{@code malformed}）。</li>
 * </ol>
 */
public final class TxnTokenVerifier {

    private final JWKSource<SecurityContext> keys;

    private final String trustDomain;

    private final String issuer;

    private final Clock clock;

    /**
     * 用 user 发布的公钥集合验证本信任域的事务令牌。
     *
     * @param keys        user 发布的公钥集合
     * @param trustDomain 信任域（令牌的受众；签发方是这个信任域里的 user）
     * @param clock       时钟
     */
    public TxnTokenVerifier(JWKSource<SecurityContext> keys, String trustDomain, Clock clock) {
        this.keys = Objects.requireNonNull(keys, "keys");
        this.trustDomain = Objects.requireNonNull(trustDomain, "trustDomain");
        this.issuer = TxnTokens.issuer(trustDomain);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 按类说明的顺序验证一张令牌。
     *
     * @param compact 令牌原文
     * @return 验证通过的令牌
     * @throws TxnTokenRejectedException 没通过，原因码见类说明
     */
    public VerifiedTxnToken verify(String compact) {
        Es256Jws jws = Es256Jws.parse(compact);
        if (!jws.hasType(TxnTokens.TYPE)) {
            throw new TxnTokenRejectedException(BAD_TYPE);
        }
        jws.requireEs256();
        jws.verifySignature(keys);
        jws.requireIssuerAndAudience(issuer, trustDomain);
        Instant expiresAt = jws.requireTimes(clock.instant());

        String txn = jws.requiredString(TxnTokens.TXN);
        String userId = jws.requiredString("sub");
        String scope = jws.requiredString(TxnTokens.SCOPE);
        String requestingWorkload = jws.requiredString(TxnTokens.REQUESTING_WORKLOAD);
        Map<String, Object> transactionContext = jws.requiredObject(TxnTokens.TRANSACTION_CONTEXT);
        String tenantId = Es256Jws.requiredString(transactionContext, TxnTokens.TENANT_ID);
        String idpSubject = Es256Jws.optionalString(transactionContext, TxnTokens.IDP_SUBJECT);
        return new VerifiedTxnToken(txn, userId, tenantId, idpSubject, scopes(scope), workload(requestingWorkload), expiresAt,
                compact);
    }

    /** 空格分隔（RFC 6749 第 3.3 节、RFC 8693 第 4.2 节），多个空格当一个。 */
    private static Set<String> scopes(String scope) {
        Set<String> scopes = new LinkedHashSet<>();
        Arrays.stream(scope.split(" ")).filter(value -> !value.isEmpty()).forEach(scopes::add);
        if (scopes.isEmpty()) {
            throw new TxnTokenRejectedException(MISSING_CLAIM);
        }
        return scopes;
    }

    private static SpiffeId workload(String value) {
        try {
            return SpiffeId.parse(value);
        } catch (IllegalArgumentException e) {
            throw new TxnTokenRejectedException(MALFORMED);
        }
    }
}
