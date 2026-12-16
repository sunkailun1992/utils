package com.kellen.http.sse;

import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Objects;

/**
 * 给 SSE 流加心跳（服务间熔断设计稿“流式对话”）：一订阅就发第一行，之后每 15 秒一行，是只有注释的事件（{@code :keep-alive}，没有
 * {@code data}）。WHATWG 的 SSE 标准建议约每 15 秒发一行注释，免得代理把连接当成空闲断开；客户端按标准忽略注释，ai 的解析也会跳过没有
 * 数据的事件。接收方靠它分清“模型在想”和“服务卡死”。
 *
 * <ul>
 *   <li>先订阅原来的流：它在订阅线程上同步做的准备（校验附件、取知识库等）做完以后，才发第一行心跳；准备出错就只有错误，没有心跳。
 *   准备要花时间、又想先发心跳的，原来的流自己换线程（{@code subscribeOn}）。</li>
 *   <li>原来的流结束、报错或被取消时心跳一起停。下游取消（写不出去，说明对方已断开）会传到原来的流，上游的调用随之取消。</li>
 *   <li>两路各只预取 1 个：读得慢时多出来的心跳直接丢掉，排着的最多一行；文字按原来的流的背压等着，不丢、不乱序。</li>
 * </ul>
 */
public final class SseHeartbeat {

    /** 心跳间隔。 */
    private static final Duration INTERVAL = Duration.ofSeconds(15);

    /** 心跳的注释内容。 */
    private static final String COMMENT = "keep-alive";

    private SseHeartbeat() {
    }

    /**
     * 给 SSE 流加心跳：一订阅就发第一行，之后每 15 秒一行，在 {@link Schedulers#parallel()} 上计时。
     *
     * @param source 原来的流
     * @param <T>    事件数据的类型
     * @return 带心跳的流
     */
    public static <T> Flux<ServerSentEvent<T>> keepAlive(Flux<ServerSentEvent<T>> source) {
        return keepAlive(source, INTERVAL, Schedulers.parallel());
    }

    /**
     * 同 {@link #keepAlive(Flux)}，间隔与计时用的调度器由调用方给（测试用虚拟时间）。
     *
     * @param source    原来的流
     * @param interval  心跳间隔
     * @param scheduler 计时用的调度器
     * @param <T>       事件数据的类型
     * @return 带心跳的流
     */
    static <T> Flux<ServerSentEvent<T>> keepAlive(Flux<ServerSentEvent<T>> source, Duration interval, Scheduler scheduler) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(interval, "interval");
        Objects.requireNonNull(scheduler, "scheduler");
        return Flux.defer(() -> {
            Sinks.Empty<Void> done = Sinks.empty();
            Flux<ServerSentEvent<T>> beats = Flux.interval(Duration.ZERO, interval, scheduler)
                    .onBackpressureDrop()
                    .map(tick -> ServerSentEvent.<T>builder().comment(COMMENT).build())
                    .takeUntilOther(done.asMono());
            // 先订阅 source：它在订阅线程上同步做完准备，第一行心跳才发。每路只预取 1 个，读得慢也不会积压。
            return Flux.merge(1, source.doFinally(signal -> done.tryEmitEmpty()), beats);
        });
    }
}
