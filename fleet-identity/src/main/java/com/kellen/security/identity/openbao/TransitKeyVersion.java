package com.kellen.security.identity.openbao;

import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.Objects;

/**
 * Transit 钥的一个版本：版本号、创建时间与公钥。轮换阶段按创建时间算出（计划取舍 3）。
 *
 * @param version   版本号，从 1 起
 * @param createdAt 创建时间（OpenBao 的 {@code creation_time}）
 * @param publicKey P-256 公钥
 */
public record TransitKeyVersion(int version, Instant createdAt, ECPublicKey publicKey) {

    /**
     * 校验参数。
     */
    public TransitKeyVersion {
        if (version < 1) {
            throw new IllegalArgumentException("Transit 钥的版本从 1 起：" + version);
        }
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(publicKey, "publicKey");
    }
}
