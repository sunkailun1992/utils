package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.PKIXReason;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 测试证书照设计第一期第 1 节的证书格式签发；中间 CA 的名字约束要能被 JDK 的证书路径校验认出来。
 */
class TestPkiTest {

    @Test
    void issuedLeafMatchesTheSpecProfile() throws Exception {
        TestPki pki = TestPki.create("github-dev");
        X509Certificate leaf = pki.issue("user", Duration.ofHours(24)).chain().get(0);
        assertThat(leaf.getSubjectX500Principal().getName()).isEqualTo("CN=user");
        assertThat(leaf.getSubjectAlternativeNames()).extracting(n -> String.valueOf(n.get(1)))
                .containsExactlyInAnyOrder("spiffe://github-dev/user", "user.github-dev.internal");
        assertThat(leaf.getExtendedKeyUsage()).containsExactlyInAnyOrder("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2");
        assertThat(leaf.getKeyUsage()[0]).isTrue();
        assertThat(((ECPublicKey) leaf.getPublicKey()).getParams().getCurve().getField().getFieldSize()).isEqualTo(256);
    }

    @Test
    void jdkEnforcesTheTrustDomainNameConstraints() {
        TestPki pki = TestPki.create("github-dev");
        assertThatCode(() -> pkixValidate(pki, pki.issue("user", Duration.ofHours(24)))).doesNotThrowAnyException();
        assertThatThrownBy(() -> pkixValidate(pki, pki.issueWithUris("x", List.of("spiffe://other-domain/x"))))
                .isInstanceOf(CertPathValidatorException.class)
                .extracting(e -> ((CertPathValidatorException) e).getReason()).isEqualTo(PKIXReason.INVALID_NAME);
    }

    private static void pkixValidate(TestPki pki, TestPki.IssuedIdentity identity) throws Exception {
        PKIXParameters parameters = new PKIXParameters(Set.of(new TrustAnchor(pki.root(), null)));
        parameters.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(
                CertificateFactory.getInstance("X.509").generateCertPath(identity.chain()), parameters);
    }
}
