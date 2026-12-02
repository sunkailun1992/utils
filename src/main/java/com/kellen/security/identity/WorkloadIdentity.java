package com.kellen.security.identity;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 一份服务身份：证书链（叶子在前）、私钥与信任包。{@link #toString()} 不输出私钥。
 *
 * @param id          身份
 * @param chain       证书链，叶子在前、中间 CA 在后
 * @param privateKey  叶子的私钥
 * @param trustBundle 信任包（根证书）
 */
public record WorkloadIdentity(SpiffeId id, List<X509Certificate> chain, PrivateKey privateKey,
                               List<X509Certificate> trustBundle) {

    /**
     * 复制两个列表，叶子必须存在。
     */
    public WorkloadIdentity {
        chain = List.copyOf(chain);
        trustBundle = List.copyOf(trustBundle);
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("证书链不能为空");
        }
    }

    /**
     * @return 叶子证书
     */
    public X509Certificate leaf() {
        return chain.get(0);
    }

    /**
     * @return 叶子生效时间
     */
    public Instant notBefore() {
        return leaf().getNotBefore().toInstant();
    }

    /**
     * @return 叶子到期时间
     */
    public Instant notAfter() {
        return leaf().getNotAfter().toInstant();
    }

    /**
     * @return 叶子寿命
     */
    public Duration lifetime() {
        return Duration.between(notBefore(), notAfter());
    }

    /**
     * @return 证书链 PEM
     */
    public byte[] chainPem() {
        return Pem.encodeCertificates(chain);
    }

    /**
     * @return 私钥 PEM（PKCS#8）
     */
    public byte[] privateKeyPem() {
        return Pem.encodePrivateKey(privateKey);
    }

    /**
     * @return 信任包 PEM
     */
    public byte[] trustBundlePem() {
        return Pem.encodeCertificates(trustBundle);
    }

    @Override
    public String toString() {
        return "WorkloadIdentity[id=" + id + ", serial=" + leaf().getSerialNumber().toString(16)
                + ", notAfter=" + notAfter() + "]";
    }
}
