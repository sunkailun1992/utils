package com.kellen.security.identity;

import java.time.Duration;
import java.time.Instant;
import java.util.Random;
import java.util.random.RandomGenerator;

/**
 * 续期时机，照 step CLI 的做法：寿命过 2/3 时续期，再提前寿命 1/20 以内的随机抖动，避免一批服务同时续期。
 */
public final class RenewalSchedule {

    /**
     * 续期失败后的重试间隔。
     */
    public static final Duration RETRY_INTERVAL = Duration.ofMinutes(1);

    private RenewalSchedule() {
    }

    /**
     * 续期抖动用的随机源。用 {@code java.base} 里的 {@link Random}：{@code RandomGenerator.getDefault()} 的算法在
     * {@code jdk.random} 模块里，Temurin 21 的 JRE 镜像不带这个模块，取它会让服务一启动就失败。
     *
     * @return 线程安全的随机源
     */
    static RandomGenerator jitterSource() {
        return new Random();
    }

    /**
     * 算下一次续期的时刻。
     *
     * @param notBefore 证书生效时间
     * @param notAfter  证书到期时间
     * @param random    随机源，抖动在 {@code [0, 寿命/20]} 均匀取
     * @return {@code notBefore + 寿命×2/3 − 抖动}
     */
    public static Instant nextRenewal(Instant notBefore, Instant notAfter, RandomGenerator random) {
        Duration lifetime = Duration.between(notBefore, notAfter);
        long jitterNanos = (long) (random.nextDouble() * (lifetime.toNanos() / 20));
        return notBefore.plus(lifetime.multipliedBy(2).dividedBy(3)).minusNanos(jitterNanos);
    }
}
