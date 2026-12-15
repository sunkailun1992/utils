package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 给本机 HTTPS 容器用的服务端证书：根 CA 直接签，SAN 就是给的 DNS 名与 IP，只用于服务端认证。
 */
class TestPkiTlsServerTest {

    /** X.509 SAN 的类型号（RFC 5280 GeneralName）：2 是 DNS 名，7 是 IP 地址。 */
    private static final int DNS = 2;

    private static final int IP = 7;

    private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";

    private final TestPki pki = TestPki.create("github-dev");

    @Test
    void rootSignsServerCertificateForLocalhost() throws Exception {
        TestPki.IssuedIdentity server = pki.issueTlsServer(List.of("localhost"), List.of("127.0.0.1"));
        X509Certificate leaf = server.chain().getFirst();

        assertThat(leaf.getIssuerX500Principal()).isEqualTo(pki.root().getSubjectX500Principal());
        assertThatCode(() -> leaf.verify(pki.root().getPublicKey())).as("用根公钥验签").doesNotThrowAnyException();
        assertThat(leaf.getSubjectAlternativeNames()).containsExactlyInAnyOrder(List.of(DNS, "localhost"), List.of(IP, "127.0.0.1"));
        assertThat(leaf.getExtendedKeyUsage()).containsExactly(SERVER_AUTH);
        assertThat(leaf.getBasicConstraints()).as("不是 CA").isEqualTo(-1);
        assertThat(leaf.getNotBefore()).isEqualTo(pki.root().getNotBefore());
        assertThat(leaf.getNotAfter()).isEqualTo(pki.root().getNotAfter());
        assertThat(server.privateKey().getFormat()).isEqualTo("PKCS#8");
    }

    @Test
    void pkixAcceptsChainWithRootAsTrustAnchor() throws Exception {
        TestPki.IssuedIdentity server = pki.issueTlsServer(List.of("localhost"), List.of("127.0.0.1"));
        CertPath path = CertificateFactory.getInstance("X.509").generateCertPath(server.chain());
        PKIXParameters parameters = new PKIXParameters(Set.of(new TrustAnchor(pki.root(), null)));
        parameters.setRevocationEnabled(false);

        assertThat(server.chain()).hasSize(1);
        assertThatCode(() -> CertPathValidator.getInstance("PKIX").validate(path, parameters)).doesNotThrowAnyException();
    }
}
