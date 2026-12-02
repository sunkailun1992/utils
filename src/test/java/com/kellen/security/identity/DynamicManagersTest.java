package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 动态密钥管理器每次握手取当前证书：证书换了，同一个 SSLContext 的新连接就用上新证书，不用重建（java-spiffe 也是这样）。
 */
class DynamicManagersTest {

    private final TestPki pki = TestPki.create("github-dev");

    @Test
    void handshakeUsesTheCurrentCertificateWithoutRebuildingTheSslContext() throws Exception {
        AtomicReference<WorkloadIdentity> current = new AtomicReference<>(identity("user"));
        SSLContext client = SSLContext.getInstance("TLS");
        client.init(new KeyManager[]{new DynamicX509KeyManager(current::get)},
                new TrustManager[]{new DynamicX509TrustManager(current::get)}, null);

        BigInteger first = serialSeenByServer(client);
        current.set(identity("user"));
        BigInteger second = serialSeenByServer(client);

        assertThat(first).isNotEqualTo(second);
        assertThat(second).isEqualTo(current.get().leaf().getSerialNumber());
    }

    private WorkloadIdentity identity(String service) {
        TestPki.IssuedIdentity issued = pki.issue(service, Duration.ofHours(24));
        return new WorkloadIdentity(SpiffeId.forService("github-dev", service), issued.chain(), issued.privateKey(),
                List.of(pki.root()));
    }

    /** 每次新开一个服务端端口，避免会话复用，保证是完整握手。 */
    private BigInteger serialSeenByServer(SSLContext client) throws Exception {
        try (SSLServerSocket server = (SSLServerSocket) serverContext().getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setNeedClientAuth(true);
            CompletableFuture<BigInteger> seen = CompletableFuture.supplyAsync(() -> {
                try (SSLSocket socket = (SSLSocket) server.accept()) {
                    socket.startHandshake();
                    int ignored = socket.getInputStream().read();
                    return ((X509Certificate) socket.getSession().getPeerCertificates()[0]).getSerialNumber();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            try (SSLSocket socket = (SSLSocket) client.getSocketFactory()
                    .createSocket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                socket.startHandshake();
                socket.getOutputStream().write(1);
                socket.getOutputStream().flush();
                return seen.get(10, TimeUnit.SECONDS);
            }
        }
    }

    private SSLContext serverContext() throws Exception {
        TestPki.IssuedIdentity server = pki.issue("rag", Duration.ofHours(24));
        char[] password = "test".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("server", server.privateKey(), password, server.chain().toArray(Certificate[]::new));
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("root", pki.root());
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance("PKIX");
        trustManagers.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        return context;
    }
}
