package com.kellen.config.dubbo;

import com.kellen.config.dubbo.RetryFixtures.FakeProvider;
import com.kellen.config.dubbo.RetryFixtures.Service;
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
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.kellen.config.dubbo.RetryFixtures.elapsedMillis;
import static com.kellen.config.dubbo.RetryFixtures.unavailableAfterSend;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 集群层过滤器守住这次调用的超时：每次尝试拿到剩余时间，退避不睡过截止时间，上游带来的更短倒计时优先；
 * 等待时被中断立即停下；调用结束后不在线程上留下重试用的附件。
 */
class ConsumerRetryClusterFilterDeadlineTest {

    private FrameworkModel framework;

    private ApplicationModel application;

    private ModuleModel module;

    @BeforeEach
    void newModel() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        module = application.getDefaultModule();
    }

    @AfterEach
    void destroyModel() {
        Thread.interrupted();
        RpcContext.removeContext();
        framework.destroy();
    }

    @Test
    void deadlineBoundsTheTotalTime() {
        Invoker<Service> cluster = cluster(consumer("timeout", "300"), neverAvailable());
        long start = System.nanoTime();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(elapsedMillis(start)).isBetween(100L, 600L);
    }

    @Test
    void upstreamCountdownBoundsTheDeadline() {
        Invoker<Service> cluster = cluster(consumer("timeout", "3000"), neverAvailable());
        // ConsumerContextFilter 会把上游请求带来的倒计时从服务端附件带进客户端附件。
        RpcContext.getServerAttachment().setObjectAttachment(
                CommonConstants.TIME_COUNTDOWN_KEY, TimeoutCountDown.newCountDown(200, TimeUnit.MILLISECONDS));
        long start = System.nanoTime();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(elapsedMillis(start)).isBetween(100L, 500L);
    }

    /**
     * 上游剩余时间比引用自己的超时长时，不延长自己的超时：截止时间取两者较小。
     */
    @Test
    void upstreamCountdownLongerThanOwnTimeoutDoesNotExtendIt() {
        Invoker<Service> cluster = cluster(consumer("timeout", "300"), neverAvailable());
        RpcContext.getServerAttachment().setObjectAttachment(
                CommonConstants.TIME_COUNTDOWN_KEY, TimeoutCountDown.newCountDown(2000, TimeUnit.MILLISECONDS));
        long start = System.nanoTime();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(elapsedMillis(start)).isBetween(100L, 600L);
    }

    /**
     * 方法与引用都没配超时时，Triple 引用保持 Triple 调用端自己的缺省 3000 毫秒（{@code TripleInvoker#invokeUnary}）。
     */
    @Test
    void tripleReferenceWithoutTimeoutKeepsTriplesOwnDefault() {
        FakeProvider provider = new FakeProvider(provider(31001));

        cluster(RetryFixtures.consumerUrl(module, "retries", "0"), provider).invoke(RetryFixtures.invocation("write"));

        assertThat(provider.countdownsSeen()).singleElement()
                .satisfies(remaining -> assertThat(remaining).isBetween(2001L, 3000L));
    }

    /**
     * dubbo 协议的引用没配超时时，保持 Dubbo 的通用缺省 1000 毫秒。
     */
    @Test
    void dubboReferenceWithoutTimeoutKeepsDubbosDefault() {
        FakeProvider provider = new FakeProvider(provider(31001).setProtocol("dubbo"));

        cluster(RetryFixtures.consumerUrl(module, "retries", "0"), provider).invoke(RetryFixtures.invocation("write"));

        assertThat(provider.countdownsSeen()).singleElement()
                .satisfies(remaining -> assertThat(remaining).isBetween(1L, 1000L));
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
        assertThat(seen).allSatisfy(remaining -> assertThat(remaining).isBetween(1L, 2999L));
        assertThat(seen.get(1)).isLessThan(seen.get(0));
    }

    @Test
    void backoffNeverOvershootsTheDeadline() {
        Invoker<Service> cluster = cluster(consumer("timeout", "150"), neverAvailable());
        long start = System.nanoTime();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThat(elapsedMillis(start)).isBetween(100L, 250L);
    }

    @Test
    void interruptDuringBackoffStopsAndKeepsTheFlag() {
        Invoker<Service> cluster = cluster(consumer("timeout", "3000"), neverAvailable());
        Thread caller = Thread.currentThread();
        ScheduledExecutorService interrupter = Executors.newSingleThreadScheduledExecutor();
        try {
            long start = System.nanoTime();
            interrupter.schedule(caller::interrupt, 50, TimeUnit.MILLISECONDS);

            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write")))
                    .isInstanceOf(RpcException.class)
                    .hasStackTraceContaining("请求未发出");
            long elapsed = elapsedMillis(start);

            assertThat(Thread.interrupted()).isTrue();
            assertThat(elapsed).isBetween(50L, 400L);
        } finally {
            interrupter.shutdownNow();
        }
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
