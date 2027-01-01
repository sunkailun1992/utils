package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.InterruptingTcpProxy;
import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.config.dubbo.tls.patch.TriplePeerCertificatesPatch;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.mtls.SpiffeTrustManager;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.Channel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.util.SimpleTrustManagerFactory;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionManager;
import org.apache.dubbo.remoting.api.connection.MultiplexProtocolConnectionManager;
import org.apache.dubbo.remoting.transport.netty4.ssl.FleetClientTls;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 换证书不重启（只在 tlsTest 里跑），只对新连接生效：消费端的 TLS 上下文建一次长期用，每次握手现取证书，所以换完证书什么都不用做，
 * 之后新建的连接（含断线重连）就出示新证书；已建立的连接不动，进行中的慢请求照常完成，其余调用不受影响；提供方换证书后新连接拿到
 * 新证书；进程里的每个框架都一样。没换成证书的，过期以后断线就连不回来。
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

    /** 换证书以后，已建立的连接照旧出示原证书；这条连接断开后，Dubbo 重连出的新连接出示换后的证书。 */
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

        probe.read("established");
        assertThat(consumerCertificateSeenBy(service, provider)).as("已建立的连接").isEqualTo(original);

        reconnect(consumer);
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
     * 计划 Review Focus 2：4 个线程持续调用（不声明幂等的 write，发出后失败不会被重试掩盖），调用进行中换一次证书，换完至少再调
     * 1.5 秒：失败数为 0，调用一直走原来那条连接，提供方看到的仍是原证书。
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
            int beforeRotation = successes.get();
            long rotatedAt = System.nanoTime();

            ai.rotate("ai");
            awaitUntil(() -> successes.get() >= beforeRotation + 400
                    && System.nanoTime() - rotatedAt >= Duration.ofMillis(1500).toNanos(), Duration.ofSeconds(20));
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

    /** 换证书不建新连接：换完观察 2.5 秒（盖过两个 Dubbo 1 秒的重连周期），经代理计数仍是 1 条，调用照常。 */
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

    /** 计划 Review Focus 4：进程里有几个框架都一样。两个框架用同一个身份来源，各换一次证书，断线重连后都出示新证书。 */
    @Test
    void everyFrameworkModelPresentsTheRotatedCertificateOnReconnect() throws Exception {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource ai = harness.identity("ai");
        for (ApplicationModel consumer : List.of(harness.withIdentity("ai", ai), harness.withIdentity("ai", ai))) {
            RetryProbeService probe = harness.refer(consumer, service);
            probe.read("before");
            X509Certificate rotated = ai.rotate("ai").leaf();

            reconnect(consumer);
            probe.read("after");

            assertThat(consumerCertificateSeenBy(service, provider)).isEqualTo(rotated);
        }
    }

    /**
     * 续期停了的消费端：证书过期后，已建立的连接照常可用，一断开就连不回来。Dubbo 3.3.8 缺省长期复用同一份服务端上下文，那样它凭旧的
     * TLS 会话就能接着连，提供方不会再核对它的证书。
     */
    @Test
    void anExpiredConsumerCannotReconnect() throws Exception {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        Instant expiry = Instant.now().plusSeconds(6);
        TestPki.IssuedIdentity ai = harness.pki.issue("ai", expiry.minusSeconds(3600), expiry);
        SslContext expiring = SslContextBuilder.forClient()
                .keyManager(ai.privateKey(), ai.chain().toArray(X509Certificate[]::new))
                .trustManager(harness.pki.root()).endpointIdentificationAlgorithm(null).build();
        ApplicationModel consumer = harness.plaintext("ai");
        SuppliedCertProvider.register(consumer, () -> FleetClientTls.cert(expiring));
        try (InterruptingTcpProxy proxy = InterruptingTcpProxy.start(InetAddress.getByName(TlsDubboHarness.localHost()),
                service.getExportedUrls().get(0).getPort())) {
            RetryProbeService probe = harness.reference(consumer, RetryProbeService.class,
                    "tri://" + TlsDubboHarness.localHost() + ":" + proxy.port() + "/" + TlsDubboHarness.SERVICE).get();
            probe.read("valid");
            awaitUntil(() -> Instant.now().isAfter(expiry.plusSeconds(1)), Duration.ofSeconds(10));
            probe.read("established");

            proxy.resetAll();
            awaitUntil(() -> proxy.acceptedConnections() >= 2, Duration.ofSeconds(10));
            // 重连已经发起，给这次握手留足时间：能恢复会话的话，这时早就连上了
            Thread.sleep(1000);

            assertThatThrownBy(() -> probe.read("expired")).isInstanceOf(RpcException.class);
            assertThat(provider.invocations.get()).isEqualTo(2);
        }
    }

    /**
     * 守护：公开接口给得出的都给 Dubbo——当前证书、私钥，加上按身份核对、不核主机名的信任管理器——它照样在建连接客户端那一刻把证书固定
     * 下来，换证书、断线重连后仍出示原证书，所以消费端要经 {@code FleetClientTls} 把我们自己的上下文交进去。这条变红，说明上游让自定义
     * 证书提供器给的证书也能更新了：{@link FleetCertProvider} 改回给普通 {@link Cert}，删掉 {@code FleetClientTls}。
     */
    @Test
    void aPlainCertStillPinsTheOriginalCertificate() throws Exception {
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource ai = harness.identity("ai");
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        SuppliedCertProvider.register(consumer, () -> plainCert(ai));
        RetryProbeService probe = harness.refer(consumer, service);
        probe.read("before");
        X509Certificate original = consumerCertificateSeenBy(service, provider);
        X509Certificate rotated = ai.rotate("ai").leaf();

        reconnect(consumer);
        probe.read("after");

        assertThat(rotated).isNotEqualTo(original);
        assertThat(consumerCertificateSeenBy(service, provider)).as("上游已能更新时这里会是新证书：删掉 FleetClientTls")
                .isEqualTo(original);
    }

    private static Cert plainCert(FakeIdentitySource source) {
        WorkloadIdentity current = source.current();
        TrustManager[] trust = {new SpiffeTrustManager(() -> source.current().trustBundle(), peer -> true)};
        TrustManagerFactory factory = new SimpleTrustManagerFactory() {
            @Override
            protected void engineInit(KeyStore keyStore) {
            }

            @Override
            protected void engineInit(ManagerFactoryParameters parameters) {
            }

            @Override
            protected TrustManager[] engineGetTrustManagers() {
                return trust;
            }
        };
        return new Cert(current.chainPem(), current.privateKeyPem(), null) {
            @Override
            public TrustManagerFactory getTrustManagerFactory() {
                return factory;
            }
        };
    }

    /** 关掉当前连接，等 Dubbo 按断线重连连上新的一条（TLS 握手完成才算连上）。 */
    private static void reconnect(ApplicationModel consumer) throws InterruptedException {
        AbstractConnectionClient client = clientOf(consumer);
        Channel established = client.getChannel(true);
        established.close().syncUninterruptibly();
        awaitUntil(() -> client.getChannel(true) != established && client.isConnected(), Duration.ofSeconds(5));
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
