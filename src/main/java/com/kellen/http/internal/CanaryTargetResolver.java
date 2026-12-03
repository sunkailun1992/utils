package com.kellen.http.internal;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 内部 HTTP 调用的灰度目标（照网关的做法，第二期计划取舍 6）：调用带有效灰度授权（标签 T、到期 E）时，目标改成
 * {@code <服务>-canary-<T>}，并给目标服务重签授权（服务名换成目标、标签与到期不变）；没有授权时是稳定服务名。授权无效或过期就失败，
 * 不回落稳定实例（从来不查稳定服务名）。
 */
public class CanaryTargetResolver {

    private final Supplier<String> signingKey;

    private final Clock clock;

    /**
     * @param signingKey 灰度授权的签名钥（{@code traffic.governance.canary.signing-key}，每次取当前值，Nacos 轮换后即生效）
     * @param clock      时钟
     */
    public CanaryTargetResolver(Supplier<String> signingKey, Clock clock) {
        this.signingKey = Objects.requireNonNull(signingKey, "signingKey");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 按当前线程上的灰度授权定目标。
     *
     * @param service 目标服务名
     * @return 目标
     */
    public CanaryTarget resolve(String service) {
        return resolve(service, CanaryContext.get());
    }

    /**
     * 按给定的灰度授权定目标（响应式调用在订阅时可能已换线程，调用方在建请求时取下快照传进来）。
     *
     * @param service 目标服务名
     * @param canary  灰度授权，没有为 {@code null}
     * @return 目标
     * @throws CanaryRoutingException 授权无效或已过期
     */
    public CanaryTarget resolve(String service, CanaryContext.Snapshot canary) {
        if (canary == null) {
            return new CanaryTarget(service, Optional.empty());
        }
        String key = signingKey.get();
        Instant now = clock.instant();
        CanaryGrant verified = CanaryGrant.validKey(key) ? CanaryGrant.verify(canary.token(), key, now) : null;
        if (verified == null || !verified.equals(canary.grant())) {
            throw new CanaryRoutingException("灰度授权无效或已过期，调用 " + service + " 不回落稳定实例");
        }
        return new CanaryTarget(service + "-canary-" + verified.tag(),
                Optional.of(CanaryGrant.issue(service, verified.tag(), verified.expiresAt(), key)));
    }

    /**
     * 灰度授权无效，调用不发出。
     */
    public static class CanaryRoutingException extends IllegalStateException {

        /**
         * @param message 原因
         */
        public CanaryRoutingException(String message) {
            super(message);
        }
    }
}
