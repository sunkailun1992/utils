package com.kellen.security.identity.openbao;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import org.junit.jupiter.api.Test;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 连 OpenBao 时按信任包与 SPIFFE 身份核对服务器（设计第一期第 2 节），不做主机名校验。
 */
class SpiffeServerTrustManagerTest {

    private final TestPki pki = TestPki.create("github-dev");

    private final SpiffeServerTrustManager trustManager =
            new SpiffeServerTrustManager(List.of(pki.root()), SpiffeId.parse("spiffe://github-dev/openbao"));

    @Test
    void acceptsTheExpectedServerIdentity() {
        assertThatCode(() -> trustManager.checkServerTrusted(chain(pki.issue("openbao", Duration.ofHours(1))), "ECDHE_ECDSA"))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsAnotherIdentityAnotherRootOrTwoUris() {
        assertThatThrownBy(() -> trustManager.checkServerTrusted(chain(pki.issue("user", Duration.ofHours(1))), "ECDHE_ECDSA"))
                .isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> trustManager.checkServerTrusted(
                chain(pki.otherRoot().issue("openbao", Duration.ofHours(1))), "ECDHE_ECDSA"))
                .isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> trustManager.checkServerTrusted(chain(pki.issueWithUris("openbao",
                List.of("spiffe://github-dev/openbao", "spiffe://github-dev/user"))), "ECDHE_ECDSA"))
                .isInstanceOf(CertificateException.class);
    }

    @Test
    void neverActsAsAServerSideTrustManager() {
        assertThatThrownBy(() -> trustManager.checkClientTrusted(chain(pki.issue("openbao", Duration.ofHours(1))), "EC"))
                .isInstanceOf(CertificateException.class);
    }

    private static X509Certificate[] chain(TestPki.IssuedIdentity identity) {
        return identity.chain().toArray(X509Certificate[]::new);
    }
}
