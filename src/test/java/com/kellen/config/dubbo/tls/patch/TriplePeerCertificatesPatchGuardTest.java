package com.kellen.config.dubbo.tls.patch;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import org.apache.dubbo.config.ServiceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 补丁 2 的守护测试（只在 tlsTest 里跑）：Dubbo 3.3.7 的内部结构一变，这里就失败。真实 Triple 加 TLS 时，按提供方地址与
 * 远端地址能读出消费方的证书链；明文连接与查不到的地址都返回空、不抛异常。
 */
@Tag("tls")
class TriplePeerCertificatesPatchGuardTest {

    private com.kellen.config.dubbo.tls.TlsDubboHarnessAccess.Handle harness;

    @AfterEach
    void tearDown() {
        if (harness != null) {
            harness.close();
        }
    }

    @Test
    void providerReadsThePeerChainFromTheTlsSession() {
        harness = com.kellen.config.dubbo.tls.TlsDubboHarnessAccess.create(STRICT, "ai");
        FakeIdentitySource ai = harness.identity("ai");
        ServiceConfig<RetryProbeService> service = harness.exportUser();
        harness.call(harness.withIdentity("ai", ai), service);

        InetSocketAddress remote = harness.lastRemote();
        assertThat(TriplePeerCertificatesPatch.peerChain(service.getExportedUrls().get(0).getAddress(), remote))
                .hasValueSatisfying(chain -> assertThat(chain.get(0)).isEqualTo(ai.current().leaf()));
    }

    @Test
    void plaintextConnectionHasNoPeerChain() {
        harness = com.kellen.config.dubbo.tls.TlsDubboHarnessAccess.create(PERMISSIVE, "ai");
        ServiceConfig<RetryProbeService> service = harness.exportUser();
        harness.call(harness.plaintext("ai"), service);

        assertThat(TriplePeerCertificatesPatch.peerChain(service.getExportedUrls().get(0).getAddress(), harness.lastRemote()))
                .isEmpty();
    }

    @Test
    void unresolvedRemoteAddressesAreConvertedOnlyFromIpLiterals() {
        assertThat(TriplePeerCertificatesPatch.resolvedLiteral(InetSocketAddress.createUnresolved("127.0.0.1", 40000)))
                .isEqualTo(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 40000));
        assertThat(TriplePeerCertificatesPatch.resolvedLiteral(InetSocketAddress.createUnresolved("not-an-ip.example", 40000)))
                .isNull();
    }

    @Test
    void unknownAddressesHaveNoPeerChain() {
        assertThat(TriplePeerCertificatesPatch.peerChain("127.0.0.1:1", new InetSocketAddress("127.0.0.1", 2))).isEmpty();
    }
}
