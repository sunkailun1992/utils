package com.kellen.resilience;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.resilience.CallRejectedException.Reason;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 熔断、并发计数与指标：按设计稿的阈值（最近 10 次、最少 5 次、50%、试探 1 个）跑真实的 Resilience4j 状态机。
 *
 * <p>要看它自己恢复的用例把打开时长缩到 200 毫秒，等状态一律“条件成立为止，最多 5 秒”；要在打开状态里断言的用例用设计稿的
 * 10 秒，测试期间不会自己转成试探，结果不取决于机器快慢。</p>
 */
class FleetResilienceTest {

    /** 要看它自己恢复的用例的打开时长。 */
    private static final Duration OPEN_DURATION = Duration.ofMillis(200);

    /** 要在打开状态里断言的用例的打开时长（设计稿的值）。 */
    private static final Duration STAYS_OPEN = Duration.ofSeconds(10);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    /** 本用例建的实例：结束时都换成 off，换下来的熔断器停用，到点不再转状态，不会把日志写进后面的用例。 */
    private final List<FleetResilience> created = new ArrayList<>();

    private final FleetResilience resilience = track(new FleetResilience(enforce(OPEN_DURATION), meters));

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(FleetResilience.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
        created.forEach(instance -> instance.apply(ResilienceSettings.DISABLED));
    }

    /** 打开后第 6 次就地被拒：过熔断就抛出，不等什么，也不碰对方（设计稿“50 毫秒内失败”，不按墙钟计时）。 */
    @Test
    void fiveFailuresOpenAndTheSixthIsRejectedAtOnce() {
        FleetResilience staysOpen = track(new FleetResilience(enforce(STAYS_OPEN), meters));
        for (int i = 0; i < 5; i++) {
            staysOpen.enterAttempt("t", "stable").failed("timeout");
        }

        assertThatThrownBy(() -> staysOpen.enterAttempt("t", "stable"))
                .isInstanceOfSatisfying(CallRejectedException.class, rejected -> {
                    assertThat(rejected.reason()).isEqualTo(Reason.BREAKER);
                    assertThat(rejected.target()).isEqualTo("t");
                    assertThat(rejected.lane()).isEqualTo("stable");
                    assertThat(rejected.retryAfter()).isEqualTo(STAYS_OPEN);
                    assertThat(rejected.getStackTrace()).isEmpty();
                });
        assertThat(transitions(meters, "t", "stable", "open")).isEqualTo(1);
        assertThat(rejections(meters, "t", "stable", "breaker")).isEqualTo(1);
        assertThatCode(() -> staysOpen.enterAttempt("t", "canary-a")).doesNotThrowAnyException();
    }

    @Test
    void itProbesOnceByItselfAndRecovers() {
        open(resilience, "t");
        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(meters, "t", "stable", "half_open") == 1);

        AttemptPermit probe = resilience.enterAttempt("t", "stable");
        assertRejected(() -> resilience.enterAttempt("t", "stable"), Reason.BREAKER);
        probe.succeeded();

        resilience.enterAttempt("t", "stable").succeeded();
        assertThat(transitions(meters, "t", "stable", "closed")).isEqualTo(1);
    }

    @Test
    void cancelledProbeGivesItsPermitBack() {
        halfOpen(resilience, meters, "t");

        resilience.enterAttempt("t", "stable").ignored();

        assertThatCode(() -> resilience.enterAttempt("t", "stable")).doesNotThrowAnyException();
    }

    /**
     * 只有这一轮试探里还没登记结果的那个许可算“在试探”：调用方的重试凭它把名额留给同一调用的下一次尝试。普通许可、空许可、
     * 已登记的，以及这一轮已被别的结果结束的，都不算；这一轮结束后再还它，下一轮照样只放一个。
     */
    @Test
    void onlyTheUnsettledProbeOfTheCurrentRoundIsProbing() {
        AttemptPermit ordinary = resilience.enterAttempt("t", "stable");
        assertThat(ordinary.probing()).isFalse();
        assertThat(AttemptPermit.NONE.probing()).isFalse();
        ordinary.ignored();

        halfOpen(resilience, meters, "t");
        AttemptPermit probe = resilience.enterAttempt("t", "stable");
        assertThat(probe.probing()).isTrue();
        probe.failed("unsent");
        assertThat(probe.probing()).isFalse();

        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(meters, "t", "stable", "half_open") == 2);
        AttemptPermit overtaken = resilience.enterAttempt("t", "stable");
        resilience.recordUnsentCall("t", "stable", Duration.ofSeconds(1));
        assertThat(overtaken.probing()).as("这一轮已被别的结果结束").isFalse();
        overtaken.ignored();

        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(meters, "t", "stable", "half_open") == 3);
        assertThat(resilience.enterAttempt("t", "stable").probing()).isTrue();
        assertRejected(() -> resilience.enterAttempt("t", "stable"), Reason.BREAKER);
    }

    @Test
    void anOrdinaryCallCancelledWhileProbingDoesNotAddAProbe() {
        AttemptPermit ordinary = resilience.enterAttempt("t", "stable");
        halfOpen(resilience, meters, "t");
        AttemptPermit probe = resilience.enterAttempt("t", "stable");

        ordinary.ignored();

        assertRejected(() -> resilience.enterAttempt("t", "stable"), Reason.BREAKER);
        probe.succeeded();
    }

    /**
     * 过期的试探名额在打开状态还回来（打开沿用这一轮的统计对象），不还。若只看统计对象，判断与还名额之间恰好到点转成新一轮试探时，
     * 名额会还进新一轮，同时放进两个试探。熔断器包一层，读统计对象时就转成新一轮试探，确定地造出这个时机；不读统计对象时照常到点转。
     */
    @Test
    void aStaleProbeGivenBackAsTheNextRoundStartsLetsNoSecondProbeIn() {
        AtomicReference<CircuitBreaker> underlying = new AtomicReference<>();
        AtomicBoolean nextRoundOnMetricsRead = new AtomicBoolean();
        FleetResilience wrapped = track(new FleetResilience(enforce(STAYS_OPEN), meters, System::nanoTime, Duration.ofSeconds(150),
                breaker -> {
                    underlying.set(breaker);
                    return (CircuitBreaker) Proxy.newProxyInstance(CircuitBreaker.class.getClassLoader(),
                            new Class<?>[]{CircuitBreaker.class}, (proxy, method, args) -> {
                                Object result = delegate(method, breaker, args);
                                if (method.getName().equals("getMetrics") && nextRoundOnMetricsRead.compareAndSet(true, false)) {
                                    breaker.transitionToHalfOpenState();
                                }
                                return result;
                            });
                }));
        wrapped.enterAttempt("t", "stable").ignored();
        underlying.get().transitionToOpenState();
        underlying.get().transitionToHalfOpenState();
        AttemptPermit stale = wrapped.enterAttempt("t", "stable");
        assertThat(stale.probing()).isTrue();
        underlying.get().transitionToOpenState();

        nextRoundOnMetricsRead.set(true);
        stale.ignored();
        if (nextRoundOnMetricsRead.getAndSet(false)) {
            underlying.get().transitionToHalfOpenState();
        }

        assertThat(underlying.get().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(wrapped.enterAttempt("t", "stable").probing()).isTrue();
        assertRejected(() -> wrapped.enterAttempt("t", "stable"), Reason.BREAKER);
    }

    private static Object delegate(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    @Test
    void theThirtyThirdRequestIsRejectedAndTheSlotComesBack() {
        List<ConcurrencyPermit> held = IntStream.range(0, 32).mapToObj(i -> resilience.enterRequest()).toList();
        assertRejected(resilience::enterRequest, Reason.PROVIDER_LIMIT);
        assertThat(meters.get("fleet.resilience.requests.active").gauge().value()).isEqualTo(32);

        held.getFirst().close();
        held.getFirst().close();

        assertThatCode(resilience::enterRequest).doesNotThrowAnyException();
        assertRejected(resilience::enterRequest, Reason.PROVIDER_LIMIT);
        assertThat(rejections(meters, "provider", "all", "provider_limit")).isEqualTo(2);
    }

    @Test
    void observeCountsButNeverRejects() {
        SimpleMeterRegistry observeMeters = new SimpleMeterRegistry();
        FleetResilience observing = track(new FleetResilience(settings(ResilienceMode.OBSERVE, OPEN_DURATION), observeMeters));

        for (int i = 0; i < 10; i++) {
            observing.enterAttempt("t", "stable").failed("timeout");
        }
        for (int i = 0; i < 51; i++) {
            observing.enterCall("t", "stable");
        }
        for (int i = 0; i < 33; i++) {
            observing.enterRequest();
        }

        assertThat(transitions(observeMeters, "t", "stable", "would_open")).isEqualTo(1);
        assertThat(transitions(observeMeters, "t", "stable", "open")).isZero();
        assertThat(rejections(observeMeters, "t", "stable", "caller_limit")).isEqualTo(1);
        assertThat(rejections(observeMeters, "provider", "all", "provider_limit")).isEqualTo(1);
        assertThat(observeMeters.get("fleet.resilience.rejections").tag("reason", "caller_limit").counter().getId()
                .getTag("mode")).isEqualTo("observe");
    }

    @Test
    void twentyOrdinaryAnswersAndFourFailuresStayClosed() {
        for (int i = 0; i < 4; i++) {
            resilience.enterAttempt("a", "stable").failed("disconnected");
        }
        for (int i = 0; i < 20; i++) {
            resilience.enterAttempt("b", "stable").succeeded();
            resilience.enterAttempt("b", "stable").ignored();
        }

        assertThat(transitions(meters, "a", "stable", "open")).isZero();
        assertThat(transitions(meters, "b", "stable", "open")).isZero();
        assertThatCode(() -> resilience.enterAttempt("a", "stable")).doesNotThrowAnyException();
    }

    @Test
    void aLostProbeDoesNotBlockForEver() {
        FleetResilience shortProbe = track(new FleetResilience(enforce(OPEN_DURATION), meters, System::nanoTime, Duration.ofMillis(300)));
        halfOpen(shortProbe, meters, "t");
        shortProbe.enterAttempt("t", "stable");

        await().atMost(5, TimeUnit.SECONDS).until(() -> permitted(shortProbe, "t"));
    }

    @Test
    void theFiftyFirstCallIsRejectedAndTheSlotComesBack() {
        List<ConcurrencyPermit> held = IntStream.range(0, 50).mapToObj(i -> resilience.enterCall("t", "stable")).toList();
        assertRejected(() -> resilience.enterCall("t", "stable"), Reason.CALLER_LIMIT);

        held.getFirst().close();

        assertThatCode(() -> resilience.enterCall("t", "stable")).doesNotThrowAnyException();
        assertThatCode(() -> resilience.enterCall("other", "stable")).doesNotThrowAnyException();
        assertThatCode(() -> resilience.enterCall("t", "canary-a")).doesNotThrowAnyException();
        assertThat(rejections(meters, "t", "stable", "caller_limit")).isEqualTo(1);
    }

    @Test
    void aTargetOverrideAppliesItsOwnLimit() {
        Limits narrow = new Limits(WindowType.COUNT, 10, 5, 50f, OPEN_DURATION, 2);
        FleetResilience overridden = track(new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
                enforce(OPEN_DURATION).defaults(), 32, Map.of("narrow", narrow)), meters));

        overridden.enterCall("narrow", "stable");
        overridden.enterCall("narrow", "stable");

        assertRejected(() -> overridden.enterCall("narrow", "stable"), Reason.CALLER_LIMIT);
        assertThatCode(() -> overridden.enterCall("wide", "stable")).doesNotThrowAnyException();
    }

    @Test
    void fiveSuccessesOfSeventySecondsStayClosed() {
        AtomicLong now = new AtomicLong();
        FleetResilience slowClock = track(new FleetResilience(enforce(OPEN_DURATION), meters, now::get, Duration.ofSeconds(150)));

        for (int i = 0; i < 5; i++) {
            AttemptPermit permit = slowClock.enterAttempt("t", "stable");
            now.addAndGet(Duration.ofSeconds(70).toNanos());
            permit.succeeded();
        }

        assertThat(transitions(meters, "t", "stable", "open")).isZero();
        assertThatCode(() -> slowClock.enterAttempt("t", "stable")).doesNotThrowAnyException();
    }

    @Test
    void requireNotOpenOnlyRejectsWhileOpen() {
        FleetResilience staysOpen = track(new FleetResilience(enforce(STAYS_OPEN), new SimpleMeterRegistry()));
        open(staysOpen, "t");
        assertRejected(() -> staysOpen.requireNotOpen("t", "stable"), Reason.BREAKER);

        halfOpen(resilience, meters, "t");
        assertThatCode(() -> resilience.requireNotOpen("t", "stable")).doesNotThrowAnyException();
        assertThatCode(() -> resilience.enterAttempt("t", "stable")).doesNotThrowAnyException();
        assertThatCode(() -> resilience.requireNotOpen("never-used", "stable")).doesNotThrowAnyException();
    }

    @Test
    void fiveUnsentCallsOpen() {
        FleetResilience staysOpen = track(new FleetResilience(enforce(STAYS_OPEN), meters));
        for (int i = 0; i < 5; i++) {
            staysOpen.recordUnsentCall("t", "stable", Duration.ofSeconds(1));
        }

        assertThat(transitions(meters, "t", "stable", "open")).isEqualTo(1);
        assertRejected(() -> staysOpen.enterAttempt("t", "stable"), Reason.BREAKER);
        assertThat(warnings()).anySatisfy(line -> assertThat(line).contains("unsent"));
    }

    /** 整个调用没发出去时，记下的耗时是它实际等的时间，不是 0：看板上失败调用的平均耗时不被拉低。 */
    @Test
    void anUnsentCallRecordsTheTimeItWaited() {
        resilience.recordUnsentCall("t", "stable", Duration.ofMillis(1500));

        Timer failed = meters.get("resilience4j.circuitbreaker.calls").tags("target", "t", "lane", "stable", "kind", "failed")
                .timer();
        assertThat(failed.count()).isEqualTo(1);
        assertThat(failed.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(1500);
    }

    @Test
    void countersStartAtZero() {
        assertThat(counter(meters, "fleet.resilience.rejections", "provider", "all", "reason", "provider_limit")).isNotNull();

        resilience.enterAttempt("t", "stable").succeeded();

        assertThat(counter(meters, "fleet.resilience.transitions", "t", "stable", "state", "open").count()).isZero();
        assertThat(counter(meters, "fleet.resilience.rejections", "t", "stable", "reason", "breaker").count()).isZero();
        assertThat(counter(meters, "fleet.resilience.rejections", "t", "stable", "reason", "caller_limit").count()).isZero();
        assertThat(counter(meters, "fleet.resilience.rejections", "provider", "all", "reason", "provider_limit").count())
                .isZero();
    }

    @Test
    void offKeepsNothing() {
        SimpleMeterRegistry offMeters = new SimpleMeterRegistry();
        FleetResilience off = track(new FleetResilience(ResilienceSettings.DISABLED, offMeters));

        List<Object> held = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            off.enterAttempt("t", "stable").failed("timeout");
            off.recordUnsentCall("t", "stable", Duration.ofSeconds(1));
            held.add(off.enterCall("t", "stable"));
            held.add(off.enterRequest());
        }

        assertThatCode(() -> off.enterAttempt("t", "stable")).doesNotThrowAnyException();
        assertThatCode(() -> off.requireNotOpen("t", "stable")).doesNotThrowAnyException();
        assertThat(held).hasSize(200);
        assertThat(offMeters.getMeters()).noneMatch(meter -> meter.getId().getTag("target") != null);
        assertThat(FleetResilience.disabled().settings()).isEqualTo(ResilienceSettings.DISABLED);
    }

    @Test
    void equalSettingsChangeNothing() {
        FleetResilience staysOpen = track(new FleetResilience(enforce(STAYS_OPEN), meters));
        open(staysOpen, "t");

        staysOpen.apply(enforce(STAYS_OPEN));

        assertRejected(() -> staysOpen.enterAttempt("t", "stable"), Reason.BREAKER);
        assertThat(transitions(meters, "t", "stable", "open")).isEqualTo(1);
    }

    @Test
    void newSettingsStartFromClosed() {
        AttemptPermit late = resilience.enterAttempt("t", "stable");
        List<ConcurrencyPermit> held = IntStream.range(0, 50).mapToObj(i -> resilience.enterCall("t", "stable")).toList();
        open(resilience, "t");
        ResilienceSettings next = new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 60f, OPEN_DURATION, 50), 32, Map.of());

        resilience.apply(next);
        late.failed("timeout");

        assertThat(resilience.settings()).isEqualTo(next);
        assertThatCode(() -> resilience.enterAttempt("t", "stable").succeeded()).doesNotThrowAnyException();
        assertRejected(() -> resilience.enterCall("t", "stable"), Reason.CALLER_LIMIT);
        held.forEach(ConcurrencyPermit::close);
        assertThatCode(() -> resilience.enterCall("t", "stable")).doesNotThrowAnyException();

        // 换下来的熔断器排在同一个调度线程上、比这一个早到点：这一个转成试探时，它要转也早转过了。
        open(resilience, "witness");
        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(meters, "witness", "stable", "half_open") == 1);
        assertThat(transitions(meters, "t", "stable", "half_open")).isZero();
        assertThat(transitions(meters, "t", "stable", "open")).isEqualTo(1);
        assertThat(logs.list).filteredOn(event -> event.getFormattedMessage().contains("目标 t，"))
                .hasSize(1)
                .allSatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
    }

    @Test
    void switchingOffRemovesTheGauges() {
        resilience.enterAttempt("t", "stable").succeeded();
        assertThat(meters.find("resilience4j.circuitbreaker.state").tag("target", "t").gauges()).isNotEmpty();

        resilience.apply(ResilienceSettings.DISABLED);

        assertThat(meters.find("resilience4j.circuitbreaker.state").tag("target", "t").gauges()).isEmpty();
        assertThatCode(() -> resilience.enterAttempt("t", "stable").failed("timeout")).doesNotThrowAnyException();
    }

    @Test
    void breakerMetricsCarryTargetAndLane() {
        resilience.enterAttempt("com.kellen.user.UserRpcService", "canary-a").succeeded();

        Meter.Id calls = meters.get("resilience4j.circuitbreaker.calls").tag("kind", "successful").timer().getId();
        assertThat(calls.getTag("name")).isEqualTo("com.kellen.user.UserRpcService@canary-a");
        assertThat(calls.getTag("target")).isEqualTo("com.kellen.user.UserRpcService");
        assertThat(calls.getTag("lane")).isEqualTo("canary-a");
    }

    @Test
    void openingWarnsAndRecoveringInforms() {
        open(resilience, "t");
        assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.WARN).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString()
                .contains("t", "stable", "100%", "timeout");

        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(meters, "t", "stable", "half_open") == 1);
        resilience.enterAttempt("t", "stable").succeeded();
        assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.INFO).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString()
                .contains("t", "stable");

        FleetResilience observing = track(new FleetResilience(settings(ResilienceMode.OBSERVE, OPEN_DURATION), new SimpleMeterRegistry()));
        for (int i = 0; i < 5; i++) {
            observing.enterAttempt("o", "stable").failed("overloaded");
        }
        assertThat(warnings()).filteredOn(line -> line.contains("目标 o，")).singleElement().asString()
                .contains("stable", "100%", "overloaded");
    }

    private FleetResilience track(FleetResilience instance) {
        created.add(instance);
        return instance;
    }

    private static ResilienceSettings enforce(Duration openDuration) {
        return settings(ResilienceMode.ENFORCE, openDuration);
    }

    private static ResilienceSettings settings(ResilienceMode mode, Duration openDuration) {
        return new ResilienceSettings(mode, new Limits(WindowType.COUNT, 10, 5, 50f, openDuration, 50), 32, Map.of());
    }

    private static void open(FleetResilience resilience, String target) {
        for (int i = 0; i < 5; i++) {
            resilience.enterAttempt(target, "stable").failed("timeout");
        }
    }

    /** 打开后等它自己转成试探（打开时长 200 毫秒）。 */
    private static void halfOpen(FleetResilience resilience, MeterRegistry registry, String target) {
        double before = transitions(registry, target, "stable", "half_open");
        open(resilience, target);
        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(registry, target, "stable", "half_open") > before);
    }

    /** 拿得到名额就算放行；拿到的当作被取消，还回去。 */
    private static boolean permitted(FleetResilience resilience, String target) {
        try {
            resilience.enterAttempt(target, "stable").ignored();
            return true;
        } catch (CallRejectedException e) {
            return false;
        }
    }

    private static void assertRejected(ThrowingCallable call, Reason reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(CallRejectedException.class,
                rejected -> assertThat(rejected.reason()).isEqualTo(reason));
    }

    private static double transitions(MeterRegistry registry, String target, String lane, String state) {
        Counter counter = counter(registry, "fleet.resilience.transitions", target, lane, "state", state);
        return counter == null ? 0 : counter.count();
    }

    private static double rejections(MeterRegistry registry, String target, String lane, String reason) {
        Counter counter = counter(registry, "fleet.resilience.rejections", target, lane, "reason", reason);
        return counter == null ? 0 : counter.count();
    }

    private static Counter counter(MeterRegistry registry, String name, String target, String lane, String key, String value) {
        return registry.find(name).tags("target", target, "lane", lane, key, value).counter();
    }

    private List<String> warnings() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }
}
