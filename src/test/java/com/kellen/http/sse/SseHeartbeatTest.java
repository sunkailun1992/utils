package com.kellen.http.sse;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Signal;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSE 心跳（服务间熔断设计稿“流式对话”）：一订阅就发第一行，之后每 15 秒一行只有注释的事件；先订阅原来的流，它在订阅线程上做完准备后
 * 才发第一行；原来的流结束、报错或被取消时心跳一起停；读得慢时心跳丢掉，文字不丢、不乱序。全部用虚拟时间。
 */
class SseHeartbeatTest {

    private static final Duration EVERY = Duration.ofSeconds(15);

    /** 脚本对不上时最多等多久（真实时间），失败而不是一直等。 */
    private static final Duration VERIFY_WITHIN = Duration.ofSeconds(10);

    @Test
    void beatsAtOnceAndThenEveryFifteenSeconds() {
        StepVerifier.withVirtualTime(() -> SseHeartbeat.keepAlive(Flux.<ServerSentEvent<String>>never()).take(3))
                .expectNextMatches(SseHeartbeatTest::isBeat)
                .expectNoEvent(EVERY).expectNextMatches(SseHeartbeatTest::isBeat)
                .expectNoEvent(EVERY).expectNextMatches(SseHeartbeatTest::isBeat)
                .expectComplete()
                .verify(VERIFY_WITHIN);
    }

    /**
     * Review Focus 3：浏览器 10 分钟不读，期间模型每分钟出一段。文字一段不少、次序不变，心跳最多积 2 行，不会在内存里越积越多。
     */
    @Test
    void aSlowReaderLosesBeatsButNoText() {
        VirtualTimeScheduler clock = VirtualTimeScheduler.create();
        Flux<ServerSentEvent<String>> model = Flux.interval(Duration.ofMinutes(1), clock).take(3).onBackpressureBuffer()
                .map(i -> text(String.valueOf((char) ('a' + i))));
        SlowReader reader = new SlowReader();
        SseHeartbeat.keepAlive(model, EVERY, clock).subscribe(reader);
        clock.advanceTimeBy(Duration.ofMinutes(10));
        assertThat(reader.received).isEmpty();

        reader.request(Long.MAX_VALUE);
        assertThat(reader.received.stream().filter(event -> !isBeat(event)).map(ServerSentEvent::data))
                .containsExactly("a", "b", "c");
        assertThat(reader.received.stream().filter(SseHeartbeatTest::isBeat)).hasSizeLessThanOrEqualTo(2);
        assertThat(reader.completed).isTrue();
    }

    @Test
    void textsPassThroughUnchanged() {
        ServerSentEvent<String> answer = ServerSentEvent.builder("答复").id("7").event("delta").build();
        StepVerifier.withVirtualTime(() -> SseHeartbeat.keepAlive(Flux.just(answer).concatWith(Flux.never())))
                .expectNext(answer)
                .expectNextMatches(SseHeartbeatTest::isBeat)
                .thenCancel()
                .verify(VERIFY_WITHIN);
    }

    @Test
    void beatsStartAfterTheSourcePreparedItself() {
        AtomicBoolean prepared = new AtomicBoolean();
        Flux<ServerSentEvent<String>> source = Flux.defer(() -> {
            prepared.set(true);
            return Flux.never();
        });
        StepVerifier.withVirtualTime(() -> SseHeartbeat.keepAlive(source))
                .expectNextMatches(event -> isBeat(event) && prepared.get())
                .thenCancel()
                .verify(VERIFY_WITHIN);
    }

    @Test
    void aFailedPreparationSendsNoBeat() {
        Flux<ServerSentEvent<String>> source = Flux.defer(() -> {
            throw new IllegalStateException("附件校验失败");
        });
        StepVerifier.withVirtualTime(() -> SseHeartbeat.keepAlive(source))
                .expectErrorMessage("附件校验失败")
                .verifyThenAssertThat(VERIFY_WITHIN)
                .hasNotDroppedElements();
    }

    @Test
    void beatsStopWithTheSource() {
        assertBeatsStopWhen(source -> source.tryEmitComplete(), Signal::isOnComplete);
        assertBeatsStopWhen(source -> source.tryEmitError(new IllegalStateException("模型出错")),
                signal -> signal.isOnError() && "模型出错".equals(signal.getThrowable().getMessage()));
    }

    @Test
    void cancellingReachesTheSource() {
        AtomicBoolean cancelled = new AtomicBoolean();
        StepVerifier.withVirtualTime(() -> SseHeartbeat.keepAlive(
                        Flux.<ServerSentEvent<String>>never().doOnCancel(() -> cancelled.set(true))))
                .expectNextMatches(SseHeartbeatTest::isBeat)
                .thenCancel()
                .verify(VERIFY_WITHIN);
        assertThat(cancelled).isTrue();
    }

    /**
     * 心跳跑了 15 秒（两行）、来过一段文字以后让原来的流结束：结束马上传到下游；之后 60 秒没有任何事件，计时器上也不再排心跳。
     */
    private static void assertBeatsStopWhen(Consumer<Sinks.Many<ServerSentEvent<String>>> end,
                                            Predicate<Signal<ServerSentEvent<String>>> terminal) {
        VirtualTimeScheduler clock = VirtualTimeScheduler.create();
        Sinks.Many<ServerSentEvent<String>> source = Sinks.many().unicast().onBackpressureBuffer();
        List<Signal<ServerSentEvent<String>>> signals = new ArrayList<>();
        SseHeartbeat.keepAlive(source.asFlux(), EVERY, clock).materialize().subscribe(signals::add);
        clock.advanceTimeBy(EVERY);
        source.tryEmitNext(text("a"));
        end.accept(source);

        assertThat(signals).hasSize(4);
        assertThat(signals.subList(0, 2)).allMatch(signal -> signal.isOnNext() && isBeat(signal.get()));
        assertThat(signals.get(2).get()).isEqualTo(text("a"));
        assertThat(signals.get(3)).matches(terminal);
        long scheduled = clock.getScheduledTaskCount();
        clock.advanceTimeBy(Duration.ofSeconds(60));
        assertThat(signals).hasSize(4);
        assertThat(clock.getScheduledTaskCount()).isEqualTo(scheduled);
    }

    /**
     * 订阅后先不要数据，测试里再一次要完。
     */
    private static final class SlowReader extends BaseSubscriber<ServerSentEvent<String>> {

        private final List<ServerSentEvent<String>> received = new ArrayList<>();

        private boolean completed;

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
        }

        @Override
        protected void hookOnNext(ServerSentEvent<String> event) {
            received.add(event);
        }

        @Override
        protected void hookOnComplete() {
            completed = true;
        }
    }

    private static ServerSentEvent<String> text(String data) {
        return ServerSentEvent.builder(data).build();
    }

    private static boolean isBeat(ServerSentEvent<String> event) {
        return "keep-alive".equals(event.comment()) && event.data() == null && event.event() == null && event.id() == null;
    }
}
