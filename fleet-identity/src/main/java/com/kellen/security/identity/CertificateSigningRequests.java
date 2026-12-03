package com.kellen.security.identity;

import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

/**
 * 服务在本机生成密钥与 PKCS#10 证书请求，只把请求交给 OpenBao，私钥不出本机（设计第一期第 2 节）。
 */
public final class CertificateSigningRequests {

    private CertificateSigningRequests() {
    }

    /**
     * 生成新的密钥对，每次续期都调用一次。
     *
     * @return 新的 EC P-256 密钥对
     */
    public static KeyPair newKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("生成 EC P-256 密钥失败", e);
        }
    }

    /**
     * 证书请求：CN 为服务名，扩展请求里恰好一个 URI SAN（身份）与一个 DNS SAN，用 {@code SHA256withECDSA} 签名。
     *
     * @param keyPair    新密钥对
     * @param id         身份
     * @param dnsName    DNS 名，例如 {@code user.github-dev.internal}
     * @param commonName CN，即服务名
     * @return {@code CERTIFICATE REQUEST} PEM
     */
    public static byte[] pem(KeyPair keyPair, SpiffeId id, String dnsName, String commonName) {
        try {
            X500Name subject = new X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, commonName).build();
            ExtensionsGenerator extensions = new ExtensionsGenerator();
            extensions.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                    new GeneralName(GeneralName.uniformResourceIdentifier, id.toString()),
                    new GeneralName(GeneralName.dNSName, dnsName)}));
            byte[] der = new JcaPKCS10CertificationRequestBuilder(subject, keyPair.getPublic())
                    .addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, extensions.generate())
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.getPrivate()))
                    .getEncoded();
            String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
            return ("-----BEGIN CERTIFICATE REQUEST-----\n" + body + "\n-----END CERTIFICATE REQUEST-----\n")
                    .getBytes(StandardCharsets.US_ASCII);
        } catch (IOException | OperatorCreationException e) {
            throw new IllegalStateException("生成证书请求失败", e);
        }
    }
}
