package com.kellen.http.internal;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import org.springframework.core.env.Environment;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * 本实例所在的灰度泳道（第三期任务 18 的取舍）：没有外部请求可跟的内部调用（取事务令牌的公钥集合）按本实例自身的泳道选目标，
 * 同 Istio VirtualService 的 {@code sourceLabels}（按调用方实例的标签选路由）。
 *
 * <p>灰度开启（{@code traffic.governance.canary.enabled}）且配了 HTTP 标签（{@code traffic.governance.canary.http-tag}，本机 dev 的
 * 灰度实例由 {@code local-canary.yaml} 设为 {@code kellen-local}）时，本实例在这条泳道里，否则是稳定实例。{@link #snapshot()} 给泳道实例
 * 签一张发给自己、标签为本泳道、{@value #LIFETIME_SECONDS} 秒到期的授权；绑在 {@link CanaryContext} 上发出调用，
 * {@link CanaryTargetResolver} 就改投 {@code <服务>-canary-<标签>} 并给目标重签，选不到不回落。稳定实例得到 {@code null}，
 * 照旧是稳定服务名。每次都读当前配置（Nacos 换签名钥后即生效）。</p>
 */
public final class InstanceCanaryLane {

    /** 授权寿命（秒）：只供一次内部调用，在授权上限 60 秒以内。 */
    static final long LIFETIME_SECONDS = 30;

    private final Environment environment;

    private final Clock clock;

    /**
     * @param environment 环境（每次读当前的灰度配置与签名钥）
     * @param clock       时钟
     */
    public InstanceCanaryLane(Environment environment, Clock clock) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 本实例泳道的灰度授权快照。
     *
     * @return 发给本服务、标签为本泳道的授权快照；稳定实例为 {@code null}
     * @throws IllegalStateException 本实例在泳道里，却签不出授权（签名钥无效，或服务名、标签不合格）；调用不回落稳定实例
     */
    public CanaryContext.Snapshot snapshot() {
        String tag = environment.getProperty("traffic.governance.canary.http-tag");
        if (!environment.getProperty("traffic.governance.canary.enabled", Boolean.class, false) || tag == null || tag.isBlank()) {
            return null;
        }
        String key = environment.getProperty("traffic.governance.canary.signing-key");
        Instant now = clock.instant();
        try {
            String token = CanaryGrant.issue(environment.getProperty("spring.application.name"), tag,
                    now.plusSeconds(LIFETIME_SECONDS), key);
            return new CanaryContext.Snapshot(CanaryGrant.verify(token, key, now), token);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("本实例在灰度泳道 " + tag + "，却签不出本泳道的授权（签名钥无效，或服务名、标签不合格），"
                    + "调用不回落稳定实例", e);
        }
    }
}
