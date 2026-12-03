package com.kellen.config.dubbo.tls.patch;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.config.dubbo.tls.TlsDubboHarnessAccess;
import com.kellen.security.identity.FakeIdentitySource;
import io.netty.channel.Channel;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Promise;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionManager;
import org.apache.dubbo.remoting.api.connection.MultiplexProtocolConnectionManager;
import org.apache.dubbo.remoting.transport.netty4.NettyConnectionClient;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 补丁 3 的守护测试（只在 tlsTest 里跑）。消费端连接客户端仍声明无参的 {@code initBootstrap}；Dubbo 仍只在建连接客户端时建一次
 * SslContext，不刷新时断线重连出示原证书——上游修好后（每条新连接取最新证书，Dubbo 3.3 分支 PR 16640，预计 3.3.8）这条会失败，
 * 届时删除补丁 3；刷新后已建立的连接不动，之后的重连出示换后的证书。
 */
@Tag("tls")
class ConsumerSslContextRefreshPatchGuardTest {

    private TlsDubboHarnessAccess.Handle harness;

    @AfterEach
    void tearDown() {
        if (harness != null) {
            harness.close();
        }
    }

    @Test
    void internalsThePatchReliesOnStillExist() throws Exception {
        assertThat(NettyConnectionClient.class.getDeclaredMethod("initBootstrap").getParameterCount()).isZero();
        assertThat(NettyConnectionClient.class.getDeclaredField("channelInitializedPromiseRef").getType())
                .isEqualTo(AtomicReference.class);
    }

    /**
     * Dubbo 断线重连不拿连接锁：{@code doConnect} 先在 {@code channelInitializedPromiseRef} 里放好本次的承诺，最后在
     * {@code waitConnectionPreface} 里按字段取出来等。{@code initBootstrap} 会把这个字段换成新的空引用，刷新恰好落在两步之间时，
     * 这次重连取到空值、空指针失败。刷新要让进行中的重连仍取到自己的承诺。
     */
    @Test
    @SuppressWarnings("unchecked")
    void aReconnectInFlightDuringTheRefreshStillFindsItsPromise() throws Exception {
        harness = TlsDubboHarnessAccess.create(STRICT, "ai");
        ServiceConfig<RetryProbeService> service = harness.exportUser();
        ApplicationModel consumer = harness.withIdentity("ai", harness.identity("ai"));
        harness.call(consumer, service);
        AbstractConnectionClient client = clientOf(consumer);
        Field field = NettyConnectionClient.class.getDeclaredField("channelInitializedPromiseRef");
        field.setAccessible(true);
        Promise<Void> inFlight = new DefaultPromise<>(GlobalEventExecutor.INSTANCE);
        ((AtomicReference<Promise<Void>>) field.get(client)).set(inFlight);
        try {
            assertThat(ConsumerSslContextRefreshPatch.refresh(List.of(client))).isEqualTo(1);

            assertThat(((AtomicReference<Promise<Void>>) field.get(client)).get()).isSameAs(inFlight);
        } finally {
            ((AtomicReference<Promise<Void>>) field.get(client)).set(null);
        }
    }

    @Test
    void withoutTheRefreshDubboStillReconnectsWithTheOriginalCertificate() throws Exception {
        harness = TlsDubboHarnessAccess.create(STRICT, "ai");
        FakeIdentitySource ai = harness.identity("ai");
        ServiceConfig<RetryProbeService> service = harness.exportUser();
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        harness.call(consumer, service);
        X509Certificate original = consumerCertificateSeenBy(service);
        ai.rotate("ai");

        reconnect(clientOf(consumer));
        harness.call(consumer, service);

        assertThat(consumerCertificateSeenBy(service)).as("上游已修好时这里会是新证书：删除补丁 3").isEqualTo(original);
    }

    @Test
    void afterTheRefreshTheEstablishedConnectionStaysAndReconnectsPresentTheNewCertificate() throws Exception {
        harness = TlsDubboHarnessAccess.create(STRICT, "ai");
        FakeIdentitySource ai = harness.identity("ai");
        ServiceConfig<RetryProbeService> service = harness.exportUser();
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        harness.call(consumer, service);
        X509Certificate rotated = ai.rotate("ai").leaf();
        AbstractConnectionClient client = clientOf(consumer);
        Object established = client.getChannel(true);

        assertThat(ConsumerSslContextRefreshPatch.refresh(List.of(client))).isEqualTo(1);
        assertThat((Object) client.getChannel(true)).as("已建立的连接").isSameAs(established);
        reconnect(client);
        harness.call(consumer, service);

        assertThat(consumerCertificateSeenBy(service)).isEqualTo(rotated);
    }

    /** 关掉当前连接，等 Dubbo 按断线重连连上新的一条。 */
    private static void reconnect(AbstractConnectionClient client) throws InterruptedException {
        Channel established = client.getChannel(true);
        established.close().syncUninterruptibly();
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!(client.getChannel(true) instanceof Channel now && now != established && now.isActive())) {
            assertThat(System.nanoTime()).as("等待 Dubbo 重连超时").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static AbstractConnectionClient clientOf(ApplicationModel consumer) {
        List<AbstractConnectionClient> clients = new ArrayList<>();
        consumer.getFrameworkModel().getExtensionLoader(ConnectionManager.class)
                .getExtension(MultiplexProtocolConnectionManager.NAME).forEachConnection(clients::add);
        assertThat(clients).hasSize(1);
        return clients.get(0);
    }

    private X509Certificate consumerCertificateSeenBy(ServiceConfig<RetryProbeService> service) {
        return TriplePeerCertificatesPatch.peerChain(service.getExportedUrls().get(0).getAddress(), harness.lastRemote())
                .map(chain -> chain.get(0)).orElseThrow();
    }
}
