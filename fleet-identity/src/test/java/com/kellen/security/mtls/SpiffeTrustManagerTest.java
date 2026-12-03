package com.kellen.security.mtls;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 按 SPIFFE 身份核对对端的信任管理器（计划取舍 5，做法同 java-spiffe 的 SpiffeTrustManager）：每次按当前信任包做 PKIX；对端必须恰好
 * 一个 SPIFFE URI SAN 且被接受；带 SSLEngine 或 Socket 的重载不做主机名校验；服务端核对客户端证书时同样核对身份。
 */
class SpiffeTrustManagerTest {

    private static final SpiffeId USER = SpiffeId.forService("github-dev", "user");

    /** JSSE 在 TLS 1.3 校验服务端证书时传的 authType。 */
    private static final String SERVER_AUTH_TYPE = "UNKNOWN";

    /** JSSE 校验客户端证书时传客户端密钥的算法。 */
    private static final String CLIENT_AUTH_TYPE = "EC";

    private final TestPki pki = TestPki.create("github-dev");

    private final AtomicReference<List<X509Certificate>> bundle = new AtomicReference<>(List.of(pki.root()));

    private final SpiffeTrustManager trustManager = new SpiffeTrustManager(bundle::get, USER::equals);

    @Test
    void acceptsTheExpectedIdentityChainingToTheCurrentBundle() {
        assertThatCode(() -> trustManager.checkServerTrusted(chainOf(pki, "user"), SERVER_AUTH_TYPE, engineConnectingTo("127.0.0.1")))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsAnotherServiceInTheSameTrustDomain() {
        assertThatThrownBy(() -> trustManager.checkServerTrusted(chainOf(pki, "rag"), SERVER_AUTH_TYPE))
                .isInstanceOf(CertificateException.class).hasMessageContaining("spiffe://github-dev/rag");
    }

    @Test
    void rejectsAChainFromAnotherRoot() {
        assertThatThrownBy(() -> trustManager.checkServerTrusted(chainOf(pki.otherRoot(), "user"), SERVER_AUTH_TYPE))
                .isInstanceOf(CertificateException.class);
    }

    @Test
    void picksUpARotatedBundleWithoutBeingRebuilt() throws Exception {
        TestPki next = pki.otherRoot();
        bundle.set(List.of(next.root()));

        trustManager.checkServerTrusted(chainOf(next, "user"), SERVER_AUTH_TYPE);
        assertThatThrownBy(() -> trustManager.checkServerTrusted(chainOf(pki, "user"), SERVER_AUTH_TYPE))
                .as("换掉的旧根不再被信任").isInstanceOf(CertificateException.class);
    }

    @Test
    void hostnameIsNeverCheckedEvenWhenTheEngineAsksForHttpsEndpointIdentification() throws Exception {
        SSLEngine engine = engineConnectingTo("127.0.0.1");
        assertThatCode(() -> trustManager.checkServerTrusted(chainOf(pki, "user"), SERVER_AUTH_TYPE, engine))
                .as("证书没有 IP SAN、引擎要求 HTTPS 主机名校验，仍按身份放行").doesNotThrowAnyException();
    }

    @Test
    void serverSideChecksTheClientIdentityToo() {
        assertThatCode(() -> trustManager.checkClientTrusted(chainOf(pki, "user"), CLIENT_AUTH_TYPE)).doesNotThrowAnyException();
        assertThatThrownBy(() -> trustManager.checkClientTrusted(chainOf(pki, "rag"), CLIENT_AUTH_TYPE))
                .isInstanceOf(CertificateException.class);
    }

    @Test
    void certificateWithoutExactlyOneSpiffeUriIsRejected() {
        X509Certificate[] two = pki.issueWithUris("user", List.of("spiffe://github-dev/user", "spiffe://github-dev/rag"))
                .chain().toArray(X509Certificate[]::new);
        X509Certificate[] none = pki.issueWithUris("user", List.of()).chain().toArray(X509Certificate[]::new);

        assertThatThrownBy(() -> trustManager.checkServerTrusted(two, SERVER_AUTH_TYPE)).isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> trustManager.checkServerTrusted(none, SERVER_AUTH_TYPE)).isInstanceOf(CertificateException.class);
    }

    @Test
    void emptyChainIsRejected() {
        assertThatThrownBy(() -> trustManager.checkServerTrusted(new X509Certificate[0], SERVER_AUTH_TYPE))
                .isInstanceOf(CertificateException.class);
    }

    private static X509Certificate[] chainOf(TestPki pki, String service) {
        return pki.issue(service, Duration.ofHours(1)).chain().toArray(X509Certificate[]::new);
    }

    /** 按 IP 字面量连接、要求 HTTPS 主机名校验的客户端引擎（JDK HttpClient 与 reactor-netty 默认如此）。 */
    private static SSLEngine engineConnectingTo(String host) throws Exception {
        SSLEngine engine = SSLContext.getDefault().createSSLEngine(host, 443);
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        engine.setSSLParameters(parameters);
        return engine;
    }
}
