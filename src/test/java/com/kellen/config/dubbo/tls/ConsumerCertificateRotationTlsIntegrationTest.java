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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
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
 * 换证书不重启（只在 tlsTest 里跑），只对新连接生效（与上游 Dubbo 3.3 分支 PR 16640 一致）：消费端换证书后
 * 经补丁 3 重建 SslContext，之后新建的连接出示新证书；已建立的连接不动，进行中的慢请求照常完成，其余调用不受影响；提供方换证书后
 * 新连接拿到新证书；刷新覆盖进程里的每个框架。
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

    /**
     * 刷新后已建立的连接照旧出示原证书；这条连接断开后，Dubbo 重连出的新连接出示换后的证书（不刷新时仍出示原证书，见守护测试）。
     */
    @Test
    void connectionsOpenedAfterConsumerRotationPresentTheNewCertificate() throws Exception {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        RetryProbeService probe = harness.refer(consumer, service);
        probe.read("before");
        X509Certificate original = consumerCertificateSeenBy(service, provider);
        X509Certificate rotated = ai.rotate("ai").leaf();

        assertThat(ConsumerSslContextRefreshPatch.refreshAll(List.of(consumer.getFrameworkModel()))).isEqualTo(1);
        probe.read("established");
        assertThat(consumerCertificateSeenBy(service, provider)).as("已建立的连接").isEqualTo(original);

        AbstractConnectionClient client = clientOf(consumer);
        Channel established = client.getChannel(true);
        established.close().syncUninterruptibly();
        awaitUntil(() -> client.getChannel(true) instanceof Channel now && now != established && now.isActive(),
                Duration.ofSeconds(5));
        probe.read("reconnected");

        assertThat(rotated).isNotEqualTo(original);
        assertThat(consumerCertificateSeenBy(service, provider)).as("重连出的新连接").isEqualTo(rotated);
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
     * 刷新后至少再调 1.5 秒：失败数为 0，调用一直走原来那条连接，提供方看到的仍是原证书。
     */
    @Test
    void callsDuringConsumerRotationDoNotFailAndStayOnTheEstablishedConnection() throws Exception {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        RetryProbeService probe = harness.refer(consumer, service);
        probe.write("warm");
        X509Certificate original = consumerCertificateSeenBy(service, provider);
        Channel established = clientOf(consumer).getChannel(true);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger successes = new AtomicInteger();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> running = IntStream.range(0, 4).<Future<?>>mapToObj(thread -> callers.submit(() -> {
                for (int i = 0; !stop.get(); i++) {
                    String key = thread + "-" + i;
                    try {
                        String result = probe.write(key);
                        if (("read:" + key).equals(result)) {
                            successes.incrementAndGet();
                        } else {
                            // 补审：只数成功次数时，以“成功”返回错值或 null 的调用也会被算成成功
                            failures.add(new IllegalStateException("返回值不对：" + key + " → " + result));
                        }
                    } catch (RuntimeException failure) {
                        failures.add(failure);
                    }
                }
            })).toList();
            awaitUntil(() -> successes.get() >= 100, Duration.ofSeconds(10));
            ai.rotate("ai");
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
            assertThat((Object) clientOf(consumer).getChannel(true)).as("连接没有被换掉").isSameAs(established);
            assertThat(consumerCertificateSeenBy(service, provider)).isEqualTo(original);
        } finally {
            stop.set(true);
            callers.shutdownNow();
        }
    }

    /** 刷新不建新连接：刷新后观察 2.5 秒（盖过两个 Dubbo 1 秒的重连周期），经代理计数仍是 1 条，调用照常。 */
    @Test
    void rotationKeepsTheEstablishedConnection() throws Exception {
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
            assertThat(proxy.acceptedConnections()).isEqualTo(1);
        }
    }

    /**
     * 复查 I4：换证书时有慢请求在途，慢请求照常完成，同一时间的其余调用不等待、不失败（强制重连时它们要等旧连接收尾，最长约 10 秒）。
     * 提供方把慢请求扣住，直到其余调用跑完再放行。
     */
    @Test
    void slowCallInFlightDuringRotationFinishesAndOtherCallsAreNotDelayed() throws Exception {
        CountDownLatch slowArrived = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new HoldingProvider("slow", slowArrived, releaseSlow));
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        RetryProbeService probe = harness.refer(consumer, service);
        probe.read("warm");
        Channel established = clientOf(consumer).getChannel(true);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = caller.submit(() -> probe.read("slow"));
            assertThat(slowArrived.await(5, SECONDS)).as("慢请求已到提供方").isTrue();
            ai.rotate("ai");

            assertThat(ConsumerSslContextRefreshPatch.refreshAll(List.of(consumer.getFrameworkModel()))).isEqualTo(1);
            Duration slowest = Duration.ZERO;
            for (int i = 0; i < 10; i++) {
                long start = System.nanoTime();
                assertThat(probe.read("fast-" + i)).isEqualTo("read:fast-" + i);
                Duration took = Duration.ofNanos(System.nanoTime() - start);
                slowest = took.compareTo(slowest) > 0 ? took : slowest;
                Thread.sleep(50);
            }
            releaseSlow.countDown();

            assertThat(slow.get(5, SECONDS)).isEqualTo("read:slow");
            assertThat(slowest).as("其余调用里最慢的一次").isLessThan(Duration.ofSeconds(1));
            assertThat((Object) clientOf(consumer).getChannel(true)).as("连接没有被换掉").isSameAs(established);
        } finally {
            releaseSlow.countDown();
            caller.shutdownNow();
        }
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

    private static AbstractConnectionClient clientOf(ApplicationModel consumer) {
        List<AbstractConnectionClient> clients = new ArrayList<>();
        consumer.getFrameworkModel().getExtensionLoader(ConnectionManager.class)
                .getExtension(MultiplexProtocolConnectionManager.NAME).forEachConnection(clients::add);
        assertThat(clients).hasSize(1);
        return clients.get(0);
    }

    /** read(key) 等于 key 的请求在提供方扣住，到放行或 5 秒为止；其余照常返回。 */
    private record HoldingProvider(String heldKey, CountDownLatch arrived, CountDownLatch release) implements RetryProbeService {

        @Override
        public String read(String key) {
            if (key.equals(heldKey)) {
                arrived.countDown();
                try {
                    release.await(5, SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return "read:" + key;
        }

        @Override
        public String write(String key) {
            return read(key);
        }

        @Override
        public CompletableFuture<String> readAsync(String key) {
            return CompletableFuture.completedFuture(read(key));
        }
    }

    private static X509Certificate consumerCertificateSeenBy(ServiceConfig<?> service, IdentityRecordingProvider provider) {
        return TriplePeerCertificatesPatch.peerChain(service.getExportedUrls().get(0).getAddress(), provider.lastRemote.get())
                .map(chain -> chain.get(0)).orElseThrow();
    }

    private static X509Certificate serverCertificateSeenBy(ApplicationModel consumer) {
        Channel channel = clientOf(consumer).getChannel(true);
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
