package com.kellen.config.dubbo;

import com.kellen.config.dubbo.RetryFixtures.FakeProvider;
import com.kellen.config.dubbo.RetryFixtures.Service;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.kellen.config.dubbo.RetryFixtures.elapsedMillis;
import static com.kellen.config.dubbo.RetryFixtures.unavailableAfterSend;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 集群层过滤器守住这次调用的超时：每次尝试拿到剩余时间，退避不睡过截止时间，上游带来的更短倒计时优先；
 * 等待时被中断立即停下；调用结束后不在线程上留下重试用的附件。
 *
 * <p>不卡墙钟上限（TESTING_SPEC「测试稳定性」），截止时间管住了什么看两个计数：放弃重试的原因，和重试了几次。退避依次约
 * 100～120、160～240、320～480 毫秒（{@link DubboRetryPolicy}），剩下的时间比这次退避长才睡，所以截止时间 T 内最多睡 m 次，
 * m 是前 m 次退避下限之和仍小于 T 的最大值：150、200 毫秒最多 1 次，300 毫秒最多 2 次；截止时间放长就会多睡几次。</p>
 */
class ConsumerRetryClusterFilterDeadlineTest {

    private FrameworkModel framework;

    private ApplicationModel application;

    private ModuleModel module;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void newModel() {
        Metrics.addRegistry(meters);
        framework = new FrameworkModel();
        application = framework.newApplication();
        module = application.getDefaultModule();
    }

    @AfterEach
    void destroyModel() {
        Thread.interrupted();
        RpcContext.removeContext();
        framework.destroy();
        Metrics.removeRegistry(meters);
        meters.close();
    }

    /**
     * 提供方一直回不来：按截止时间放弃，300 毫秒内最多重试两次。放弃前至少用掉 100 毫秒：第一次退避前就放弃，说明剩下的不到
     * 120 毫秒、已过 180 毫秒；之后放弃，已睡过第一次退避（100 毫秒起）。这是下限，由退避本身保证，与机器快慢无关。
     */
    @Test
    void deadlineBoundsTheTotalTime() {
        Invoker<Service> cluster = cluster(consumer("timeout", "300"), neverAvailable());
        long start = System.nanoTime();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(elapsedMillis(start)).as("截止时间之前不放弃").isGreaterThanOrEqualTo(100L);
        assertThat(givenUpFor("deadline")).isEqualTo(1.0);
        assertThat(retries()).isLessThanOrEqualTo(2.0);
    }

    /**
     * 上游只剩 200 毫秒、引用自己是 3000 毫秒：按 200 毫秒最多重试一次；按 3000 毫秒会重试五六次。
     */
    @Test
    void upstreamCountdownBoundsTheDeadline() {
        Invoker<Service> cluster = cluster(consumer("timeout", "3000"), neverAvailable());
        // ConsumerContextFilter 会把上游请求带来的倒计时从服务端附件带进客户端附件。
        RpcContext.getServerAttachment().setObjectAttachment(
                CommonConstants.TIME_COUNTDOWN_KEY, TimeoutCountDown.newCountDown(200, TimeUnit.MILLISECONDS));

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(givenUpFor("deadline")).isEqualTo(1.0);
        assertThat(retries()).isLessThanOrEqualTo(1.0);
    }

    /**
     * 上游剩余时间比引用自己的超时长时，不延长自己的超时：截止时间取两者较小。按自己的 300 毫秒最多重试两次；按上游的
     * 2000 毫秒会重试四次。
     */
    @Test
    void upstreamCountdownLongerThanOwnTimeoutDoesNotExtendIt() {
        Invoker<Service> cluster = cluster(consumer("timeout", "300"), neverAvailable());
        RpcContext.getServerAttachment().setObjectAttachment(
                CommonConstants.TIME_COUNTDOWN_KEY, TimeoutCountDown.newCountDown(2000, TimeUnit.MILLISECONDS));

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(givenUpFor("deadline")).isEqualTo(1.0);
        assertThat(retries()).isLessThanOrEqualTo(2.0);
    }

    /**
     * 方法与引用都没配超时时，Triple 引用保持 Triple 调用端自己的缺省 3000 毫秒（{@code TripleInvoker#invokeUnary}）。
     */
    @Test
    void tripleReferenceWithoutTimeoutKeepsTriplesOwnDefault() {
        FakeProvider provider = new FakeProvider(provider(31001));

        cluster(RetryFixtures.consumerUrl(module, "retries", "0"), provider).invoke(RetryFixtures.invocation("write"));

        assertThat(provider.deadlinesSeen()).containsExactly(3000L);
    }

    /**
     * dubbo 协议的引用没配超时时，保持 Dubbo 的通用缺省 1000 毫秒。
     */
    @Test
    void dubboReferenceWithoutTimeoutKeepsDubbosDefault() {
        FakeProvider provider = new FakeProvider(provider(31001).setProtocol("dubbo"));

        cluster(RetryFixtures.consumerUrl(module, "retries", "0"), provider).invoke(RetryFixtures.invocation("write"));

        assertThat(provider.deadlinesSeen()).containsExactly(1000L);
    }

    /**
     * 这个调用自己的超时：不看上游剩多少；第一次算出后就记住——Triple 调用端每次尝试都把剩余时间写回调用对象的 {@code timeout}
     * 附件，第二次尝试再按附件算会得到上一次剩下的时间。
     */
    @Test
    void theOwnTimeoutIsTheReferencesAndStaysPutForTheWholeCall() {
        Invoker<Service> cluster = cluster(consumer("timeout", "1000"), new FakeProvider(provider(31001)));
        RpcInvocation invocation = RetryFixtures.invocation("read");
        RpcContext.getClientAttachment().setObjectAttachment(
                CommonConstants.TIME_COUNTDOWN_KEY, TimeoutCountDown.newCountDown(200, TimeUnit.MILLISECONDS));

        assertThat(DubboCalls.ownTimeoutMillis(cluster, invocation)).isEqualTo(1000);
        invocation.setAttachment(CommonConstants.TIMEOUT_KEY, "100");
        assertThat(DubboCalls.ownTimeoutMillis(cluster, invocation)).isEqualTo(1000);
        assertThat(DubboCalls.ownTimeoutMillis(cluster, RetryFixtures.invocation("read"))).as("新的调用重新算").isEqualTo(1000);
    }

    @Test
    void eachAttemptGetsTheRemainingTime() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true")).thenThrow(unavailableAfterSend());

        cluster(consumer("timeout", "3000"), provider).invoke(RetryFixtures.invocation("read"));

        List<Long> seen = provider.countdownsSeen();
        assertThat(seen).hasSize(2).doesNotContainNull();
        assertThat(seen.get(1)).as("第二次尝试只拿到剩下的时间").isLessThan(seen.get(0));
    }

    /**
     * 截止时间 150 毫秒：睡过第一次退避（100 毫秒起）后剩下不到 50 毫秒，不够第二次退避（160 毫秒起），不再睡，按截止时间放弃。
     * 要是等时间用完才停、退避前不比剩余时间，就会睡过截止时间、多重试一次。
     */
    @Test
    void backoffNeverOvershootsTheDeadline() {
        Invoker<Service> cluster = cluster(consumer("timeout", "150"), neverAvailable());

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(givenUpFor("deadline")).isEqualTo(1.0);
        assertThat(retries()).isLessThanOrEqualTo(1.0);
    }

    /**
     * 调用在另一线程里跑，等它睡进退避（线程处于 TIMED_WAITING、栈上有本过滤器）再中断，不靠定时去赌它睡没睡
     * （TESTING_SPEC「测试稳定性」）：按中断放弃，交回最后一次的失败，中断标记留在线程上。截止时间 3000 毫秒，不停的话会一直
     * 重试到截止时间、按截止时间放弃。
     */
    @Test
    void interruptDuringBackoffStopsAndKeepsTheFlag() throws InterruptedException {
        Invoker<Service> cluster = cluster(consumer("timeout", "3000"), neverAvailable());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean flagKept = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            try {
                cluster.invoke(RetryFixtures.invocation("write"));
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
            flagKept.set(Thread.currentThread().isInterrupted());
        }, "retry-backoff-caller");
        caller.start();
        await().atMost(5, TimeUnit.SECONDS).pollInterval(Duration.ofMillis(1)).until(() -> inBackoff(caller));

        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(caller.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOf(RpcException.class).hasStackTraceContaining("请求未发出");
        assertThat(flagKept).isTrue();
        assertThat(givenUpFor("interrupted")).isEqualTo(1.0);
        assertThat(givenUpFor("deadline")).isZero();
    }

    @Test
    void nothingLeaksIntoTheNextCallOnTheSameThread() {
        FakeProvider recovers = new FakeProvider(provider(31001, "read.idempotent", "true")).thenThrow(unavailableAfterSend());
        cluster(consumer(), recovers).invoke(RetryFixtures.invocation("read"));
        assertNoRetryAttachments();

        FakeProvider fails = new FakeProvider(provider(31002, "read.idempotent", "true"))
                .thenThrow(unavailableAfterSend(), unavailableAfterSend(), unavailableAfterSend());
        assertThatThrownBy(() -> cluster(consumer(), fails).invoke(RetryFixtures.invocation("read")))
                .isInstanceOf(RpcException.class);
        assertNoRetryAttachments();
    }

    private static void assertNoRetryAttachments() {
        assertThat(RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.RETRIES_KEY)).isNull();
        assertThat(RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY)).isNull();
    }

    /**
     * @return 调用线程是否正睡在本过滤器的退避里：限时等待，栈顶是 {@code Thread.sleep}，往下第一个不属于 {@link Thread} 的帧是本过滤器
     */
    private static boolean inBackoff(Thread caller) {
        if (caller.getState() != Thread.State.TIMED_WAITING) {
            return false;
        }
        StackTraceElement[] stack = caller.getStackTrace();
        int first = 0;
        while (first < stack.length && stack[first].getClassName().equals(Thread.class.getName())) {
            first++;
        }
        return first > 0 && first < stack.length
                && Arrays.stream(stack, 0, first).anyMatch(frame -> frame.getMethodName().startsWith("sleep"))
                && stack[first].getClassName().equals(ConsumerRetryClusterFilter.class.getName());
    }

    private double retries() {
        return meters.find(ConsumerRetryClusterFilter.RETRIES_METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double givenUpFor(String reason) {
        return meters.find(ConsumerRetryClusterFilter.GIVE_UPS_METRIC).tag("reason", reason).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    private FakeProvider neverAvailable() {
        return new FakeProvider(provider(31001)).availableAfter(Duration.ofHours(1));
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

    @SafeVarargs
    private Invoker<Service> cluster(URL consumer, Invoker<Service>... providers) {
        return RetryFixtures.cluster(application, consumer, providers);
    }
}
