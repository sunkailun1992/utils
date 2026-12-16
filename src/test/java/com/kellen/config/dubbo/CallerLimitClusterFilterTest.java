package com.kellen.config.dubbo;

import com.kellen.config.dubbo.RetryFixtures.FakeProvider;
import com.kellen.config.dubbo.RetryFixtures.Service;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.kellen.config.dubbo.RetryFixtures.elapsedMillis;
import static com.kellen.config.dubbo.RetryFixtures.unavailableAfterSend;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 调用方并发上限（设计稿“调用方并发上限”）：对一个接口、一个泳道同时在途的同步调用满了，新调用不排队，立刻收到“过载”
 * （{@code RESOURCE_EXHAUSTED}），重试层不再重试，提供方收不到它。名额在调用结束时还回去，不管调用是成功、结果里带回失败、
 * 还是抛出异常。
 */
class CallerLimitClusterFilterTest {

    private static final String INTERFACE = RetryFixtures.INTERFACE;

    /** 等占名额的调用都进到提供方、以及放开后等它们结束的最长时间；正常几毫秒就到。 */
    private static final long WAIT_SECONDS = 10;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private FrameworkModel framework;

    private ApplicationModel application;

    private ModuleModel module;

    private FleetResilience resilience;

    @BeforeEach
    void newModel() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        module = application.getDefaultModule();
    }

    @AfterEach
    void destroyModel() {
        if (resilience != null) {
            resilience.apply(ResilienceSettings.DISABLED);
        }
        RpcContext.removeContext();
        framework.destroy();
    }

    /**
     * 50 个调用卡在提供方里占住名额，第 51、52 个立刻被拒。第 51 个顺带加载被拒路径上的类，计时看第 52 个：
     * 退避（至少 100 毫秒）一次都没睡、也没等提供方，50 毫秒内就回来。
     */
    @Test
    void theFiftyFirstCallIsToldNotToRetry() throws Exception {
        int limit = 50;
        CountDownLatch inside = new CountDownLatch(limit);
        CountDownLatch release = new CountDownLatch(1);
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"));
        for (int i = 0; i < limit; i++) {
            provider.thenReturn(invocation -> {
                inside.countDown();
                awaitQuietly(release);
                return AsyncRpcResult.newDefaultAsyncResult("held", invocation);
            });
        }
        Invoker<Service> cluster = wired(limit, provider);
        ExecutorService callers = Executors.newFixedThreadPool(limit);
        try {
            List<Future<Result>> held = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                held.add(callers.submit(() -> cluster.invoke(RetryFixtures.invocation("read"))));
            }
            assertThat(inside.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read"))).satisfies(this::isOverloaded);
            long started = System.nanoTime();
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read"))).satisfies(this::isOverloaded);
            assertThat(elapsedMillis(started)).isLessThan(50);

            assertThat(provider.calls()).isEqualTo(limit);
            assertThat(rejections()).isEqualTo(2);
            release.countDown();
            for (Future<Result> call : held) {
                assertThat(call.get(WAIT_SECONDS, TimeUnit.SECONDS).getValue()).isEqualTo("held");
            }
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
        assertThat(cluster.invoke(RetryFixtures.invocation("read")).getValue()).isEqualTo("ok:read");
    }

    /** 上限 1：成功、结果里带回失败、抛出 {@link RpcException}、抛出别的异常、业务异常之后，下一个调用都还能进来。 */
    @Test
    void theSlotIsReturnedAfterSuccessFailureAndThrow() {
        FakeProvider provider = new FakeProvider(provider(31001))
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult("first", invocation))
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(TriRpcStatus.CANCELLED.asException(), invocation))
                .thenThrow(unavailableAfterSend())
                .thenReturn(invocation -> {
                    throw new IllegalStateException("not an RpcException");
                })
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(new IllegalArgumentException("biz"), invocation));
        Invoker<Service> cluster = wired(1, provider);

        assertThat(cluster.invoke(RetryFixtures.invocation("write")).getValue()).isEqualTo("first");
        Result cancelled = cluster.invoke(RetryFixtures.invocation("write"));
        assertThatThrownBy(cancelled::recreate).isInstanceOf(RpcException.class).hasRootCauseInstanceOf(StatusRpcException.class);
        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(cluster.invoke(RetryFixtures.invocation("write")).getException()).isInstanceOf(IllegalArgumentException.class);
        assertThat(cluster.invoke(RetryFixtures.invocation("write")).getValue()).isEqualTo("ok:write");

        assertThat(provider.calls()).isEqualTo(6);
        assertThat(rejections()).isZero();
    }

    private void isOverloaded(Throwable failure) {
        assertThat(failure).isInstanceOfSatisfying(StatusRpcException.class,
                status -> assertThat(status.getStatus().code).isEqualTo(TriRpcStatus.Code.RESOURCE_EXHAUSTED));
        assertThat(DubboFailureClassifier.classify((RpcException) failure, false, false)).isEqualTo(DubboFailureCategory.OVERLOADED);
    }

    @SafeVarargs
    private Invoker<Service> wired(int maxConcurrentCalls, Invoker<Service>... providers) {
        Duration staysOpen = Duration.ofSeconds(10);
        resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 50f, staysOpen, maxConcurrentCalls), 32, Map.of()), meters);
        RetryFixtures.useResilience(module, resilience);
        return RetryFixtures.cluster(application, consumer(), providers);
    }

    private double rejections() {
        Counter counter = meters.find("fleet.resilience.rejections")
                .tags("target", INTERFACE, "lane", "stable", "reason", "caller_limit").counter();
        return counter == null ? 0 : counter.count();
    }

    private URL consumer() {
        return RetryFixtures.consumerUrl(module, "timeout", "3000", "retries", "0");
    }

    private URL provider(int port, String... keyValues) {
        return RetryFixtures.providerUrl(module, port, keyValues);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("用例没有放开占名额的调用");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
