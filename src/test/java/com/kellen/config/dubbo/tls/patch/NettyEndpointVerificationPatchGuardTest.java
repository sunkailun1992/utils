package com.kellen.config.dubbo.tls.patch;

import com.kellen.security.identity.TestPki;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.netty.handler.ssl.SslContextBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.netty.http.client.HttpClient;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 补丁 1 的守护测试（只在 tlsTest 里跑，这个 JVM 启动时就设了关掉 Netty 默认主机名校验的属性）：
 * Netty 的默认确实关了；而 reactor-netty 的 HTTP 客户端与 JDK 的 HTTP 客户端遇到主机名不符的证书仍然拒绝。
 */
@Tag("tls")
class NettyEndpointVerificationPatchGuardTest {

    private final TestPki pki = TestPki.create("github-dev");

    private HttpsServer server;

    @BeforeEach
    void startServer() throws Exception {
        TestPki.IssuedIdentity identity = pki.issueWithNames("other", List.of(), List.of("other.github-dev.internal"),
                Instant.now().minusSeconds(60), Instant.now().plus(Duration.ofHours(1)));
        char[] password = "test".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("server", identity.privateKey(), password, identity.chain().toArray(Certificate[]::new));
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void nettyDefaultIsDisabledInThisJvm() {
        assertThat(NettyEndpointVerificationPatch.probeNetty()).isNullOrEmpty();
    }

    @Test
    void reactorNettyHttpClientStillRejectsHostnameMismatch() throws Exception {
        io.netty.handler.ssl.SslContext trustingTestRoot = SslContextBuilder.forClient().trustManager(pki.root()).build();
        HttpClient client = HttpClient.create().secure(spec -> spec.sslContext(trustingTestRoot));

        assertThatThrownBy(() -> client.get().uri("https://localhost:" + server.getAddress().getPort() + "/")
                .responseContent().aggregate().asString().block(Duration.ofSeconds(10)))
                .hasRootCauseInstanceOf(java.security.cert.CertificateException.class)
                .satisfies(e -> assertThat(hasCause(e, SSLHandshakeException.class)).isTrue());
    }

    @Test
    void jdkHttpClientStillRejectsHostnameMismatch() throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("root", pki.root());
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance("PKIX");
        trustManagers.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers.getTrustManagers(), null);
        try (java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder().sslContext(context).build()) {
            assertThatThrownBy(() -> client.send(HttpRequest.newBuilder(
                    URI.create("https://localhost:" + server.getAddress().getPort() + "/")).build(),
                    HttpResponse.BodyHandlers.discarding()))
                    .satisfies(e -> assertThat(hasCause(e, SSLHandshakeException.class)).isTrue());
        }
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
