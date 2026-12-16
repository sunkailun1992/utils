package com.kellen.resilience;

import com.kellen.resilience.CallRejectedException.Reason;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.StateTransition;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

import static com.kellen.resilience.ResilienceText.duration;
import static com.kellen.resilience.ResilienceText.percent;

/**
 * 服务间熔断与并发上限：调用方按“目标 + 泳道”各一个熔断器、各一份并发计数，提供方每个进程一份并发计数。Bean 名
 * {@code fleetResilience}，由 {@link FleetResilienceAutoConfiguration} 注册。
 *
 * <p>三档开关见 {@link ResilienceMode}：{@code off} 什么也不记、不拒绝；{@code observe} 熔断只统计，达到阈值记一次 WARN 和
 * {@code would_open}，并发超出只记不拒；{@code enforce} 全部生效。{@link #apply} 整组换上新配置：熔断器从关闭重新统计，
 * 已占的并发名额照旧。</p>
 *
 * <p>熔断用 Resilience4j 的状态机：打开满设定时长自己转成试探，只放一个试探请求；试探最长 150 秒，到点没有结果就重新打开，
 * 防止名额意外丢失后一直拒绝。“慢调用”判定关掉：有的调用本来就要好几分钟，成功再慢也不算失败。</p>
 *
 * <p>指标：{@code fleet.resilience.transitions}（熔断状态变化，含 {@code observe} 档的 {@code would_open}）、
 * {@code fleet.resilience.rejections}（按原因分的拒绝次数）、{@code fleet.resilience.requests.active}（提供方正在处理的请求数），
 * 加上 Resilience4j 自带的一套，熔断名是 {@code <目标>@<泳道>}，另带 {@code target}、{@code lane} 标签。计数器在目标第一次用到时、
 * 每次换配置后都先以 0 登记，告警才算得出第一次的增量。标签只有目标、泳道、档位、原因和状态，不带用户、地址或请求内容。</p>
 */
public final class FleetResilience {

    private static final Logger log = LoggerFactory.getLogger(FleetResilience.class);

    /** 试探状态最长多久：比最长的计数调用（120 秒）长；到点还没有结果就重新打开。 */
    static final Duration HALF_OPEN_LIMIT = Duration.ofSeconds(150);

    /** 关掉“慢调用”判定：成功的调用再慢也不算失败。 */
    private static final Duration SLOW_CALLS_NEVER = Duration.ofDays(1);

    private static final String TRANSITIONS = "fleet.resilience.transitions";

    private static final String REJECTIONS = "fleet.resilience.rejections";

    private static final String ACTIVE_REQUESTS = "fleet.resilience.requests.active";

    /** 提供方并发那一条拒绝计数的目标与泳道。 */
    private static final Key PROVIDER = new Key("provider", "all");

    /** 整个调用等满了仍没发出去。 */
    private static final String UNSENT = "unsent";

    /** 登记失败时交给 Resilience4j 的异常：它的接口要一个异常；失败类别另记。 */
    private static final RuntimeException FAILURE = new AttemptFailed();

    private final MeterRegistry meters;

    private final LongSupplier nanoTime;

    private final Duration halfOpenLimit;

    /** 测试用：给每个新建的熔断器包一层；平常原样返回。 */
    private final UnaryOperator<CircuitBreaker> wrap;

    private final CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();

    private final ConcurrentMap<Key, Breaker> breakers = new ConcurrentHashMap<>();

    /** 调用方并发计数，也记着用到过哪些目标：换配置不清零，换上新配置时给每个目标重新登记计数器。 */
    private final ConcurrentMap<Key, AtomicInteger> callers = new ConcurrentHashMap<>();

    private final AtomicInteger requests = new AtomicInteger();

    /** 建熔断器、换配置都在这把锁里做；调用的常规路径不拿锁。 */
    private final Object lock = new Object();

    private volatile ResilienceSettings settings;

    /**
     * 按初始配置建好，指标登记到给定的注册表。
     *
     * @param settings 初始配置
     * @param meters   指标注册表
     */
    public FleetResilience(ResilienceSettings settings, MeterRegistry meters) {
        this(settings, meters, System::nanoTime, HALF_OPEN_LIMIT);
    }

    /**
     * 测试用：可以换计时和试探的最长时间。
     *
     * @param settings      初始配置
     * @param meters        指标注册表
     * @param nanoTime      计一次调用耗时用的时钟
     * @param halfOpenLimit 试探状态最长多久
     */
    FleetResilience(ResilienceSettings settings, MeterRegistry meters, LongSupplier nanoTime, Duration halfOpenLimit) {
        this(settings, meters, nanoTime, halfOpenLimit, UnaryOperator.identity());
    }

    /**
     * 测试用：另可给每个新建的熔断器包一层，用来造出转状态的时机；注册表和指标仍用原来那个。
     *
     * @param settings      初始配置
     * @param meters        指标注册表
     * @param nanoTime      计一次调用耗时用的时钟
     * @param halfOpenLimit 试探状态最长多久
     * @param wrap          给每个新建的熔断器包一层
     */
    FleetResilience(ResilienceSettings settings, MeterRegistry meters, LongSupplier nanoTime, Duration halfOpenLimit,
                    UnaryOperator<CircuitBreaker> wrap) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.meters = Objects.requireNonNull(meters, "meters");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.halfOpenLimit = Objects.requireNonNull(halfOpenLimit, "halfOpenLimit");
        this.wrap = Objects.requireNonNull(wrap, "wrap");
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meters);
        Gauge.builder(ACTIVE_REQUESTS, requests, AtomicInteger::get)
                .description("提供方正在处理的请求数")
                .register(meters);
        registerProviderCounter(settings.mode());
    }

    /**
     * 永远放行、什么也不记的实例：没有自动配置时（如单独使用某个过滤器）用它。
     *
     * @return 档位为 {@code off} 的新实例，指标记在它自己的注册表里
     */
    public static FleetResilience disabled() {
        return new FleetResilience(ResilienceSettings.DISABLED, new SimpleMeterRegistry());
    }

    /**
     * 当前生效的配置。
     *
     * @return 配置快照
     */
    public ResilienceSettings settings() {
        return settings;
    }

    /**
     * 整组换上新配置；与当前相同时什么也不做。
     *
     * <p>换了阈值或档位，每个熔断器都换成新的、从关闭重新统计；换下来的停用，到点不再转状态，不计数、不写日志。换成
     * {@code off} 时熔断器连同它们的指标一起去掉。已占的并发名额不清零，按新上限判断后来的调用。</p>
     *
     * @param next 新配置，须已校验
     */
    public void apply(ResilienceSettings next) {
        Objects.requireNonNull(next, "settings");
        synchronized (lock) {
            if (next.equals(settings)) {
                return;
            }
            settings = next;
            if (next.mode() == ResilienceMode.OFF) {
                for (Breaker old : List.copyOf(breakers.values())) {
                    breakers.remove(old.key);
                    registry.remove(old.key.name());
                    old.retire();
                }
                return;
            }
            for (Breaker old : List.copyOf(breakers.values())) {
                CircuitBreaker created =
                        CircuitBreaker.of(old.key.name(), config(next.limitsFor(old.key.target())), old.key.tags());
                Breaker fresh = new Breaker(old.key, next, wrap.apply(created));
                breakers.put(old.key, fresh);
                registry.replace(old.key.name(), created);
                old.retire();
            }
            callers.keySet().forEach(key -> registerCounters(key, next.mode()));
            registerProviderCounter(next.mode());
        }
    }

    /**
     * 占一个调用方并发名额：对一个目标、一个泳道同时在途的调用数。
     *
     * @param target Dubbo 接口全名或 HTTP 服务名
     * @param lane   {@code stable} 或灰度标签
     * @return 名额，调用结束时关掉；{@code off} 档是不占名额的空名额
     * @throws CallRejectedException {@code enforce} 档名额已满（{@link Reason#CALLER_LIMIT}）；{@code observe} 档只记不拒
     */
    public ConcurrencyPermit enterCall(String target, String lane) {
        ResilienceSettings current = settings;
        if (current.mode() == ResilienceMode.OFF) {
            return ConcurrencyPermit.NONE;
        }
        Key key = new Key(target, lane);
        AtomicInteger active = callers.get(key);
        if (active == null) {
            synchronized (lock) {
                active = used(key);
            }
        }
        return occupy(active, current.limitsFor(target).maxConcurrentCalls(), current.mode(), key, Reason.CALLER_LIMIT);
    }

    /**
     * 过熔断，拿到一次尝试的许可；每次重试都要重新拿。
     *
     * @param target Dubbo 接口全名或 HTTP 服务名
     * @param lane   {@code stable} 或灰度标签
     * @return 许可，结束时登记一次结果；{@code off} 档是什么也不记的空许可
     * @throws CallRejectedException 熔断打开，或试探名额已被占用（{@link Reason#BREAKER}）
     */
    public AttemptPermit enterAttempt(String target, String lane) {
        Breaker breaker = breaker(new Key(target, lane));
        return breaker == null ? AttemptPermit.NONE : breaker.enter();
    }

    /**
     * 占一个提供方并发名额：这个进程正在处理的请求数。
     *
     * @return 名额，请求处理完时关掉；{@code off} 档是不占名额的空名额
     * @throws CallRejectedException {@code enforce} 档名额已满（{@link Reason#PROVIDER_LIMIT}）；{@code observe} 档只记不拒
     */
    public ConcurrencyPermit enterRequest() {
        ResilienceSettings current = settings;
        if (current.mode() == ResilienceMode.OFF) {
            return ConcurrencyPermit.NONE;
        }
        return occupy(requests, current.maxConcurrentRequests(), current.mode(), PROVIDER, Reason.PROVIDER_LIMIT);
    }

    /**
     * 网关长接口用：熔断打开时拒绝；试探状态不拒，也不占那一个试探名额。没用到过的目标总是放行。
     *
     * @param target 服务名
     * @param lane   {@code stable} 或灰度标签
     * @throws CallRejectedException {@code enforce} 档且熔断打开（{@link Reason#BREAKER}）
     */
    public void requireNotOpen(String target, String lane) {
        if (settings.mode() != ResilienceMode.ENFORCE) {
            return;
        }
        Breaker breaker = breakers.get(new Key(target, lane));
        if (breaker != null) {
            breaker.requireNotOpen();
        }
    }

    /**
     * 整个调用等满了仍没发出去（一直连不上、没有可用的连接）：记一次失败，类别 {@code unsent}，记在当前的熔断器上。
     *
     * <p>手里留着试探许可的，先调这里，再把许可 {@link AttemptPermit#ignored()}：试探状态只放一个请求，这次失败就结束了这一轮，
     * 许可不会再把名额还回去；许可若属于换配置时换下来的熔断器，这次失败也不会跟着它丢掉。</p>
     *
     * @param target Dubbo 接口全名
     * @param lane   {@code stable} 或灰度标签
     * @param waited 这个调用一共等了多久，记进调用耗时
     */
    public void recordUnsentCall(String target, String lane, Duration waited) {
        Objects.requireNonNull(waited, "waited");
        Breaker breaker = breaker(new Key(target, lane));
        if (breaker != null) {
            breaker.failed(UNSENT, Math.max(0, waited.toNanos()));
        }
    }

    private Breaker breaker(Key key) {
        if (settings.mode() == ResilienceMode.OFF) {
            return null;
        }
        Breaker breaker = breakers.get(key);
        return breaker != null ? breaker : newBreaker(key);
    }

    /** 这个目标、这个泳道第一次过熔断：在锁里建熔断器，与换配置互斥。 */
    private Breaker newBreaker(Key key) {
        synchronized (lock) {
            ResilienceSettings current = settings;
            if (current.mode() == ResilienceMode.OFF) {
                return null;
            }
            Breaker breaker = breakers.get(key);
            if (breaker == null) {
                used(key);
                CircuitBreaker circuitBreaker =
                        registry.circuitBreaker(key.name(), config(current.limitsFor(key.target())), key.tags());
                breaker = new Breaker(key, current, wrap.apply(circuitBreaker));
                breakers.put(key, breaker);
            }
            return breaker;
        }
    }

    /** 目标第一次用到：建并发计数，计数器先以 0 登记。调用时须持有 {@link #lock}。 */
    private AtomicInteger used(Key key) {
        AtomicInteger active = callers.get(key);
        if (active == null) {
            active = new AtomicInteger();
            callers.put(key, active);
            registerCounters(key, settings.mode());
        }
        return active;
    }

    private ConcurrencyPermit occupy(AtomicInteger active, int limit, ResilienceMode mode, Key key, Reason reason) {
        if (mode == ResilienceMode.OBSERVE) {
            if (active.incrementAndGet() > limit) {
                countRejection(key, mode, reason);
            }
            return new Slot(active);
        }
        for (int now = active.get(); ; now = active.get()) {
            if (now >= limit) {
                countRejection(key, mode, reason);
                throw new CallRejectedException(reason, key.target(), key.lane(), Duration.ZERO);
            }
            if (active.compareAndSet(now, now + 1)) {
                return new Slot(active);
            }
        }
    }

    private CircuitBreakerConfig config(Limits limits) {
        SlidingWindowType windowType =
                limits.windowType() == WindowType.COUNT ? SlidingWindowType.COUNT_BASED : SlidingWindowType.TIME_BASED;
        return CircuitBreakerConfig.custom()
                .slidingWindowType(windowType)
                .slidingWindowSize(limits.windowSize())
                .minimumNumberOfCalls(limits.minimumCalls())
                .failureRateThreshold(limits.failureRate())
                .waitDurationInOpenState(limits.openDuration())
                .permittedNumberOfCallsInHalfOpenState(1)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .maxWaitDurationInHalfOpenState(halfOpenLimit)
                .slowCallDurationThreshold(SLOW_CALLS_NEVER)
                .writableStackTraceEnabled(false)
                .build();
    }

    /** 一个目标的计数器以 0 登记：熔断打开、两种调用方拒绝，{@code observe} 档另加达到阈值。 */
    private void registerCounters(Key key, ResilienceMode mode) {
        if (mode == ResilienceMode.OFF) {
            return;
        }
        safely(() -> {
            transitions(key, mode, "open");
            if (mode == ResilienceMode.OBSERVE) {
                transitions(key, mode, "would_open");
            }
            rejections(key, mode, Reason.BREAKER);
            rejections(key, mode, Reason.CALLER_LIMIT);
        });
    }

    private void registerProviderCounter(ResilienceMode mode) {
        if (mode != ResilienceMode.OFF) {
            safely(() -> rejections(PROVIDER, mode, Reason.PROVIDER_LIMIT));
        }
    }

    private void countRejection(Key key, ResilienceMode mode, Reason reason) {
        safely(() -> rejections(key, mode, reason).increment());
    }

    private Counter transitions(Key key, ResilienceMode mode, String state) {
        return Counter.builder(TRANSITIONS)
                .description("熔断状态变化次数")
                .tag("target", key.target())
                .tag("lane", key.lane())
                .tag("mode", tag(mode))
                .tag("state", state)
                .register(meters);
    }

    private Counter rejections(Key key, ResilienceMode mode, Reason reason) {
        return Counter.builder(REJECTIONS)
                .description("自己这边拒绝、没有发出的调用次数")
                .tag("target", key.target())
                .tag("lane", key.lane())
                .tag("mode", tag(mode))
                .tag("reason", reason.name().toLowerCase(Locale.ROOT))
                .register(meters);
    }

    private static String tag(ResilienceMode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    /** 指标和日志出错不能影响调用本身。 */
    private static void safely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.debug("熔断的指标或日志出错：{}", e.getClass().getName());
        }
    }

    /** 目标与泳道。 */
    private record Key(String target, String lane) {

        private Key {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(lane, "lane");
        }

        /** Resilience4j 里的熔断名。 */
        String name() {
            return target + "@" + lane;
        }

        /** Resilience4j 指标另带的标签。 */
        Map<String, String> tags() {
            return Map.of("target", target, "lane", lane);
        }
    }

    /** 一个目标、一个泳道的熔断器，连同建它时的档位和阈值；换配置时整个换掉。 */
    private final class Breaker {

        private final Key key;

        private final ResilienceMode mode;

        private final Duration openDuration;

        private final CircuitBreaker circuitBreaker;

        /** 最近一次失败的类别，打开时写进日志。 */
        private final AtomicReference<String> lastFailure = new AtomicReference<>();

        /** 已被换下：到点自己转状态时不计数、不写日志，并立刻再停用。 */
        private volatile boolean retired;

        Breaker(Key key, ResilienceSettings current, CircuitBreaker circuitBreaker) {
            this.key = key;
            this.mode = current.mode();
            this.openDuration = current.limitsFor(key.target()).openDuration();
            this.circuitBreaker = circuitBreaker;
            circuitBreaker.getEventPublisher()
                    .onStateTransition(event -> safely(() -> transitioned(event.getStateTransition())))
                    .onFailureRateExceeded(event -> safely(() -> thresholdReached(event.getFailureRate())));
            if (mode == ResilienceMode.OBSERVE) {
                circuitBreaker.transitionToMetricsOnlyState();
            }
        }

        AttemptPermit enter() {
            if (!circuitBreaker.tryAcquirePermission()) {
                throw rejected();
            }
            CircuitBreaker.Metrics probe = circuitBreaker.getState() == State.HALF_OPEN ? circuitBreaker.getMetrics() : null;
            return new Attempt(this, nanoTime.getAsLong(), probe);
        }

        void requireNotOpen() {
            if (circuitBreaker.getState() == State.OPEN) {
                throw rejected();
            }
        }

        void succeeded(long elapsedNanos) {
            circuitBreaker.onSuccess(elapsedNanos, TimeUnit.NANOSECONDS);
        }

        void failed(String category, long elapsedNanos) {
            lastFailure.set(category);
            circuitBreaker.onError(elapsedNanos, TimeUnit.NANOSECONDS, FAILURE);
        }

        /**
         * 试探被取消：仍在拿到名额的那一轮试探里才把名额还回去。普通调用不还：试探状态下多还一个，就会同时放进两个试探。
         *
         * <p>先看状态再看统计对象（{@link #probingIn}）。这一轮结束后，打开状态沿用这一轮的统计对象；只看统计对象的话，判断之后、
         * 还名额之前恰好到点转成下一轮试探，名额就还进了下一轮。先看状态，要整个打开时长都落在这两步之间才会还错。</p>
         */
        void giveBack(CircuitBreaker.Metrics probe) {
            if (probingIn(probe)) {
                circuitBreaker.releasePermission();
            }
        }

        /** 仍在试探，而且还是拿到这个名额的那一轮：每一轮试探 Resilience4j 都新建统计对象。 */
        boolean probingIn(CircuitBreaker.Metrics probe) {
            return circuitBreaker.getState() == State.HALF_OPEN && circuitBreaker.getMetrics() == probe;
        }

        void retire() {
            retired = true;
            circuitBreaker.transitionToDisabledState();
        }

        private CallRejectedException rejected() {
            countRejection(key, mode, Reason.BREAKER);
            return new CallRejectedException(Reason.BREAKER, key.target(), key.lane(), openDuration);
        }

        private void transitioned(StateTransition transition) {
            if (retired) {
                // 定时转换恰好与停用撞在一起时，它会把停用的状态转走；再停一次，免得换下来的熔断器一直空转。
                if (transition.getToState() != State.DISABLED) {
                    circuitBreaker.transitionToDisabledState();
                }
                return;
            }
            if (breakers.get(key) != this) {
                return;
            }
            switch (transition.getToState()) {
                case OPEN -> opened();
                case HALF_OPEN -> {
                    transitions(key, mode, "half_open").increment();
                    log.debug("熔断转为试探：目标 {}，泳道 {}", key.target(), key.lane());
                }
                case CLOSED -> {
                    transitions(key, mode, "closed").increment();
                    log.info("熔断恢复：目标 {}，泳道 {}，试探成功", key.target(), key.lane());
                }
                default -> {
                }
            }
        }

        private void opened() {
            transitions(key, mode, "open").increment();
            float failureRate = circuitBreaker.getMetrics().getFailureRate();
            if (failureRate < 0) {
                log.warn("熔断打开：目标 {}，泳道 {}，试探 {} 内没有结果；{} 后再试探", key.target(), key.lane(),
                        duration(halfOpenLimit), duration(openDuration));
            } else {
                log.warn("熔断打开：目标 {}，泳道 {}，失败率 {}，最近一次失败 {}；{} 后自动转为试探", key.target(), key.lane(),
                        percent(failureRate), lastFailure.get(), duration(openDuration));
            }
        }

        /** {@code observe} 档达到阈值：Resilience4j 对每个熔断器只报这一次，换了配置再重新计。 */
        private void thresholdReached(float failureRate) {
            if (mode != ResilienceMode.OBSERVE || retired || breakers.get(key) != this) {
                return;
            }
            transitions(key, mode, "would_open").increment();
            log.warn("熔断达到阈值，observe 档只记不拒：目标 {}，泳道 {}，失败率 {}，最近一次失败 {}", key.target(), key.lane(),
                    percent(failureRate), lastFailure.get());
        }
    }

    /** 一次尝试的许可：只认第一次登记的结果。 */
    private final class Attempt implements AttemptPermit {

        private final Breaker breaker;

        private final long started;

        /** 试探时那一轮的统计对象，用来认出还是不是同一轮试探；普通调用是 {@code null}。 */
        private final CircuitBreaker.Metrics probe;

        private final AtomicBoolean done = new AtomicBoolean();

        Attempt(Breaker breaker, long started, CircuitBreaker.Metrics probe) {
            this.breaker = breaker;
            this.started = started;
            this.probe = probe;
        }

        @Override
        public void succeeded() {
            if (done.compareAndSet(false, true)) {
                breaker.succeeded(elapsed());
            }
        }

        @Override
        public void failed(String category) {
            if (done.compareAndSet(false, true)) {
                breaker.failed(category, elapsed());
            }
        }

        @Override
        public void ignored() {
            if (done.compareAndSet(false, true) && probe != null) {
                breaker.giveBack(probe);
            }
        }

        @Override
        public boolean probing() {
            return probe != null && !done.get() && breaker.probingIn(probe);
        }

        private long elapsed() {
            return Math.max(0, nanoTime.getAsLong() - started);
        }
    }

    /** 一个并发名额：关两次只归还一次。 */
    private static final class Slot implements ConcurrencyPermit {

        private final AtomicInteger active;

        private final AtomicBoolean closed = new AtomicBoolean();

        Slot(AtomicInteger active) {
            this.active = active;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                active.decrementAndGet();
            }
        }
    }

    /** 交给 Resilience4j 的失败：不带堆栈，不带请求内容。 */
    private static final class AttemptFailed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        AttemptFailed() {
            super("调用失败", null, false, false);
        }
    }
}
