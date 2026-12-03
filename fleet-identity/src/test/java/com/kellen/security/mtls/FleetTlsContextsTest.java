package com.kellen.security.mtls;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.kellen.security.mtls.FleetTlsContexts.exactly;
import static com.kellen.security.mtls.FleetTlsContexts.inTrustDomain;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 客户端 TLS 上下文对着本机要求客户端证书的 MockWebServer：出示当前证书、按 SPIFFE 身份核对服务端；身份不符时请求不发出；
 * 换证后新建的连接出示新证书（含 TLS 1.3 会话恢复：换证后不再恢复旧会话）。
 */
class FleetTlsContextsTest {

    private static final SpiffeId USER = SpiffeId.forService("github-dev", "user");

    private final TestPki pki = TestPki.create("github-dev");

    private final FakeIdentitySource client = new FakeIdentitySource(pki, "gateway");

    private MockWebServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void jdkClientPresentsTheCurrentCertificateAndVerifiesTheServer() throws Exception {
        serverAs("user");

        assertThat(jdkGet(FleetTlsContexts.jdkClient(client, exactly(USER)))).isEqualTo(200);
        assertThat(clientSerialSeenByServer()).isEqualTo(client.current().leaf().getSerialNumber());
    }

    @Test
    void serverWithTheWrongIdentityReceivesNoRequest() throws Exception {
        serverAs("rag");

        assertThatThrownBy(() -> jdkGet(FleetTlsContexts.jdkClient(client, exactly(USER))))
                .hasRootCauseInstanceOf(CertificateException.class);
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void nettyClientBehavesTheSame() throws Exception {
        serverAs("user");
        assertThat(nettyGet(FleetTlsContexts.nettyClient(client, exactly(USER)))).isEqualTo(200);
        assertThat(clientSerialSeenByServer()).isEqualTo(client.current().leaf().getSerialNumber());
        server.close();

        serverAs("rag");
        assertThatThrownBy(() -> nettyGet(FleetTlsContexts.nettyClient(client, exactly(USER))))
                .hasRootCauseInstanceOf(CertificateException.class);
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void trustDomainPredicateAcceptsAnyServiceOfTheDomainOnly() throws Exception {
        serverAs("rag");
        assertThat(jdkGet(FleetTlsContexts.jdkClient(client, inTrustDomain("github-dev")))).isEqualTo(200);

        assertThatThrownBy(() -> jdkGet(FleetTlsContexts.jdkClient(client, inTrustDomain("other"))))
                .hasRootCauseInstanceOf(CertificateException.class);
    }

    @Test
    void aNewConnectionAfterClientRotationPresentsTheNewCertificate() throws Exception {
        serverAs("user");
        SSLContext context = FleetTlsContexts.jdkClient(client, exactly(USER));

        assertThat(jdkGet(context)).isEqualTo(200);
        BigInteger first = clientSerialSeenByServer();
        client.rotate("gateway");
        assertThat(jdkGet(context)).as("新的 HttpClient，同一个 TLS 上下文：新连接").isEqualTo(200);

        assertThat(clientSerialSeenByServer()).isNotEqualTo(first).isEqualTo(client.current().leaf().getSerialNumber());
    }

    @Test
    void nettyNewConnectionAfterClientRotationPresentsTheNewCertificate() throws Exception {
        serverAs("user");
        io.netty.handler.ssl.SslContext context = FleetTlsContexts.nettyClient(client, exactly(USER));

        assertThat(nettyGet(context)).isEqualTo(200);
        BigInteger first = clientSerialSeenByServer();
        client.rotate("gateway");
        assertThat(nettyGet(context)).isEqualTo(200);

        assertThat(clientSerialSeenByServer()).isNotEqualTo(first).isEqualTo(client.current().leaf().getSerialNumber());
    }

    /** 本机 HTTPS 服务端：出示 {@code service} 的证书，要求客户端证书并按测试根校验。 */
    private void serverAs(String service) throws Exception {
        FakeIdentitySource identity = new FakeIdentitySource(pki, service);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{identity.keyManager()}, new TrustManager[]{identity.trustManager()}, null);
        server = new MockWebServer();
        server.useHttps(context.getSocketFactory());
        server.requireClientAuth();
        for (int i = 0; i < 4; i++) {
            server.enqueue(new MockResponse.Builder().code(200).body("ok").build());
        }
        server.start(InetAddress.getLoopbackAddress(), 0);
    }

    /** 每次新建 HttpClient（各自的连接池，必是新连接），共用传入的 TLS 上下文。 */
    private int jdkGet(SSLContext context) throws Exception {
        try (java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().sslContext(context)
                .version(java.net.http.HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()) {
            return http.send(HttpRequest.newBuilder(URI.create(server.url("/probe").toString()))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    /** 不复用连接的 reactor-netty 客户端，共用传入的 TLS 上下文。 */
    private int nettyGet(io.netty.handler.ssl.SslContext context) {
        Integer status = HttpClient.create(ConnectionProvider.newConnection())
                .secure(spec -> spec.sslContext(context))
                .get().uri(server.url("/probe").toString())
                .responseSingle((response, body) -> body.then(Mono.just(response.status().code())))
                .block(Duration.ofSeconds(10));
        return status == null ? -1 : status;
    }

    private BigInteger clientSerialSeenByServer() throws InterruptedException {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertThat(request).as("服务端收到了请求").isNotNull();
        return ((X509Certificate) request.getHandshake().peerCertificates().get(0)).getSerialNumber();
    }
}
