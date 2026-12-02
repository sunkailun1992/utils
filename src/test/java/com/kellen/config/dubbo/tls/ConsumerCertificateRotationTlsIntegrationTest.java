package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.InterruptingTcpProxy;
import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.config.dubbo.tls.patch.ConsumerSslContextRefreshPatch;
import com.kellen.config.dubbo.tls.patch.TriplePeerCertificatesPatch;
import com.kellen.security.identity.FakeIdentitySource;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.Channel;
import io.netty.handler.ssl.SslHandler;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionManager;
import org.apache.dubbo.remoting.api.connection.MultiplexProtocolConnectionManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 换证书不重启（只在 tlsTest 里跑）：消费端换证书后经补丁 3 重建 SslContext 并重连，提供方看到新证书；提供方换证书后新连接
 * 拿到新证书；换证书期间持续的调用不失败；刷新覆盖进程里的每个框架。
 */
@Tag("tls")
class ConsumerCertificateRotationTlsIntegrationTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
        harness = new TlsDubboHarness(STRICT, rules("user", "ai", "rag"));
    }

    @AfterEach
    void tearDown() {
        harness.close();
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void providerSeesTheNewConsumerCertificateWithoutRestart() {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        RetryProbeService probe = harness.refer(consumer, service);
        probe.read("before");
        X509Certificate before = consumerCertificateSeenBy(service, provider);
        X509Certificate rotated = ai.rotate("ai").leaf();

        assertThat(ConsumerSslContextRefreshPatch.refreshAll(List.of(consumer.getFrameworkModel()))).isEqualTo(1);
        probe.read("after");

        assertThat(consumerCertificateSeenBy(service, provider)).isEqualTo(rotated).isNotEqualTo(before);
    }

    @Test
    void providerRotationAppliesToNewConnections() {
        FakeIdentitySource user = harness.identity("user");
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", user), new IdentityRecordingProvider());
        ApplicationModel first = harness.withIdentity("ai", harness.identity("ai"));
        harness.refer(first, service).read("first");
        X509Certificate original = serverCertificateSeenBy(first);
        X509Certificate rotated = user.rotate("user").leaf();
        ApplicationModel second = harness.withIdentity("ai", harness.identity("ai"));

        harness.refer(second, service).read("second");

        assertThat(rotated).isNotEqualTo(original);
        assertThat(serverCertificateSeenBy(second)).as("新连接").isEqualTo(rotated);
        assertThat(serverCertificateSeenBy(first)).as("已有连接不变").isEqualTo(original);
    }

    /**
     * 计划 Review Focus 2：4 个线程持续调用（不声明幂等的 write，发出后失败不会被重试掩盖），调用进行中换证书并刷新一次，
     * 刷新后至少再调 1.5 秒（盖过 Dubbo 断线后 1 秒的重连计划）：失败数为 0，之后提供方看到新证书。
     */
    @Test
    void callsDuringConsumerRotationDoNotFail() throws Exception {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        RetryProbeService probe = harness.refer(consumer, service);
        probe.write("warm");
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger successes = new AtomicInteger();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> running = IntStream.range(0, 4).<Future<?>>mapToObj(thread -> callers.submit(() -> {
                for (int i = 0; !stop.get(); i++) {
                    try {
                        probe.write(thread + "-" + i);
                        successes.incrementAndGet();
                    } catch (RuntimeException failure) {
                        failures.add(failure);
                    }
                }
            })).toList();
            awaitUntil(() -> successes.get() >= 100, Duration.ofSeconds(10));
            X509Certificate rotated = ai.rotate("ai").leaf();
            int beforeRefresh = successes.get();
            long refreshedAt = System.nanoTime();

            assertThat(ConsumerSslContextRefreshPatch.refreshAll(List.of(consumer.getFrameworkModel()))).isEqualTo(1);
            awaitUntil(() -> successes.get() >= beforeRefresh + 400
                    && System.nanoTime() - refreshedAt >= Duration.ofMillis(1500).toNanos(), Duration.ofSeconds(20));
            stop.set(true);
            for (Future<?> caller : running) {
                caller.get(10, SECONDS);
            }

            assertThat(failures).as("换证书期间的失败").isEmpty();
            probe.write("after");
            assertThat(consumerCertificateSeenBy(service, provider)).isEqualTo(rotated);
        } finally {
            stop.set(true);
            callers.shutdownNow();
        }
    }

    /**
     * 刷新只换一条新连接：旧连接关闭时不再排重连，否则 Dubbo 每秒新建一条、把上一条关掉。刷新后观察 2.5 秒（盖过两个 1 秒的
     * 重连周期），经代理计数。
     */
    @Test
    void rotationReplacesTheConnectionOnceWithoutAReconnectChain() throws Exception {
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        try (InterruptingTcpProxy proxy = InterruptingTcpProxy.start(InetAddress.getByName(TlsDubboHarness.localHost()),
                service.getExportedUrls().get(0).getPort())) {
            FakeIdentitySource ai = harness.identity("ai");
            ApplicationModel consumer = harness.withIdentity("ai", ai);
            RetryProbeService probe = harness.reference(consumer, RetryProbeService.class,
                    "tri://" + TlsDubboHarness.localHost() + ":" + proxy.port() + "/" + TlsDubboHarness.SERVICE).get();
            probe.read("before");
            assertThat(proxy.acceptedConnections()).isEqualTo(1);
            ai.rotate("ai");

            assertThat(ConsumerSslContextRefreshPatch.refreshAll(List.of(consumer.getFrameworkModel()))).isEqualTo(1);
            Thread.sleep(2500);

            assertThat(probe.read("after")).isEqualTo("read:after");
            assertThat(proxy.acceptedConnections()).isEqualTo(2);
        }
    }

    /**
     * 旧连接关完就立即重连，不等 Dubbo 断线后 1 秒的重连计划：没有进行中的请求时旧连接马上关闭，新连接应在 800 毫秒内就绪
     * （等 Dubbo 的计划至少 1 秒）。这一段越短，换证书时同步调用等得越少（统一重试的退避在 0.7、1.5、2.5 秒附近再试）。
     */
    @Test
    void reconnectsRightAfterTheOldConnectionClosesInsteadOfWaitingForDubbosRetry() throws Exception {
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        harness.refer(consumer, service).read("before");
        List<AbstractConnectionClient> clients = new ArrayList<>();
        consumer.getFrameworkModel().getExtensionLoader(ConnectionManager.class)
                .getExtension(MultiplexProtocolConnectionManager.NAME).forEachConnection(clients::add);
        assertThat(clients).hasSize(1);
        Object before = clients.get(0).getChannel(true);
        ai.rotate("ai");
        long start = System.nanoTime();

        assertThat(ConsumerSslContextRefreshPatch.refreshAll(List.of(consumer.getFrameworkModel()))).isEqualTo(1);
        awaitUntil(() -> clients.get(0).getChannel(true) instanceof Channel now && now != before && now.isActive(),
                Duration.ofSeconds(5));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(800));
    }

    /** 计划 Review Focus 4：进程里每个框架的连接都刷新（两个消费方各一条连接，提供方的框架没有连接）。 */
    @Test
    void refreshCoversEveryFrameworkModel() {
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        harness.refer(harness.withIdentity("ai", harness.identity("ai")), service).read("a");
        harness.refer(harness.withIdentity("rag", harness.identity("rag")), service).read("b");

        assertThat(ConsumerSslContextRefreshPatch.refreshAll(FrameworkModel.getAllInstances())).isEqualTo(2);
    }

    private static X509Certificate consumerCertificateSeenBy(ServiceConfig<?> service, IdentityRecordingProvider provider) {
        return TriplePeerCertificatesPatch.peerChain(service.getExportedUrls().get(0).getAddress(), provider.lastRemote.get())
                .map(chain -> chain.get(0)).orElseThrow();
    }

    private static X509Certificate serverCertificateSeenBy(ApplicationModel consumer) {
        List<AbstractConnectionClient> clients = new ArrayList<>();
        consumer.getFrameworkModel().getExtensionLoader(ConnectionManager.class)
                .getExtension(MultiplexProtocolConnectionManager.NAME).forEachConnection(clients::add);
        assertThat(clients).hasSize(1);
        Channel channel = clients.get(0).getChannel(true);
        try {
            return (X509Certificate) channel.pipeline().get(SslHandler.class).engine().getSession().getPeerCertificates()[0];
        } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitUntil(BooleanSupplier condition, Duration limit) throws InterruptedException {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("等待条件成立超时").isLessThan(deadline);
            Thread.sleep(10);
        }
    }
}
