package com.kellen.resilience;

import java.time.Duration;
import java.util.Objects;

/**
 * 自己这边拒绝了一次调用：熔断打开，或者并发已满。请求没有发出去，不计入熔断，调用方也不该重试。
 *
 * <p>不带堆栈：熔断打开时每个请求都会走到这里，拒绝要便宜。消息只有原因、目标和泳道，不含请求内容。</p>
 */
public final class CallRejectedException extends RuntimeException {

    /**
     * 拒绝的原因。
     */
    public enum Reason {

        /** 熔断打开（或试探名额已被占用）。 */
        BREAKER,

        /** 调用方对这个目标的并发已满。 */
        CALLER_LIMIT,

        /** 提供方这个进程正在处理的请求已满。 */
        PROVIDER_LIMIT
    }

    /** 拒绝的原因。 */
    private final Reason reason;

    /** 目标名；提供方并发已满时是 {@code provider}。 */
    private final String target;

    /** 泳道；提供方并发已满时是 {@code all}。 */
    private final String lane;

    /** 建议多久以后再试。 */
    private final Duration retryAfter;

    /**
     * 记下这次拒绝。
     *
     * @param reason     原因
     * @param target     目标名
     * @param lane       泳道
     * @param retryAfter 建议多久以后再试：熔断打开时是打开时长，其余是 {@link Duration#ZERO}
     */
    public CallRejectedException(Reason reason, String target, String lane, Duration retryAfter) {
        super(message(reason, target, lane), null, false, false);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.target = Objects.requireNonNull(target, "target");
        this.lane = Objects.requireNonNull(lane, "lane");
        this.retryAfter = Objects.requireNonNull(retryAfter, "retryAfter");
    }

    /**
     * 拒绝的原因。
     *
     * @return 原因
     */
    public Reason reason() {
        return reason;
    }

    /**
     * 目标名。
     *
     * @return Dubbo 接口全名或 HTTP 服务名；提供方并发已满时是 {@code provider}
     */
    public String target() {
        return target;
    }

    /**
     * 泳道。
     *
     * @return {@code stable} 或灰度标签；提供方并发已满时是 {@code all}
     */
    public String lane() {
        return lane;
    }

    /**
     * 建议多久以后再试。
     *
     * @return 熔断打开时是打开时长，其余是 {@link Duration#ZERO}
     */
    public Duration retryAfter() {
        return retryAfter;
    }

    private static String message(Reason reason, String target, String lane) {
        return switch (reason) {
            case BREAKER -> "熔断已打开，没有发出调用：目标 " + target + "，泳道 " + lane;
            case CALLER_LIMIT -> "对这个目标的并发调用已满，没有发出调用：目标 " + target + "，泳道 " + lane;
            case PROVIDER_LIMIT -> "本进程正在处理的请求已满，拒绝了这个请求";
        };
    }
}
