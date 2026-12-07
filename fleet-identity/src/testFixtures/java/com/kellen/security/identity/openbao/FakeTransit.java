package com.kellen.security.identity.openbao;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 测试用 Transit：内存里每个版本一把 P-256 钥，创建时间取给定时钟的当前时刻。只模拟一把钥，钥名不区分。
 * 签名用 JDK 的 {@code SHA256withECDSAinP1363Format}，与 Transit 的 {@code marshaling_algorithm=jws} 一样返回 64 字节的 R‖S。
 */
public final class FakeTransit implements TransitOperations {

    private final Clock clock;

    private final SortedMap<Integer, Version> versions = new TreeMap<>();

    private final AtomicBoolean failNextSign = new AtomicBoolean();

    /**
     * 建钥，此刻有 v1。
     *
     * @param clock 时钟：版本的创建时间取它的当前时刻
     */
    public FakeTransit(Clock clock) {
        this.clock = clock;
        rotate();
    }

    /**
     * 轮换：加一个新版本，创建时间取时钟的当前时刻。
     *
     * @return 新版本号
     */
    public synchronized int rotate() {
        int next = versions.isEmpty() ? 1 : versions.lastKey() + 1;
        versions.put(next, new Version(clock.instant(), newKeyPair()));
        return next;
    }

    /**
     * 下一次签名抛 {@link TransitUnavailableException}，模拟 OpenBao 暂不可用；只影响一次。
     */
    public void failNextSign() {
        failNextSign.set(true);
    }

    @Override
    public byte[] signJws(String key, int version, byte[] signingInput) {
        if (failNextSign.getAndSet(false)) {
            throw new TransitUnavailableException("FakeTransit：按测试的要求，这一次签名失败");
        }
        Version found;
        synchronized (this) {
            found = versions.get(version);
        }
        if (found == null) {
            throw new TransitUnavailableException("FakeTransit 没有版本 " + version);
        }
        try {
            Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
            signature.initSign(found.keys().getPrivate());
            signature.update(signingInput);
            return signature.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public synchronized TransitKey readKey(String key) {
        SortedMap<Integer, TransitKeyVersion> view = new TreeMap<>();
        versions.forEach((number, version) -> view.put(number,
                new TransitKeyVersion(number, version.createdAt(), (ECPublicKey) version.keys().getPublic())));
        return new TransitKey(key, versions.lastKey(), view);
    }

    private static KeyPair newKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Version(Instant createdAt, KeyPair keys) {
    }
}
