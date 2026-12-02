package com.kellen.config.dubbo.tls.patch;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.config.dubbo.tls.TlsDubboHarnessAccess;
import com.kellen.security.identity.FakeIdentitySource;
import io.netty.util.AttributeKey;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionManager;
import org.apache.dubbo.remoting.api.connection.MultiplexProtocolConnectionManager;
import org.apache.dubbo.remoting.transport.netty4.NettyConnectionClient;
import org.apache.dubbo.remoting.transport.netty4.NettyConnectionHandler;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 补丁 3 的守护测试（只在 tlsTest 里跑）：补丁依赖的 Dubbo 3.3.7 内部结构一变，这里就失败。消费端连接客户端仍声明无参的
 * {@code initBootstrap}；连接处理器仍用 {@value ConsumerSslContextRefreshPatch#GO_AWAY_ATTRIBUTE} 标记“关闭时不排重连”；
 * 重建后摘下当前连接、关完再重连，新连接出示换后的证书。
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
        Field goAway = NettyConnectionHandler.class.getDeclaredField("GO_AWAY_KEY");
        goAway.setAccessible(true);
        assertThat(((AttributeKey<?>) goAway.get(null)).name()).isEqualTo(ConsumerSslContextRefreshPatch.GO_AWAY_ATTRIBUTE);
    }

    @Test
    void detachedConnectionIsReplacedByOnePresentingTheNewCertificate() {
        harness = TlsDubboHarnessAccess.create(STRICT, "ai");
        FakeIdentitySource ai = harness.identity("ai");
        ServiceConfig<RetryProbeService> service = harness.exportUser();
        ApplicationModel consumer = harness.withIdentity("ai", ai);
        harness.call(consumer, service);
        X509Certificate rotated = ai.rotate("ai").leaf();
        List<AbstractConnectionClient> clients = new ArrayList<>();
        consumer.getFrameworkModel().getExtensionLoader(ConnectionManager.class)
                .getExtension(MultiplexProtocolConnectionManager.NAME).forEachConnection(clients::add);
        assertThat(clients).hasSize(1);
        Object before = clients.get(0).getChannel(true);

        assertThat(ConsumerSslContextRefreshPatch.refresh(clients)).isEqualTo(1);
        harness.call(consumer, service);

        assertThat((Object) clients.get(0).getChannel(true)).isNotNull().isNotSameAs(before);
        assertThat(TriplePeerCertificatesPatch.peerChain(service.getExportedUrls().get(0).getAddress(), harness.lastRemote()))
                .hasValueSatisfying(chain -> assertThat(chain.get(0)).isEqualTo(rotated));
    }
}
