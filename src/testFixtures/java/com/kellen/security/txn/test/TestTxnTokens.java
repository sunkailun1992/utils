package com.kellen.security.txn.test;

import com.kellen.security.txn.TxnTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 测试用的事务令牌签发方：P-256 钥在测试运行时生成（不提交私钥），{@code kid} 为 {@code fleet-txn-token.v<N>}，与 user 发布的
 * 公钥集合同一写法；{@link #rotate()} 加一个新版本，之后签名都用最新的版本。
 *
 * <p>缺省声明照设计第三期第 2 节：{@code iss} 为 {@code spiffe://github-dev/user}，{@code aud} 为 {@code github-dev}，
 * {@code exp} 为签发后 300 秒，{@code txn} 随机，{@code sub} 为 {@code u1}，{@code scope} 为 {@code fleet.rpc}，
 * {@code req_wl} 为 {@code spiffe://github-dev/ai}，{@code tctx} 为 {@code {tenant_id: t1, idp_sub: kc-1}}。
 * {@link #mint} 的回调可以改任何一项，设为 {@code null} 就去掉。</p>
 */
public final class TestTxnTokens {

    /** 测试用的信任域。 */
    public static final String TRUST_DOMAIN = "github-dev";

    private final Clock clock;

    private final List<ECKey> keys = new CopyOnWriteArrayList<>();

    /** 用系统时钟。 */
    public TestTxnTokens() {
        this(Clock.systemUTC());
    }

    /**
     * @param clock 签发时间取它的当前时刻
     */
    public TestTxnTokens(Clock clock) {
        this.clock = clock;
        rotate();
    }

    /** 加一个新版本（v1 之后是 v2……），之后签名都用它。 */
    public synchronized void rotate() {
        try {
            keys.add(new ECKeyGenerator(Curve.P_256).keyID(TxnTokens.keyId("fleet-txn-token", keys.size() + 1))
                    .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate());
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @return 各版本的公钥（每次取都是当前的版本，{@link #rotate()} 之后立即包含新版本）
     */
    public JWKSource<SecurityContext> jwkSource() {
        return (selector, context) -> selector.select(new JWKSet(keys.stream().map(key -> (JWK) key.toPublicJWK()).toList()));
    }

    /**
     * @return 用最新版本签名的签名器
     */
    public JWSSigner signer() {
        try {
            return new ECDSASigner(latest());
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param claims 改缺省声明
     * @return 用最新版本签名的事务令牌
     */
    public String mint(Consumer<JWTClaimsSet.Builder> claims) {
        return mint(header -> {
        }, claims);
    }

    /**
     * @param header 改缺省头部（{@code typ}、{@code kid}；算法固定 ES256，换算法请另外拼）
     * @param claims 改缺省声明
     * @return 用最新版本签名的事务令牌（不论头部里的 {@code kid} 写的是什么）
     */
    public String mint(Consumer<JWSHeader.Builder> header, Consumer<JWTClaimsSet.Builder> claims) {
        ECKey key = latest();
        JWSHeader.Builder headerBuilder = new JWSHeader.Builder(JWSAlgorithm.ES256)
                .type(new JOSEObjectType(TxnTokens.TYPE)).keyID(key.getKeyID());
        header.accept(headerBuilder);
        Instant now = clock.instant();
        JWTClaimsSet.Builder claimsBuilder = new JWTClaimsSet.Builder()
                .issuer(TxnTokens.issuer(TRUST_DOMAIN))
                .audience(TRUST_DOMAIN)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim(TxnTokens.TXN, UUID.randomUUID().toString())
                .subject("u1")
                .claim(TxnTokens.SCOPE, TxnTokens.SCOPE_RPC)
                .claim(TxnTokens.REQUESTING_WORKLOAD, "spiffe://" + TRUST_DOMAIN + "/ai")
                .claim(TxnTokens.TRANSACTION_CONTEXT, Map.of(TxnTokens.TENANT_ID, "t1", TxnTokens.IDP_SUBJECT, "kc-1"));
        claims.accept(claimsBuilder);
        SignedJWT jwt = new SignedJWT(headerBuilder.build(), claimsBuilder.build());
        try {
            jwt.sign(new ECDSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }

    private ECKey latest() {
        return keys.getLast();
    }
}
