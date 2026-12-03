package com.kellen.security.identity;

import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 服务在本机生成密钥与证书请求，只把请求交给 OpenBao；请求里恰好一个 URI SAN 与一个 DNS SAN，CN 是服务名。
 */
class CertificateSigningRequestsTest {

    @Test
    void csrCarriesExactlyTheIdentitySans() throws Exception {
        KeyPair keyPair = CertificateSigningRequests.newKeyPair();
        PKCS10CertificationRequest csr = parse(CertificateSigningRequests.pem(keyPair,
                SpiffeId.forService("github-dev", "user"), "user.github-dev.internal", "user"));

        assertThat(csr.isSignatureValid(new JcaContentVerifierProviderBuilder().build(keyPair.getPublic()))).isTrue();
        assertThat(names(csr, GeneralName.uniformResourceIdentifier)).containsExactly("spiffe://github-dev/user");
        assertThat(names(csr, GeneralName.dNSName)).containsExactly("user.github-dev.internal");
        assertThat(csr.getSubject().toString()).isEqualTo("CN=user");
        assertThat(((ECPublicKey) keyPair.getPublic()).getParams().getCurve().getField().getFieldSize()).isEqualTo(256);
    }

    @Test
    void everyCallGeneratesANewKey() {
        assertThat(CertificateSigningRequests.newKeyPair().getPublic())
                .isNotEqualTo(CertificateSigningRequests.newKeyPair().getPublic());
    }

    private static PKCS10CertificationRequest parse(byte[] pem) throws Exception {
        try (PEMParser parser = new PEMParser(new StringReader(new String(pem, StandardCharsets.US_ASCII)))) {
            return (PKCS10CertificationRequest) parser.readObject();
        }
    }

    private static List<String> names(PKCS10CertificationRequest csr, int type) {
        Extensions extensions = Extensions.getInstance(
                csr.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest)[0].getAttrValues().getObjectAt(0));
        GeneralNames names = GeneralNames.fromExtensions(extensions, Extension.subjectAlternativeName);
        return Arrays.stream(names.getNames()).filter(n -> n.getTagNo() == type).map(n -> n.getName().toString()).toList();
    }
}
