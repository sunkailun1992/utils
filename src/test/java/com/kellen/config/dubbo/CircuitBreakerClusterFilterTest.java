package com.kellen.config.dubbo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.config.dubbo.RetryFixtures.EmptyDirectory;
import com.kellen.config.dubbo.RetryFixtures.FakeProvider;
import com.kellen.config.dubbo.RetryFixtures.Service;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.FleetResilienceAutoConfiguration;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.spring.extension.SpringExtensionInjector;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.kellen.config.dubbo.RetryFixtures.unavailableAfterSend;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 熔断过滤器在“重试 → 熔断 → 目录”这条链里怎么记每一次尝试（设计稿“什么算失败”）：断开、对方说过载、等了自己超时一半以上的超时算失败；
 * 对方答了（含业务异常和对端拒绝）算成功；没发出去、没有可用实例、本地拒绝、因上游时间不够而提前到的超时都不计。熔断打开时这次尝试立刻被拒，
 * 调用方看到“过载”（{@code RESOURCE_EXHAUSTED}），重试层不再重试。整个调用等满了仍没发出去，由重试层记一次失败。
 *
 * <p>链由 {@link RetryFixtures} 搭，过滤器由 Dubbo 按 SPI 创建；用例从模块的扩展加载器取出同一个实例，注入 {@link FleetResilience}。
 * 打开时长设成 10 秒，用例期间不会自己转成试探。超时类用例用虚拟时钟：假提供方把时钟拨到“等满”的那一刻再抛超时，结果不受机器快慢影响。
 * 试探类用例另建一个打开 200 毫秒的熔断，等它自己转成试探（条件成立为止，最多 5 秒）。</p>
 */
class CircuitBreakerClusterFilterTest {

    private static final String INTERFACE = RetryFixtures.INTERFACE;

    private static final String STABLE = "stable";

    private static final String CANARY_TAG = "canary-a";

    private static final String GRANT_TOKEN = "breaker-test-grant";

    /** 足够长：用例期间熔断不会自己转成试探。 */
    private static final Duration STAYS_OPEN = Duration.ofSeconds(10);

    /** 试探类用例：打开后很快自己转成试探。 */
    private static final Duration OPENS_BRIEFLY = Duration.ofMillis(200);

    /** 默认的 Dubbo 调用超时：试探类用例的调用等满它才放弃。 */
    private static final String ONE_SECOND = "1000";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(enforce(STAYS_OPEN), meters);

    /** 试探类用例换上的熔断（{@link #halfOpen()}），结束时停用。 */
    private FleetResilience recovering;

    private final AtomicLong clock = new AtomicLong();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(FleetResilience.class);

    private FrameworkModel framework;

    private ApplicationModel application;

    private ModuleModel module;

    @BeforeEach
    void newModel() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        module = application.getDefaultModule();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void destroyModel() {
        logger.detachAppender(logs);
        // 换成 off 会停用全部熔断器，打开状态的定时转换不会拖到后面的用例里。
        resilience.apply(ResilienceSettings.DISABLED);
        if (recovering != null) {
            recovering.apply(ResilienceSettings.DISABLED);
        }
        CanaryContext.clear();
        RpcContext.removeContext();
        framework.destroy();
    }

    @Test
    void aBrokenIdempotentCallCountsThreeTimes() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"))
                .thenThrow(unavailableAfterSend(), unavailableAfterSend(), unavailableAfterSend());
        Invoker<Service> cluster = wired(consumer(), provider);

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read"))).isInstanceOf(RpcException.class);

        assertThat(provider.calls()).isEqualTo(3);
        assertThat(calls(STABLE, "failed")).isEqualTo(3);
        assertThat(transitions(STABLE, "open")).isZero();
    }

    /** 打开时这次尝试就地被拒、没有发出，重试层也不再试：只拒了一次（重试了会再拒一次），提供方一次也没收到。 */
    @Test
    void anOpenBreakerEndsTheRetryLoopAtOnce() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"));
        Invoker<Service> cluster = wired(consumer(), provider);
        open(STABLE);

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read")))
                .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.OVERLOADED));

        assertThat(rejections(STABLE)).isEqualTo(1);
        assertThat(provider.calls()).isZero();
    }

    /**
     * 连接一直不可用：每次尝试都没发出去，不计；整个调用等满了自己的超时（1 秒），由重试层记一次失败，连续 5 个这样的调用就打开。
     * 1 秒的超时下重试层的退避（约 0.1、0.2、0.4 秒）至少要睡到 0.58 秒才会放弃，稳过一半。
     */
    @Test
    void unsentAttemptsDoNotCountButAWholeUnsentCallDoes() {
        Invoker<Service> cluster = wired(consumer("timeout", "1000"), neverAvailable());

        for (int call = 1; call <= 5; call++) {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
            assertThat(calls(STABLE, "failed")).isEqualTo(call);
        }

        assertThat(transitions(STABLE, "open")).isEqualTo(1);
        assertThat(lastOpenWarning()).contains("unsent");
    }

    @Test
    void fiveTimeoutsOpen() {
        FakeProvider provider = new FakeProvider(provider(31001));
        for (int i = 0; i < 5; i++) {
            provider.thenReturn(timesOutAfter(Duration.ofMillis(1000)));
        }
        Invoker<Service> cluster = wired(consumer("timeout", "1000"), provider);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read")))
                    .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.TIMEOUT));
        }

        assertThat(transitions(STABLE, "open")).isEqualTo(1);
        assertThat(lastOpenWarning()).contains("timeout");
    }

    /** 对方答了就算成功：业务异常、对端说没有权限（{@code PERMISSION_DENIED}），各 20 次也不打开。 */
    @Test
    void twentyBusinessErrorsAndRefusalsStayClosed() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"));
        for (int i = 0; i < 20; i++) {
            provider.thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(new IllegalStateException("biz"), invocation));
            provider.thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(
                    TriRpcStatus.fromCode(TriRpcStatus.Code.PERMISSION_DENIED).withDescription("denied").asException(), invocation));
        }
        Invoker<Service> cluster = wired(consumer(), provider);

        for (int i = 0; i < 20; i++) {
            assertThat(cluster.invoke(RetryFixtures.invocation("read")).getException()).isInstanceOf(IllegalStateException.class);
            Result denied = cluster.invoke(RetryFixtures.invocation("read"));
            assertThatThrownBy(denied::recreate).isInstanceOf(RpcException.class).hasRootCauseInstanceOf(StatusRpcException.class);
        }

        assertThat(provider.calls()).isEqualTo(40);
        assertThat(calls(STABLE, "successful")).isEqualTo(40);
        assertThat(calls(STABLE, "failed")).isZero();
        assertThat(transitions(STABLE, "open")).isZero();
    }

    /**
     * 自己的超时 1 秒，上游只剩 400 毫秒：超时是上游的时间用完了，不算对方的失败；上游剩 600 毫秒时等过了自己超时的一半，5 次就打开。
     * 上游的倒计时每次都重新放：倒计时从放上时开始走，Dubbo 调用端又不清服务端附件，不重放就一直沿用前一个、越用越少。
     */
    @Test
    void aShortUpstreamDeadlineIsNotHeldAgainstTheProvider() {
        FakeProvider provider = new FakeProvider(provider(31001));
        Invoker<Service> cluster = wired(consumer("timeout", "1000"), provider);

        for (int i = 0; i < 5; i++) {
            provider.thenReturn(timesOutAfter(Duration.ofMillis(400)));
            upstreamLeaves(Duration.ofMillis(400));
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read"))).isInstanceOf(RpcException.class);
        }
        assertThat(calls(STABLE, "failed")).isZero();
        assertThat(transitions(STABLE, "open")).isZero();

        for (int i = 0; i < 5; i++) {
            provider.thenReturn(timesOutAfter(Duration.ofMillis(600)));
            upstreamLeaves(Duration.ofMillis(600));
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read"))).isInstanceOf(RpcException.class);
        }
        assertThat(calls(STABLE, "failed")).isEqualTo(5);
        assertThat(transitions(STABLE, "open")).isEqualTo(1);
    }

    /**
     * 一半按这个调用自己的超时算，重试时也一样：Triple 调用端每次尝试都把剩余时间写回调用对象的 {@code timeout} 附件，
     * 第二次尝试不能拿它当自己的超时。自己 1 秒，第一次发出后断开（记失败），第二次等了 300 毫秒超时：不到一半，不记。
     */
    @Test
    void aRetryIsJudgedAgainstTheCallsOwnTimeout() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"))
                .thenReturn(invocation -> {
                    invocation.setAttachment(CommonConstants.TIMEOUT_KEY, "100");
                    throw unavailableAfterSend();
                })
                .thenReturn(timesOutAfter(Duration.ofMillis(300)));
        Invoker<Service> cluster = wired(consumer("timeout", "1000"), provider);

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read")))
                .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.TIMEOUT));

        assertThat(provider.calls()).isEqualTo(2);
        assertThat(calls(STABLE, "failed")).isEqualTo(1);
    }

    /** 上游只剩 200 毫秒、请求一直没发出去：整个调用不到自己超时（1 秒）的一半就到了截止时间，不记。 */
    @Test
    void theSameHalfRuleAppliesToUnsentCalls() {
        Invoker<Service> cluster = wired(consumer("timeout", "1000"), neverAvailable());

        for (int i = 0; i < 5; i++) {
            // 200 毫秒：第一次退避（0.1–0.12 秒）后剩下的不够第二次，约 0.12 秒就放弃，离一半（0.5 秒）留足余量，机器再慢也不会越过。
            upstreamLeaves(Duration.ofMillis(200));
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        }

        assertThat(calls(STABLE, "failed")).isZero();
        assertThat(transitions(STABLE, "open")).isZero();
    }

    @Test
    void missingProvidersAreNotCounted() {
        Invoker<Service> empty = wired(RetryFixtures.join(new EmptyDirectory(consumer().setScopeModel(module))));
        Invoker<Service> stableOnly = wired(consumer("traffic.canary.enabled", "true"), new FakeProvider(provider(31001)));

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> empty.invoke(RetryFixtures.invocation("read"))).isInstanceOfSatisfying(RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER));
        }
        bindCanary();
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> stableOnly.invoke(RetryFixtures.invocation("read"))).isInstanceOfSatisfying(RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER));
        }

        for (String lane : new String[] {STABLE, CANARY_TAG}) {
            assertThat(calls(lane, "failed")).as(lane).isZero();
            assertThat(calls(lane, "successful")).as(lane).isZero();
        }
    }

    /**
     * 本进程拒绝的（接口不在身份策略表里、取不到事务令牌、对方身份没核对上）请求没有发出去，不算对方的失败。标记只管它所在的那次尝试：
     * 第一次尝试本地拒绝且没发出、被重试，第二次发出后断开，第二次照常记失败。
     */
    @Test
    void locallyRejectedCallsAreNotCounted() {
        FakeProvider provider = new FakeProvider(provider(31001));
        for (int i = 0; i < 10; i++) {
            provider.thenReturn(invocation -> {
                LocalRejection.mark(invocation);
                throw new RpcException(RpcException.FORBIDDEN_EXCEPTION, "本地拒绝");
            });
        }
        Invoker<Service> cluster = wired(consumer(), provider);

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOfSatisfying(RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));
        }
        assertThat(calls(STABLE, "failed")).isZero();
        assertThat(calls(STABLE, "successful")).isZero();

        provider.thenReturn(invocation -> {
            LocalRejection.mark(invocation);
            UnprocessedRequestFilter.markNotSent(invocation);
            throw new RpcException(RpcException.NETWORK_EXCEPTION, "本地拒绝，没有发出");
        }).thenThrow(unavailableAfterSend());

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(provider.calls()).isEqualTo(12);
        assertThat(calls(STABLE, "failed")).as("第二次尝试前标记已清掉").isEqualTo(1);
    }

    /**
     * 调用方自己的线程被中断（停机、上层取消）：Dubbo 等结果时被中断，补回中断标记，抛出以 {@link InterruptedException} 为原因的
     * {@link RpcException}（{@code AbstractInvoker#waitForResultIfSync}）。对方没答也没坏，不计。同样的异常、本线程没被中断时是对方转回来的，
     * 按对方答了计成功。
     */
    @Test
    void anInterruptedWaitIsNotCounted() {
        FakeProvider provider = new FakeProvider(provider(31001));
        provider.thenReturn(invocation -> {
            Thread.currentThread().interrupt();
            throw interruptedWait();
        }).thenThrow(interruptedWait());
        Invoker<Service> cluster = wired(consumer(), provider);

        try {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class)
                    .hasRootCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).as("中断标记留给调用方").isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(calls(STABLE, "successful")).isZero();
        assertThat(calls(STABLE, "failed")).isZero();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(calls(STABLE, "successful")).as("本线程没被中断：对方转回来的，算对方答了").isEqualTo(1);
        assertThat(provider.calls()).isEqualTo(2);
    }

    /**
     * 试探名额归整次调用：试探的那个调用一直没发出去时，名额留在它身上、重试接着用，别的调用立刻被拒（过载），不会轮流拿走名额、
     * 各自重试到截止时间；它等满自己的超时（1 秒）后记一次 unsent，重新打开。
     *
     * <p>插进来的调用在试探调用第一次尝试结束后、第二次尝试之前，由目录同步跑完：重试层每次尝试前后各问一次目录复查，试探调用开始后
     * 第二次问时插进去。提供方一直可用、每次都答“没发出去”，Dubbo 不会把它移出可用列表，自己也就不在调用期间问目录复查（建目录时
     * 问的不算），插进去的时刻只取决于重试层，结果不取决于机器快慢。</p>
     */
    @Test
    void theProbeStaysWithItsCallWhileItsAttemptsAreUnsent() {
        halfOpen();
        FakeProvider neverSends = new FakeProvider(provider(31001));
        for (int i = 0; i < 10; i++) {
            neverSends.thenReturn(invocation -> {
                UnprocessedRequestFilter.markNotSent(invocation);
                throw new RpcException(RpcException.NETWORK_EXCEPTION, "连接不可用，没有发出");
            });
        }
        Invoker<Service> intruding = RetryFixtures.cluster(application, consumer("timeout", ONE_SECOND), neverAvailable());
        AtomicReference<Throwable> intruder = new AtomicReference<>();
        AtomicBoolean calling = new AtomicBoolean();
        Thread probingThread = Thread.currentThread();
        AtomicInteger rechecks = new AtomicInteger();
        StaticDirectory<Service> directory = new StaticDirectory<Service>(consumer("timeout", ONE_SECOND),
                RetryFixtures.consumerChains(neverSends)) {
            @Override
            public List<Invoker<Service>> getInvokersToReconnect() {
                if (calling.get() && Thread.currentThread() == probingThread && rechecks.incrementAndGet() == 2) {
                    intruder.set(failureOnAnotherThread(intruding));
                }
                return super.getInvokersToReconnect();
            }
        };
        directory.buildRouterChain();
        Invoker<Service> probing = RetryFixtures.join(directory);

        calling.set(true);
        assertThatThrownBy(() -> probing.invoke(RetryFixtures.invocation("write")))
                .satisfies(failure -> assertThat(categoryOf(failure)).isNotEqualTo(DubboFailureCategory.OVERLOADED));

        assertThat(intruder.get()).as("试探期间插进来的调用")
                .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.OVERLOADED));
        assertThat(calls(STABLE, "failed")).as("打开时的 5 次加试探调用的 1 次").isEqualTo(6);
        assertThat(transitions(STABLE, "open")).isEqualTo(2);
        assertThat(lastOpenWarning()).contains("unsent");
    }

    /**
     * 试探的调用一直没发出去，等满之前换了配置（熔断器整个换新）：留着的试探许可属于换下来的熔断器，记在它上面就丢了。整个调用等满了的
     * 那次 unsent 记在当前的熔断器上。
     *
     * <p>换配置插在唯一一次尝试结束后、重试层第二次问目录复查时（同 {@link #theProbeStaysWithItsCallWhileItsAttemptsAreUnsent}）。调用超时
     * 100 毫秒，提供方处理 60 毫秒才答没发出去：已过超时的一半，剩下的不到 40 毫秒，不够第一次退避（100–120 毫秒），只尝试这一次。机器
     * 再慢也只会等得更久，结论不变。</p>
     */
    @Test
    void anUnsentCallWhoseProbeWentStaleIsRecordedOnTheCurrentBreaker() {
        halfOpen();
        FakeProvider neverSends = new FakeProvider(provider(31001)).thenReturn(invocation -> {
            UnprocessedRequestFilter.markNotSent(invocation);
            pause(Duration.ofMillis(60));
            throw new RpcException(RpcException.NETWORK_EXCEPTION, "连接不可用，没有发出");
        });
        AtomicBoolean calling = new AtomicBoolean();
        Thread probingThread = Thread.currentThread();
        AtomicInteger rechecks = new AtomicInteger();
        StaticDirectory<Service> directory = new StaticDirectory<Service>(consumer("timeout", "100"),
                RetryFixtures.consumerChains(neverSends)) {
            @Override
            public List<Invoker<Service>> getInvokersToReconnect() {
                if (calling.get() && Thread.currentThread() == probingThread && rechecks.incrementAndGet() == 2) {
                    recovering.apply(enforce(STAYS_OPEN));
                }
                return super.getInvokersToReconnect();
            }
        };
        directory.buildRouterChain();
        Invoker<Service> probing = RetryFixtures.join(directory);

        calling.set(true);
        assertThatThrownBy(() -> probing.invoke(RetryFixtures.invocation("write")))
                .satisfies(failure -> assertThat(categoryOf(failure)).isNotEqualTo(DubboFailureCategory.OVERLOADED));

        assertThat(neverSends.calls()).as("只尝试一次").isEqualTo(1);
        assertThat(rechecks.get()).as("配置在尝试结束后换上").isEqualTo(2);
        assertThat(calls(STABLE, "failed")).as("换上的熔断器记了这次 unsent").isEqualTo(1);
    }

    /**
     * 试探的调用因为上游时间不够提前结束（没到自己超时的一半，不记失败）：留着的名额在调用结束时还回去，下一个调用接着试探，成功就关闭。
     */
    @Test
    void aProbeCallThatEndsEarlyGivesTheProbeBack() {
        halfOpen();
        Invoker<Service> down = RetryFixtures.cluster(application, consumer("timeout", ONE_SECOND), neverAvailable());
        Invoker<Service> up = RetryFixtures.cluster(application, consumer(), new FakeProvider(provider(31001)));

        upstreamLeaves(Duration.ofMillis(200));
        assertThatThrownBy(() -> down.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        // Dubbo 调用端不清服务端附件：上游的倒计时还留着，下一个调用会带上，时间用完就当场超时。下一个调用不属于那个上游请求，先去掉。
        RpcContext.getServerAttachment().removeAttachment(CommonConstants.TIME_COUNTDOWN_KEY);

        assertThat(up.invoke(RetryFixtures.invocation("read")).getValue()).isEqualTo("ok:read");
        assertThat(transitions(STABLE, "closed")).isEqualTo(1);
        assertThat(calls(STABLE, "failed")).as("只有打开时的 5 次").isEqualTo(5);
    }

    /** 引用上去掉了统一重试时没人替调用留名额：没发出去的试探尝试结束就还回名额，不会丢。 */
    @Test
    void withoutTheRetryLayerAnUnsentProbeGivesItsPermitBackAtOnce() {
        halfOpen();
        Invoker<Service> down = RetryFixtures.cluster(application,
                consumer("timeout", ONE_SECOND, "reference.filter", "-kellenConsumerRetry"), neverAvailable());
        Invoker<Service> up = RetryFixtures.cluster(application, consumer(), new FakeProvider(provider(31001)));

        assertThatThrownBy(() -> down.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);

        assertThat(up.invoke(RetryFixtures.invocation("read")).getValue()).isEqualTo("ok:read");
        assertThat(transitions(STABLE, "closed")).isEqualTo(1);
    }

    /** 灰度一路打开后，稳定的调用照常；灰度的调用被拒，没有落到稳定实例上。 */
    @Test
    void canaryAndStableAreSeparate() {
        FakeProvider stable = new FakeProvider(provider(31001));
        FakeProvider canary = new FakeProvider(provider(31002, CommonConstants.TAG_KEY, CANARY_TAG));
        for (int i = 0; i < 5; i++) {
            canary.thenThrow(unavailableAfterSend());
        }
        Invoker<Service> cluster = wired(consumer("traffic.canary.enabled", "true"), stable, canary);

        bindCanary();
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        }
        assertThat(transitions(CANARY_TAG, "open")).isEqualTo(1);

        CanaryContext.clear();
        assertThat(cluster.invoke(RetryFixtures.invocation("write")).getValue()).isEqualTo("ok:write");

        bindCanary();
        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write")))
                .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.OVERLOADED));

        assertThat(canary.calls()).isEqualTo(5);
        assertThat(stable.calls()).isEqualTo(1);
        assertThat(transitions(STABLE, "open")).isZero();
    }

    @Test
    void asyncCallsPassThrough() {
        FakeProvider provider = new FakeProvider(provider(31001)).thenThrow(unavailableAfterSend());
        Invoker<Service> cluster = wired(consumer(), provider);
        open(STABLE);
        RpcInvocation failing = RetryFixtures.invocation("read");
        failing.setInvokeMode(InvokeMode.ASYNC);
        RpcInvocation succeeding = RetryFixtures.invocation("read");
        succeeding.setInvokeMode(InvokeMode.ASYNC);

        assertThatThrownBy(() -> cluster.invoke(failing)).isInstanceOf(RpcException.class);
        assertThat(cluster.invoke(succeeding).getValue()).isEqualTo("ok:read");

        assertThat(provider.calls()).isEqualTo(2);
        assertThat(calls(STABLE, "failed")).as("只有打开时记的 5 次").isEqualTo(5);
        assertThat(calls(STABLE, "successful")).isZero();
    }

    /** 不在 Spring 里（Dubbo 没注入 {@code fleetResilience}）：按 off 处理，照常调用，什么也不记。 */
    @Test
    void withoutTheBeanNothingIsCounted() {
        FakeProvider provider = new FakeProvider(provider(31001));
        for (int i = 0; i < 10; i++) {
            provider.thenThrow(unavailableAfterSend());
        }
        Invoker<Service> cluster = RetryFixtures.cluster(application, consumer(), provider);

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write")))
                    .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.SENT_TRANSIENT));
        }

        assertThat(provider.calls()).isEqualTo(10);
        assertThat(meters.find("resilience4j.circuitbreaker.calls").meters()).isEmpty();
    }

    /**
     * 按 Dubbo 运行时的方式注入：Dubbo 按 setter 名到 Spring 取 bean {@code fleetResilience}（{@link FleetResilienceAutoConfiguration}
     * 注册的就是这个名字），不按类型找；直接调 setter 的用例覆盖不到这条路径。
     */
    @Test
    void dubboInjectsTheResilienceFromSpringByName() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(FleetResilienceAutoConfiguration.class))
                .withPropertyValues("fleet.resilience.mode=enforce")
                .run(context -> {
                    SpringExtensionInjector.get(application).init(context);
                    SpringExtensionInjector.get(module).init(context);
                    FleetResilience fromSpring = context.getBean("fleetResilience", FleetResilience.class);
                    for (int i = 0; i < 5; i++) {
                        fromSpring.enterAttempt(INTERFACE, STABLE).failed("timeout");
                    }
                    FakeProvider provider = new FakeProvider(provider(31001));
                    Invoker<Service> cluster = RetryFixtures.cluster(application, consumer(), provider);

                    assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read")))
                            .satisfies(failure -> assertThat(categoryOf(failure)).isEqualTo(DubboFailureCategory.OVERLOADED));
                    assertThat(provider.calls()).isZero();
                    fromSpring.apply(ResilienceSettings.DISABLED);
                });
    }

    private static ResilienceSettings enforce(Duration openDuration) {
        return new ResilienceSettings(ResilienceMode.ENFORCE, new Limits(WindowType.COUNT, 10, 5, 50f, openDuration, 50), 32,
                Map.of());
    }

    /** 搭好链，再把熔断、重试、并发上限三个过滤器（Dubbo 创建的同一批实例）接上本用例的熔断与虚拟时钟。 */
    @SafeVarargs
    private Invoker<Service> wired(URL consumer, Invoker<Service>... providers) {
        return wired(RetryFixtures.cluster(application, consumer, providers));
    }

    private Invoker<Service> wired(Invoker<Service> cluster) {
        RetryFixtures.useResilience(module, resilience);
        RetryFixtures.clusterFilter(module, "kellenCircuitBreaker", CircuitBreakerClusterFilter.class).useClock(clock::get);
        return cluster;
    }

    /** 假提供方的一步：把虚拟时钟拨过 {@code waited}，再像 Dubbo 等满超时那样抛出。 */
    private Function<Invocation, Result> timesOutAfter(Duration waited) {
        return invocation -> {
            clock.addAndGet(waited.toNanos());
            throw new RpcException(RpcException.TIMEOUT_EXCEPTION, "等满了超时");
        };
    }

    /** 直接经熔断登记 5 次失败，把这一路打开；不经过提供方。 */
    private void open(String lane) {
        for (int i = 0; i < 5; i++) {
            resilience.enterAttempt(INTERFACE, lane).failed("timeout");
        }
        assertThat(transitions(lane, "open")).isEqualTo(1);
    }

    /** 换上打开 200 毫秒的熔断（三个过滤器一起），登记 5 次失败打开，再等它自己转成试探。 */
    private void halfOpen() {
        recovering = new FleetResilience(enforce(OPENS_BRIEFLY), meters);
        RetryFixtures.useResilience(module, recovering);
        for (int i = 0; i < 5; i++) {
            recovering.enterAttempt(INTERFACE, STABLE).failed("timeout");
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> transitions(STABLE, "half_open") == 1);
    }

    /** 在另一个线程上调一次写方法，等它结束，交回它抛出的异常（没抛为 {@code null}）。30 秒只防卡死，不是断言。 */
    private static Throwable failureOnAnotherThread(Invoker<Service> cluster) {
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            return other.submit(() -> {
                try {
                    cluster.invoke(RetryFixtures.invocation("write"));
                    return (Throwable) null;
                } catch (RpcException failure) {
                    return failure;
                } finally {
                    RpcContext.removeContext();
                }
            }).get(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        } catch (ExecutionException | TimeoutException failed) {
            throw new IllegalStateException(failed);
        } finally {
            other.shutdownNow();
        }
    }

    /** 模拟本服务正在处理的上游请求只剩这么多时间（ConsumerContextFilter 会把它带进这次调用）。 */
    private static void upstreamLeaves(Duration remaining) {
        RpcContext.getServerAttachment().setObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY,
                TimeoutCountDown.newCountDown(remaining.toMillis(), TimeUnit.MILLISECONDS));
    }

    /** 提供方处理这么久才答。 */
    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /** Dubbo 等结果时被中断抛出的异常：码是未知，原因是 {@link InterruptedException}。 */
    private static RpcException interruptedWait() {
        return new RpcException("Interrupted unexpectedly while waiting for remote result to return!", new InterruptedException());
    }

    private FakeProvider neverAvailable() {
        return new FakeProvider(provider(31001)).availableAfter(Duration.ofHours(1));
    }

    private static DubboFailureCategory categoryOf(Throwable failure) {
        assertThat(failure).isInstanceOf(RpcException.class);
        return DubboFailureClassifier.classify((RpcException) failure, false, false);
    }

    private double calls(String lane, String kind) {
        Timer timer = meters.find("resilience4j.circuitbreaker.calls").tags("target", INTERFACE, "lane", lane, "kind", kind).timer();
        return timer == null ? 0 : timer.count();
    }

    private double rejections(String lane) {
        Counter counter = meters.find("fleet.resilience.rejections").tags("target", INTERFACE, "lane", lane, "reason", "breaker")
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private double transitions(String lane, String state) {
        Counter counter = meters.find("fleet.resilience.transitions").tags("target", INTERFACE, "lane", lane, "state", state).counter();
        return counter == null ? 0 : counter.count();
    }

    private String lastOpenWarning() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("熔断打开")).reduce((first, second) -> second).orElse("");
    }

    private URL consumer(String... keyValues) {
        String[] parameters = new String[keyValues.length + 4];
        parameters[0] = "timeout";
        parameters[1] = "3000";
        parameters[2] = "retries";
        parameters[3] = "0";
        System.arraycopy(keyValues, 0, parameters, 4, keyValues.length);
        return RetryFixtures.consumerUrl(module, parameters);
    }

    private URL provider(int port, String... keyValues) {
        return RetryFixtures.providerUrl(module, port, keyValues);
    }

    private static void bindCanary() {
        CanaryGrant grant = new CanaryGrant("retry-test-provider", CANARY_TAG, Instant.now().plusSeconds(120));
        CanaryContext.set(new CanaryContext.Snapshot(grant, GRANT_TOKEN));
    }
}
