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
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.RpcException;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.kellen.config.dubbo.RetryFixtures.elapsedMillis;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 连接下的提供方并发上限：提供方与调用端都在本进程，调用端经 {@link InterruptingTcpProxy}（只转发）连到提供方。
 * 提供方上限 32（{@code enforce}），由 Dubbo 创建的提供方过滤器实例接上本用例的 {@link FleetResilience}；调用端没接熔断与并发上限，
 * 统一重试照常工作。
 */
class ProviderLimitTripleIntegrationTest {

    private static final int LIMIT = 32;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
            new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), LIMIT, Map.of()), meters);

    private final HoldingProvider provider = new HoldingProvider();

    private FrameworkModel framework;

    private ModuleModel module;

    private ServiceConfig<RetryProbeService> service;

    private ReferenceConfig<RetryProbeService> reference;

    private InterruptingTcpProxy proxy;

    @BeforeEach
    void exportBehindTheProxy() throws Exception {
        framework = new FrameworkModel();
        ApplicationModel application = framework.defaultApplication();
        // 只测 Triple RPC：不经 Spring 启动的 Dubbo 拿不到 Spring 上下文，Triple 的 Spring REST 适配器会导出失败。
        application.modelEnvironment().updateAppConfigMap(Map.of("dubbo.protocol.triple.rest.enabled", "false"));
        ApplicationConfig applicationConfig = new ApplicationConfig("provider-limit-test");
        applicationConfig.setQosEnable(false);
        applicationConfig.setShutwait("100");
        application.getApplicationConfigManager().setApplication(applicationConfig);
        module = application.newModule();
        ((ProviderLimitFilter) module.getExtensionLoader(Filter.class).getExtension("kellenProviderLimit"))
                .setFleetResilience(resilience);

        service = new ServiceConfig<>(module);
        service.setInterface(RetryProbeService.class);
        service.setRef(provider);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        ProtocolConfig protocol = new ProtocolConfig("tri", -1);
        protocol.setHost(InetAddress.getLoopbackAddress().getHostAddress());
        service.setProtocol(protocol);
        service.export();

        // Dubbo 连本机回环地址时会换成本机地址（NetUtils#filterLocalHost），代理就监听那个地址。
        proxy = InterruptingTcpProxy.start(InetAddress.getByName(NetUtils.getLocalHost()),
                service.getExportedUrls().get(0).getPort());
    }

    @AfterEach
    void stopDubboAndProxy() throws Exception {
        provider.release.countDown();
        resilience.apply(ResilienceSettings.DISABLED);
        if (reference != null) {
            reference.destroy();
        }
        service.unexport();
        proxy.close();
        framework.destroy();
    }

    /**
     * 32 个调用停在提供方方法里时，第 33 个 100 毫秒内收到“过载”，提供方方法没有执行它；{@code read} 是幂等方法，统一重试也没有重发
     * （拒绝只计 1 次）。放开后 32 个调用都照常返回：拒绝走的是同一条连接，拒绝的异常序列化不了时 Dubbo 3.3.7 可能断开整条连接，
     * 这 32 个会一起失败。最后名额全部归还，新调用照常成功。
     */
    @Test
    void theThirtyThirdCallerIsRefusedOnceAndQuickly() throws Exception {
        RetryProbeService probe = reference();
        assertThat(probe.read("warm")).isEqualTo("read:warm");
        ExecutorService callers = Executors.newFixedThreadPool(LIMIT);
        try {
            List<Future<String>> held = new ArrayList<>();
            for (int i = 0; i < LIMIT; i++) {
                held.add(callers.submit(() -> probe.read("hold")));
            }
            assertThat(provider.entered.await(5, TimeUnit.SECONDS)).as("32 个调用都已进入提供方方法").isTrue();
            assertThat(active()).isEqualTo(LIMIT);

            long started = System.nanoTime();
            assertThatThrownBy(() -> probe.read("33rd")).satisfies(failure -> assertThat(categoryOf(failure))
                    .isEqualTo(DubboFailureCategory.OVERLOADED));
            assertThat(elapsedMillis(started)).isLessThan(100);
            assertThat(rejections()).isEqualTo(1);
            assertThat(provider.calls("33rd")).isZero();

            provider.release.countDown();
            for (Future<String> call : held) {
                assertThat(call.get(5, TimeUnit.SECONDS)).isEqualTo("read:hold");
            }
        } finally {
            callers.shutdownNow();
        }
        assertThat(active()).isZero();
        assertThat(probe.read("again")).isEqualTo("read:again");
        assertThat(rejections()).isEqualTo(1);
    }

    /** 直连提供方（经代理）的引用：{@code read} 声明幂等，超时 5 秒。 */
    private RetryProbeService reference() {
        reference = new ReferenceConfig<>(module);
        reference.setInterface(RetryProbeService.class);
        reference.setUrl("tri://" + NetUtils.getLocalHost() + ":" + proxy.port() + "/" + RetryProbeService.class.getName());
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        reference.setTimeout(5000);
        MethodConfig read = new MethodConfig();
        read.setName("read");
        read.setParameters(Map.of(DubboRetryPolicy.IDEMPOTENT_KEY, "true"));
        reference.setMethods(List.of(read));
        return reference.get();
    }

    private static DubboFailureCategory categoryOf(Throwable failure) {
        assertThat(failure).isInstanceOf(RpcException.class);
        return DubboFailureClassifier.classify((RpcException) failure, false, false);
    }

    private double active() {
        return meters.get("fleet.resilience.requests.active").gauge().value();
    }

    private double rejections() {
        Counter counter = meters.find("fleet.resilience.rejections")
                .tags("target", "provider", "lane", "all", "reason", "provider_limit").counter();
        return counter == null ? 0 : counter.count();
    }

    /** 测试提供方：key 为 {@code hold} 的调用停在方法里，直到 {@link #release} 放行；按 key 记执行次数。 */
    private static final class HoldingProvider implements RetryProbeService {

        private final CountDownLatch entered = new CountDownLatch(LIMIT);

        private final CountDownLatch release = new CountDownLatch(1);

        private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

        @Override
        public String read(String key) {
            return handle("read", key);
        }

        @Override
        public String write(String key) {
            return handle("write", key);
        }

        @Override
        public CompletableFuture<String> readAsync(String key) {
            return CompletableFuture.completedFuture(handle("readAsync", key));
        }

        private int calls(String key) {
            AtomicInteger count = calls.get(key);
            return count == null ? 0 : count.get();
        }

        private String handle(String method, String key) {
            calls.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
            if ("hold".equals(key)) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("10 秒内没有放行");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待放行时被中断", interrupted);
                }
            }
            return method + ":" + key;
        }
    }
}
