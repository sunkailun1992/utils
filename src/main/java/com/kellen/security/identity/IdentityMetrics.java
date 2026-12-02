package com.kellen.security.identity;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 服务身份的指标：证书剩余寿命（秒，抓取时按时钟现算）与续期次数（按方式与结果）。
 */
public class IdentityMetrics {

    private final MeterRegistry registry;

    private final Clock clock;

    private final AtomicReference<Instant> notAfter = new AtomicReference<>();

    /**
     * 注册剩余寿命仪表。
     *
     * @param registry 指标注册表，生产用 {@code Metrics.globalRegistry}
     * @param clock    时钟
     */
    public IdentityMetrics(MeterRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
        Gauge.builder("fleet.identity.certificate.remaining", this, IdentityMetrics::remainingSeconds)
                .description("服务身份证书的剩余寿命")
                .baseUnit("seconds")
                .register(registry);
    }

    /**
     * 记下当前证书的到期时间。
     *
     * @param certificateNotAfter 到期时间
     */
    public void certificate(Instant certificateNotAfter) {
        notAfter.set(certificateNotAfter);
    }

    /**
     * 记一次续期。
     *
     * @param method  {@code cert}（证书认证续期）或 {@code approle}（首次登记或过期后取证）
     * @param success 是否成功
     */
    public void renewal(String method, boolean success) {
        registry.counter("fleet.identity.renewals", "method", method, "result", success ? "success" : "failure")
                .increment();
    }

    private double remainingSeconds() {
        Instant current = notAfter.get();
        if (current == null) {
            return 0;
        }
        return Math.max(0, Duration.between(clock.instant(), current).toSeconds());
    }
}
