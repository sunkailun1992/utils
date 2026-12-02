package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.DubboContextPropagationFilter;
import com.kellen.config.dubbo.InterruptingTcpProxy;
import com.kellen.config.dubbo.RetryProbeProvider;
import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.TrafficGovernanceProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.SERVICE;
import static com.kellen.config.dubbo.tls.TlsDubboHarness.address;
import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 设计测试第一期第 6 条：统一重试与灰度路由在 TLS 下照常（只在 tlsTest 里跑）。场景照 ConsumerRetryTripleIntegrationTest
 * 与 DubboCanaryRoutingTest，换成带身份的 TLS 夹具；严格模式，策略表期望提供方是 user。
 */
@Tag("tls")
class RetryAndCanaryUnderTlsTest {

    private static final String CANARY_TAG = "blue-v2";

    private static final String GRANT_SOURCE = "report";

    private static final String SIGNING_KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RetryProbeProvider provider = new RetryProbeProvider();

    private TlsDubboHarness harness;

    private InterruptingTcpProxy proxy;

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
    }

    @AfterEach
    void tearDown() throws IOException {
        CanaryContext.clear();
        if (proxy != null) {
            proxy.close();
        }
        harness.close();
        Metrics.globalRegistry.remove(registry);
    }

    /**
     * 连接被中间设备断开后发起的调用：请求没发出，等重连后在新的 TLS 连接上发出一次（新连接同样核对服务端身份）。
     */
    @Test
    void unprocessedRequestIsRetriedTransparentlyUnderTls() throws Exception {
        ServiceConfig<RetryProbeService> service = harness.export(user(), provider);
        // Dubbo 连本机回环地址时会换成本机地址（NetUtils#filterLocalHost），代理就监听那个地址。
        proxy = InterruptingTcpProxy.start(InetAddress.getByName(TlsDubboHarness.localHost()),
                service.getExportedUrls().get(0).getPort());
        ReferenceConfig<RetryProbeService> reference = harness.reference(ai(), RetryProbeService.class,
                "tri://" + TlsDubboHarness.localHost() + ":" + proxy.port() + "/" + SERVICE);
        RetryProbeService probe = reference.get();
        assertThat(probe.read("warm")).isEqualTo("read:warm");
        Invoker<?> connection = connectionInvoker(reference);
        proxy.resetAll();
        awaitUntil(() -> !connection.isAvailable(), Duration.ofSeconds(2));

        assertThat(probe.write("a")).isEqualTo("write:a");

        assertThat(provider.calls("write")).isEqualTo(1);
        assertThat(proxy.acceptedConnections()).isEqualTo(2);
    }

    /**
     * 超时不重试。超时在调用方的两种表现见 {@link #deadlineExceeded(RpcException)}；放弃重试的计数为零，说明这次失败被判为
     * 不可重试。先用默认超时的引用完成 TLS 握手（同一应用到同一地址共用连接），短超时只算慢调用本身。
     */
    @Test
    void timeoutIsStillNotRetriedUnderTls() {
        ServiceConfig<RetryProbeService> service = harness.export(user(), provider);
        ApplicationModel ai = ai();
        assertThat(harness.refer(ai, service).write("warm")).isEqualTo("write:warm");
        ReferenceConfig<RetryProbeService> reference = harness.reference(ai, RetryProbeService.class, address(service));
        reference.setTimeout(500);
        RetryProbeService shortTimeout = reference.get();
        long start = System.nanoTime();

        assertThatThrownBy(() -> shortTimeout.read("slow")).isInstanceOfSatisfying(RpcException.class,
                failure -> assertThat(deadlineExceeded(failure)).as("应为超时，实际：%s", failure).isTrue());

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        assertThat(provider.calls("read")).isEqualTo(1);
        assertThat(count("dubbo.consumer.retry.giveups")).as("不经过放弃重试").isZero();
        assertThat(count("dubbo.consumer.retries")).isZero();
    }

    /**
     * 带灰度授权的调用只选到灰度实例（两个实例的证书身份都是 user，核对照常通过）；没有灰度实例就失败，不退回稳定实例。
     */
    @Test
    void canaryTaggedProviderIsSelectedUnderTls() {
        RetryProbeProvider canary = new RetryProbeProvider();
        ServiceConfig<RetryProbeService> stableService = harness.export(user(), provider);
        ServiceConfig<RetryProbeService> canaryService = harness.export(user(), RetryProbeService.class, canary, CANARY_TAG);
        acceptCanaryGrants(canaryService);
        ApplicationModel ai = ai();
        // 稳定实例排第一：直连目录的地址取第一个实例的。
        RetryProbeService both = canaryReference(ai,
                address(stableService) + ";" + address(canaryService) + "?" + CommonConstants.TAG_KEY + "=" + CANARY_TAG);
        RetryProbeService stableOnly = canaryReference(ai, address(stableService));
        Instant expiresAt = Instant.now().plusSeconds(30);
        CanaryContext.set(new CanaryContext.Snapshot(new CanaryGrant(GRANT_SOURCE, CANARY_TAG, expiresAt),
                CanaryGrant.issue(GRANT_SOURCE, CANARY_TAG, expiresAt, SIGNING_KEY)));

        assertThat(both.read("k")).isEqualTo("read:k");
        assertThat(canary.calls("read")).isEqualTo(1);
        assertThat(decisions("allowed", "allowed")).as("灰度实例的服务端身份核对过").isEqualTo(1.0);

        assertThatThrownBy(() -> stableOnly.read("k")).isInstanceOf(RpcException.class);
        assertThat(provider.calls("read")).isZero();
    }

    private ApplicationModel user() {
        return harness.withIdentity("user", harness.identity("user"));
    }

    private ApplicationModel ai() {
        return harness.withIdentity("ai", harness.identity("ai"));
    }

    /**
     * 开了灰度的引用。直连引用的静态目录不建路由链（ReferenceConfig#createInvoker，注册中心目录才建），这里补上，标签路由
     * 才和经注册中心发现时一样生效。
     */
    private RetryProbeService canaryReference(ApplicationModel application, String url) {
        ReferenceConfig<RetryProbeService> reference = harness.reference(application, RetryProbeService.class, url);
        reference.setParameters(Map.of("traffic.canary.enabled", "true"));
        RetryProbeService proxied = reference.get();
        ((StaticDirectory<?>) ((ClusterInvoker<?>) reference.getInvoker()).getDirectory()).buildRouterChain();
        return proxied;
    }

    /** 灰度实例按签名密钥核对授权（生产由 Spring 注入流量治理配置；这里不经 Spring，直接设到该模块的过滤器实例上）。 */
    private static void acceptCanaryGrants(ServiceConfig<?> canaryService) {
        TrafficGovernanceProperties properties = new TrafficGovernanceProperties();
        properties.getCanary().setEnabled(true);
        properties.getCanary().setSigningKey(SIGNING_KEY);
        properties.getCanary().setRpcSources(Map.of(SERVICE, Set.of(GRANT_SOURCE)));
        ModuleModel module = (ModuleModel) canaryService.getScopeModel();
        ((DubboContextPropagationFilter) module.getExtensionLoader(Filter.class).getExtension("kellenContextPropagation"))
                .setTrafficGovernanceProperties(properties);
    }

    private static Invoker<?> connectionInvoker(ReferenceConfig<?> reference) {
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

    /**
     * 同 ConsumerRetryTripleIntegrationTest#deadlineExceeded：同步等待先到期抛超时；截止时间计时器先到期则原因链上是
     * {@code DEADLINE_EXCEEDED} 的 {@link StatusRpcException}。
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

    private double decisions(String result, String reason) {
        Counter counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", "consumer", "service", SERVICE, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double count(String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }
}
