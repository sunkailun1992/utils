package com.kellen.config.dubbo;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MethodConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.kellen.config.dubbo.RetryFixtures.elapsedMillis;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 连接下的两层重试：提供方与调用端都在本进程，调用端经 {@link InterruptingTcpProxy} 连到提供方。
 *
 * <p>引用不改 Dubbo 默认的 {@code retries}（失败转移再试 2 次），由集群层过滤器在每次尝试里设为 0；{@code read} 在引用上
 * 声明幂等，{@code write} 不声明。“转发请求后复位”由提供方在执行方法时调用代理的 {@link InterruptingTcpProxy#resetAll()}：
 * 请求已到提供方、响应还没写出。每个用例新建、结束即销毁 {@link FrameworkModel}。</p>
 *
 * <p>“不等”“等到截止时间”看重试与放弃重试的计数，不卡墙钟上限（TESTING_SPEC「测试稳定性」）。</p>
 */
class ConsumerRetryTripleIntegrationTest {

    private final RetryProbeProvider provider = new RetryProbeProvider();

    private final List<ReferenceConfig<RetryProbeService>> references = new ArrayList<>();

    private FrameworkModel framework;

    private ApplicationModel application;

    private ServiceConfig<RetryProbeService> service;

    private InterruptingTcpProxy proxy;

    private ReferenceConfig<RetryProbeService> reference;

    private RetryProbeService probe;

    @BeforeEach
    void connectThroughTheProxy() throws Exception {
        framework = new FrameworkModel();
        application = framework.defaultApplication();
        // 只测 Triple RPC：不经 Spring 启动的 Dubbo 拿不到 Spring 上下文，Triple 的 Spring REST 适配器会导出失败
        // （同 FleetSecurityContextDroppedConnectionTest）。
        application.modelEnvironment().updateAppConfigMap(Map.of("dubbo.protocol.triple.rest.enabled", "false"));
        ApplicationConfig applicationConfig = new ApplicationConfig("retry-triple-test");
        applicationConfig.setQosEnable(false);
        applicationConfig.setShutwait("100");
        application.getApplicationConfigManager().setApplication(applicationConfig);
        ModuleModel module = application.newModule();

        service = new ServiceConfig<>(module);
        service.setInterface(RetryProbeService.class);
        service.setRef(provider);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        ProtocolConfig protocol = new ProtocolConfig("tri", RetryFixtures.freeLoopbackPort());
        protocol.setHost(InetAddress.getLoopbackAddress().getHostAddress());
        service.setProtocol(protocol);
        service.export();

        // Dubbo 连本机回环地址时会换成本机地址（NetUtils#filterLocalHost），代理就监听那个地址。
        proxy = InterruptingTcpProxy.start(InetAddress.getByName(NetUtils.getLocalHost()),
                service.getExportedUrls().get(0).getPort());
        reference = reference(module, 3000);
        probe = reference.get();

        assertThat(probe.write("warm")).isEqualTo("write:warm");
        assertThat(proxy.acceptedConnections()).isEqualTo(1);
    }

    @AfterEach
    void stopDubboAndProxy() throws Exception {
        references.forEach(ReferenceConfig::destroy);
        service.unexport();
        proxy.close();
        framework.destroy();
    }

    @Test
    void undeclaredCallRightAfterAResetWaitsForTheReconnect() {
        Invoker<?> connection = connectionInvoker();
        proxy.resetAll();
        awaitUntil(() -> !connection.isAvailable(), Duration.ofSeconds(2));

        assertThat(probe.write("a")).isEqualTo("write:a");
        assertThat(proxy.acceptedConnections()).isEqualTo(2);
        assertThat(provider.calls("write")).isEqualTo(2);
    }

    @Test
    void callWhileTheProviderIsOutOfTheAvailableListWaitsForTheRecheck() {
        proxy.resetAll();
        // 经目录问可用性，与请求选路一样会把不可用的提供方移出可用列表。
        awaitUntil(() -> !reference.getInvoker().isAvailable(), Duration.ofSeconds(2));

        assertThat(probe.write("a")).isEqualTo("write:a");
        assertThat(proxy.acceptedConnections()).isEqualTo(2);
        assertThat(provider.calls("write")).isEqualTo(2);
    }

    @Test
    void idempotentCallResetAfterTheRequestIsRetried() {
        provider.onNextCall(proxy::resetAll);

        assertThat(probe.read("a")).isEqualTo("read:a");
        assertThat(provider.calls("read")).isEqualTo(2);
    }

    @Test
    void undeclaredCallResetAfterTheRequestFailsOnce() {
        provider.onNextCall(proxy::resetAll);

        assertThatThrownBy(() -> probe.write("a")).isInstanceOf(RpcException.class);
        assertThat(provider.calls("write")).as("预热 1 次加这次 1 次").isEqualTo(2);
    }

    /**
     * 超时不重试。超时在调用方有两种表现（见 {@link #deadlineExceeded(RpcException)}），都算超时；放弃重试的计数为零，
     * 说明这次失败被判为不可重试，而不是判成可重试、因截止时间用完才停。
     */
    @Test
    void timeoutIsNotRetried() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        Metrics.addRegistry(meters);
        try {
            RetryProbeService shortTimeout = reference(application.newModule(), 500).get();

            assertThatThrownBy(() -> shortTimeout.read("slow")).isInstanceOfSatisfying(RpcException.class,
                    failure -> assertThat(deadlineExceeded(failure)).as("应为超时，实际：%s", failure).isTrue());
            assertThat(provider.calls("read")).isEqualTo(1);
            assertThat(readCount(meters, ConsumerRetryClusterFilter.GIVE_UPS_METRIC)).as("不经过放弃重试").isZero();
            assertThat(readCount(meters, ConsumerRetryClusterFilter.RETRIES_METRIC)).isZero();
        } finally {
            Metrics.removeRegistry(meters);
            meters.close();
        }
    }

    /** 方法抛出的业务异常不重试；调用方收到的是提供方出口整形后那句固定的话（{@link ProviderExceptionFilter}）。 */
    @Test
    void businessExceptionIsNotRetried() {
        assertThatThrownBy(() -> probe.read("boom")).isExactlyInstanceOf(RuntimeException.class)
                .hasMessage("Internal error processing RetryProbeService#read");
        assertThat(provider.calls("read")).isEqualTo(1);
    }

    /**
     * 异步调用不进重试：连接断开时立即失败。要是等了重连，就会在重连后重试并成功；5 秒只是防挂住的总时限。
     */
    @Test
    void asyncCallFailsWithoutWaitingForTheReconnect() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        Metrics.addRegistry(meters);
        try {
            Invoker<?> connection = connectionInvoker();
            proxy.resetAll();
            awaitUntil(() -> !connection.isAvailable(), Duration.ofSeconds(2));

            CompletableFuture<String> future = probe.readAsync("a");

            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(RpcException.class);
            assertThat(readCount(meters, ConsumerRetryClusterFilter.RETRIES_METRIC)).as("不重试，也就没等重连").isZero();
            assertThat(provider.calls("read")).as("请求没发出").isZero();
        } finally {
            Metrics.removeRegistry(meters);
            meters.close();
        }
    }

    /**
     * 提供方一直连不上：按截止时间放弃，1000 毫秒内最多重试三次（退避依次 100、160、320、640 毫秒起，前四次之和超过 1000）。
     * 最早也要过约 520 毫秒才放弃：剩下的时间不超过这次退避才放弃，前三次退避最长 120、240、480 毫秒，睡满三次也已过 580 毫秒。
     * 这是下限，由退避本身保证，与机器快慢无关。
     */
    @Test
    void providerGoneForGoodFailsAtTheDeadline() throws Exception {
        RetryProbeService shortTimeout = reference(application.newModule(), 1000).get();
        assertThat(shortTimeout.write("warm")).isEqualTo("write:warm");
        Invoker<?> connection = connectionInvoker();
        proxy.close();
        awaitUntil(() -> !connection.isAvailable(), Duration.ofSeconds(2));
        // 预热之后才开始计数：预热时连接要是还没就绪，它自己的重试不算在下面的上限里。
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        Metrics.addRegistry(meters);
        try {
            long start = System.nanoTime();

            assertThatThrownBy(() -> shortTimeout.write("a")).isInstanceOf(RpcException.class);
            long elapsed = elapsedMillis(start);

            assertThat(count(meters, ConsumerRetryClusterFilter.GIVE_UPS_METRIC, "write", "reason", "deadline")).isEqualTo(1.0);
            assertThat(count(meters, ConsumerRetryClusterFilter.RETRIES_METRIC, "write")).isLessThanOrEqualTo(3.0);
            assertThat(elapsed).as("截止时间之前不放弃").isGreaterThanOrEqualTo(500L);
        } finally {
            Metrics.removeRegistry(meters);
            meters.close();
        }
    }

    /**
     * Dubbo 3.3.7 的同步 Triple 调用超时，调用方看到哪种异常取决于两个几乎等长的计时器谁先到期：
     * 同步等待（{@code AbstractInvoker#waitForResultIfSync}）先到期，抛 {@link RpcException#isTimeout() 超时}；
     * 截止时间计时器（{@code DeadlineFuture#notifyTimeout}）先到期，带 {@code DEADLINE_EXCEEDED} 的结果正常完成，
     * 代理层取值时（{@code AsyncRpcResult#getAppResponse}）包成错误码 0 的 {@link RpcException}，原因链上是
     * {@link StatusRpcException}。懒连接的第一次调用要先建连，同步等待开始得晚，后一种更容易出现。
     *
     * @param failure 调用方拿到的异常
     * @return 是否为这两种超时之一
     */
    private static boolean deadlineExceeded(RpcException failure) {
        if (failure.isTimeout()) {
            return true;
        }
        for (Throwable current = failure; current != null; current = current.getCause() == current ? null : current.getCause()) {
            if (current instanceof StatusRpcException status && status.getStatus().code == TriRpcStatus.Code.DEADLINE_EXCEEDED) {
                return true;
            }
        }
        return false;
    }

    private static double readCount(SimpleMeterRegistry meters, String metric) {
        return count(meters, metric, "read");
    }

    private static double count(SimpleMeterRegistry meters, String metric, String method, String... tagKeyValues) {
        return meters.find(metric).tag("method", method).tags(tagKeyValues).counters().stream().mapToDouble(Counter::count).sum();
    }

    private ReferenceConfig<RetryProbeService> reference(ModuleModel module, int timeoutMillis) {
        ReferenceConfig<RetryProbeService> created = new ReferenceConfig<>(module);
        created.setInterface(RetryProbeService.class);
        created.setUrl("tri://" + NetUtils.getLocalHost() + ":" + proxy.port() + "/" + RetryProbeService.class.getName());
        created.setScope("remote");
        created.setCheck(false);
        created.setLazy(true);
        created.setTimeout(timeoutMillis);
        MethodConfig read = new MethodConfig();
        read.setName("read");
        read.setParameters(Map.of(DubboRetryPolicy.IDEMPOTENT_KEY, "true"));
        created.setMethods(List.of(read));
        references.add(created);
        return created;
    }

    /**
     * @return 主引用目录里唯一的 Triple 调用端（问它的可用性不经目录，没有副作用）
     */
    private Invoker<?> connectionInvoker() {
        assertThat(reference.getInvoker()).isInstanceOf(ClusterInvoker.class);
        List<? extends Invoker<?>> invokers = ((ClusterInvoker<?>) reference.getInvoker()).getDirectory().getAllInvokers();
        assertThat(invokers).hasSize(1);
        return invokers.get(0);
    }

    private static void awaitUntil(BooleanSupplier condition, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("等待条件成立超时").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }
}
