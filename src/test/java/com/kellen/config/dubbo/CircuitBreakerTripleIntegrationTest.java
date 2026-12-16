package com.kellen.config.dubbo;

import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import io.micrometer.core.instrument.Counter;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.kellen.config.dubbo.RetryFixtures.elapsedMillis;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 连接下的熔断：提供方与调用端都在本进程，调用端经 {@link InterruptingTcpProxy} 连到提供方，代理模拟提供方卡死与重启。
 *
 * <p>熔断按 {@code enforce}、计数窗口 10 次、至少 5 次、失败率 50%、打开 1 秒配置。预热调用（建连接）在接上熔断之前做，
 * 不进统计窗口。每个用例新建、结束即销毁 {@link FrameworkModel}。</p>
 */
class CircuitBreakerTripleIntegrationTest {

    private static final String INTERFACE = RetryProbeService.class.getName();

    private static final Duration OPEN_FOR = Duration.ofSeconds(1);

    private final RetryProbeProvider provider = new RetryProbeProvider();

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
            new Limits(WindowType.COUNT, 10, 5, 50f, OPEN_FOR, 50), 32, Map.of()), meters);

    private final List<ReferenceConfig<RetryProbeService>> references = new ArrayList<>();

    private FrameworkModel framework;

    private ModuleModel module;

    private ServiceConfig<RetryProbeService> service;

    private InterruptingTcpProxy proxy;

    @BeforeEach
    void exportBehindTheProxy() throws Exception {
        framework = new FrameworkModel();
        ApplicationModel application = framework.defaultApplication();
        // 只测 Triple RPC：不经 Spring 启动的 Dubbo 拿不到 Spring 上下文，Triple 的 Spring REST 适配器会导出失败。
        application.modelEnvironment().updateAppConfigMap(Map.of("dubbo.protocol.triple.rest.enabled", "false"));
        ApplicationConfig applicationConfig = new ApplicationConfig("breaker-triple-test");
        applicationConfig.setQosEnable(false);
        applicationConfig.setShutwait("100");
        application.getApplicationConfigManager().setApplication(applicationConfig);
        module = application.newModule();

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
    }

    @AfterEach
    void stopDubboAndProxy() throws Exception {
        resilience.apply(ResilienceSettings.DISABLED);
        references.forEach(ReferenceConfig::destroy);
        service.unexport();
        proxy.close();
        framework.destroy();
    }

    /**
     * 提供方卡死（连接还在、不回话）：5 次调用各等满 300 毫秒的超时后打开，第 6 次就地被拒（过载），没有再等超时：卡死的提供方
     * 回不了过载，过载只能是熔断就地给的，拒绝也只计一次（设计稿“50 毫秒内失败”，不按墙钟计时）；
     * 提供方恢复后不用人管，打开 1 秒一到转成试探，下一次调用成功，熔断关闭。
     */
    @Test
    void aFrozenProviderFailsFastAndRecoversByItself() {
        RetryProbeService probe = warmedUp(300);
        proxy.pause();

        for (int i = 0; i < 5; i++) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> probe.write("frozen")).isInstanceOf(RpcException.class);
            assertThat(elapsedMillis(started)).as("第 %d 次应等满超时", i + 1).isGreaterThanOrEqualTo(250);
        }
        assertThat(transitions("open")).isEqualTo(1);

        assertThatThrownBy(() -> probe.write("rejected")).isInstanceOfSatisfying(StatusRpcException.class,
                failure -> assertThat(failure.getStatus().code).isEqualTo(TriRpcStatus.Code.RESOURCE_EXHAUSTED));
        assertThat(rejections()).isEqualTo(1);
        assertThat(calls("failed")).as("被拒的这次不计").isEqualTo(5);

        proxy.resume();
        awaitUntil(() -> transitions("half_open") == 1, OPEN_FOR.plusSeconds(4));
        assertThat(probe.write("back")).isEqualTo("write:back");
        assertThat(transitions("closed")).isEqualTo(1);
    }

    /**
     * 提供方重启（连接断开、端口拒绝连接，再重新监听），端口在 Dubbo 第一次重连（断线 1 秒后）之前回来：重启期间发起的调用
     * （超时 5 秒）一直没发出去，由重试层等到重连后成功；没发出去的尝试不计，熔断不打开（反目标：几秒的重启不判失败）。
     *
     * <p>调用的第一次尝试碰上断开的连接、提供方被移出可用列表之后才重新监听，确认调用是在重启期间发起、一直等着的。</p>
     */
    @Test
    void aRestartBackBeforeTheFirstReconnectIsWaitedOut() throws Exception {
        RetryProbeService probe = warmedUp(5000);
        ClusterInvoker<?> cluster = clusterInvoker();
        Invoker<?> connection = connectionInvoker();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            proxy.refuse();
            awaitUntil(() -> !connection.isAvailable(), Duration.ofSeconds(2));
            Future<String> during = caller.submit(() -> probe.write("during"));
            awaitUntil(() -> DubboCalls.awaitingRecheck(cluster), Duration.ofSeconds(2));
            proxy.accept();

            assertThat(during.get(5, TimeUnit.SECONDS)).isEqualTo("write:during");
        } finally {
            caller.shutdownNow();
        }
        assertThat(proxy.acceptedConnections()).isEqualTo(2);
        assertThat(transitions("open")).isZero();
        assertThat(calls("failed")).isZero();
        assertThat(calls("successful")).isEqualTo(1);
    }

    /**
     * 提供方重启 2 秒，端口在 Dubbo 第一次重连时还没回来：Dubbo 3.3.7 下一次重连要等重连间隔（60 秒与心跳间隔取大），
     * 2 秒后端口回来也连不上。期间发起的调用（超时 5 秒）一直没发出去，到截止时间失败；整个调用等过了自己超时的一半，
     * 由重试层记 1 次失败，熔断不打开。
     */
    @Test
    void aTwoSecondRestartOutlastsTheCallWithoutOpening() throws Exception {
        RetryProbeService probe = warmedUp(5000);
        Invoker<?> connection = connectionInvoker();
        ScheduledExecutorService restart = Executors.newSingleThreadScheduledExecutor();
        try {
            proxy.refuse();
            ScheduledFuture<?> backUp = restart.schedule(() -> {
                proxy.accept();
                return null;
            }, 2, TimeUnit.SECONDS);
            awaitUntil(() -> !connection.isAvailable(), Duration.ofSeconds(2));
            long started = System.nanoTime();

            assertThatThrownBy(() -> probe.write("during")).isInstanceOfSatisfying(RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER));

            assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(2500);
            backUp.get(1, TimeUnit.SECONDS);
        } finally {
            restart.shutdownNow();
        }
        assertThat(proxy.acceptedConnections()).isEqualTo(1);
        assertThat(calls("failed")).isEqualTo(1);
        assertThat(calls("successful")).isZero();
        assertThat(transitions("open")).isZero();
    }

    /** 建引用、预热（建连接），再接上熔断：预热不进统计窗口。 */
    private RetryProbeService warmedUp(int timeoutMillis) {
        ReferenceConfig<RetryProbeService> reference = new ReferenceConfig<>(module);
        reference.setInterface(RetryProbeService.class);
        reference.setUrl("tri://" + NetUtils.getLocalHost() + ":" + proxy.port() + "/" + INTERFACE);
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        reference.setTimeout(timeoutMillis);
        MethodConfig read = new MethodConfig();
        read.setName("read");
        read.setParameters(Map.of(DubboRetryPolicy.IDEMPOTENT_KEY, "true"));
        reference.setMethods(List.of(read));
        references.add(reference);
        RetryProbeService probe = reference.get();
        assertThat(probe.write("warm")).isEqualTo("write:warm");
        assertThat(proxy.acceptedConnections()).isEqualTo(1);
        RetryFixtures.useResilience(module, resilience);
        return probe;
    }

    /**
     * @return 引用的集群调用端（问目录状态不经调用链，没有副作用）
     */
    private ClusterInvoker<?> clusterInvoker() {
        Invoker<?> invoker = references.getFirst().getInvoker();
        assertThat(invoker).isInstanceOf(ClusterInvoker.class);
        return (ClusterInvoker<?>) invoker;
    }

    /**
     * @return 引用目录里唯一的 Triple 调用端（它的可用性只看连接是否连着，不触发重连，没有副作用）
     */
    private Invoker<?> connectionInvoker() {
        List<? extends Invoker<?>> invokers = clusterInvoker().getDirectory().getAllInvokers();
        assertThat(invokers).hasSize(1);
        return invokers.get(0);
    }

    private double transitions(String state) {
        Counter counter = meters.find("fleet.resilience.transitions").tags("target", INTERFACE, "lane", "stable", "state", state)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private double rejections() {
        Counter counter = meters.find("fleet.resilience.rejections").tags("target", INTERFACE, "lane", "stable", "reason", "breaker")
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private double calls(String kind) {
        var timer = meters.find("resilience4j.circuitbreaker.calls").tags("target", INTERFACE, "lane", "stable", "kind", kind)
                .timer();
        return timer == null ? 0 : timer.count();
    }

    private static void awaitUntil(BooleanSupplier condition, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("等待条件成立超时").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }
}
