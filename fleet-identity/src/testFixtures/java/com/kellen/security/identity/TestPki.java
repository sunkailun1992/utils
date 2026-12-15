package com.kellen.security.identity;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.GeneralSubtree;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.NameConstraints;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;

/**
 * 测试用的两级 PKI：根 CA 加中间 CA，中间 CA 带名字约束（URI 只许本信任域，DNS 只许 {@code <信任域>.internal}），
 * 按设计第一期第 1 节的格式签发服务证书。私钥只在内存里，测试结束即丢弃，不写进仓库。
 */
public final class TestPki {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 测试 CA 的有效期固定，测试结果不随真实时间变化。 */
    private static final Instant CA_NOT_BEFORE = Instant.parse("2000-01-01T00:00:00Z");

    private static final Instant CA_NOT_AFTER = Instant.parse("2099-12-31T23:59:59Z");

    private final String trustDomain;

    private final KeyPair rootKeys;

    private final X509Certificate root;

    private final KeyPair intermediateKeys;

    private final X509Certificate intermediate;

    private TestPki(String trustDomain) {
        this.trustDomain = trustDomain;
        this.rootKeys = newKeyPair();
        this.root = sign(new X500Name("CN=" + trustDomain + " test root"), rootKeys, null, null,
                CA_NOT_BEFORE, CA_NOT_AFTER, Usage.ROOT, null);
        this.intermediateKeys = newKeyPair();
        this.intermediate = sign(new X500Name("CN=" + trustDomain + " test intermediate"), intermediateKeys,
                root, rootKeys.getPrivate(), CA_NOT_BEFORE, CA_NOT_AFTER, Usage.INTERMEDIATE, null);
    }

    /**
     * 新建一套根 CA 与中间 CA。
     *
     * @param trustDomain 信任域
     * @return 测试 PKI
     */
    public static TestPki create(String trustDomain) {
        return new TestPki(trustDomain);
    }

    /**
     * 另一套根，用于“别的根签的证书”。
     *
     * @return 同一信任域、不同根的测试 PKI
     */
    public TestPki otherRoot() {
        return new TestPki(trustDomain);
    }

    /**
     * 根证书，即信任包。
     *
     * @return 根证书
     */
    public X509Certificate root() {
        return root;
    }

    /**
     * 签发服务证书，从五分钟前开始生效。
     *
     * @param serviceName 服务名
     * @param lifetime    有效期
     * @return 证书链与私钥
     */
    public IssuedIdentity issue(String serviceName, Duration lifetime) {
        Instant notBefore = Instant.now().minus(Duration.ofMinutes(5));
        return issue(serviceName, notBefore, notBefore.plus(lifetime));
    }

    /**
     * 签发服务证书：CN 为服务名，恰好一个 URI SAN {@code spiffe://<信任域>/<服务名>}，一个 DNS SAN
     * {@code <服务名>.<信任域>.internal}。
     *
     * @param serviceName 服务名
     * @param notBefore   生效时间
     * @param notAfter    到期时间
     * @return 证书链与私钥
     */
    public IssuedIdentity issue(String serviceName, Instant notBefore, Instant notAfter) {
        return issueWithNames(serviceName, List.of("spiffe://" + trustDomain + "/" + serviceName),
                List.of(serviceName + "." + trustDomain + ".internal"), notBefore, notAfter);
    }

    /**
     * 签发只带指定 URI SAN 的证书；另带一个本域内的 DNS SAN {@code <CN>.<信任域>.internal}，让名字约束只由 URI 决定。
     *
     * @param commonName CN
     * @param uris       URI SAN，可以为空
     * @return 证书链与私钥
     */
    public IssuedIdentity issueWithUris(String commonName, List<String> uris) {
        Instant notBefore = Instant.now().minus(Duration.ofMinutes(5));
        return issueWithNames(commonName, uris, List.of(commonName + "." + trustDomain + ".internal"),
                notBefore, notBefore.plus(Duration.ofHours(24)));
    }

    /**
     * 签发带指定 URI SAN 与 DNS SAN 的证书。
     *
     * @param commonName CN
     * @param uris       URI SAN
     * @param dnsNames   DNS SAN
     * @param notBefore  生效时间
     * @param notAfter   到期时间
     * @return 证书链与私钥
     */
    public IssuedIdentity issueWithNames(String commonName, List<String> uris, List<String> dnsNames,
                                         Instant notBefore, Instant notAfter) {
        return issueWithNames(commonName, uris, dnsNames, notBefore, notAfter, newKeyPair());
    }

    /**
     * 用调用方给的密钥对签发服务证书，供假签发方按身份来源生成的新密钥出证。
     *
     * @param serviceName 服务名
     * @param keyPair     密钥对
     * @param notBefore   生效时间
     * @param notAfter    到期时间
     * @return 证书链与私钥
     */
    public IssuedIdentity issue(String serviceName, KeyPair keyPair, Instant notBefore, Instant notAfter) {
        return issueWithNames(serviceName, List.of("spiffe://" + trustDomain + "/" + serviceName),
                List.of(serviceName + "." + trustDomain + ".internal"), notBefore, notAfter, keyPair);
    }

    /**
     * 只按公钥签证书（模拟签发方按证书请求出证）：CN 为服务名，标准的 URI SAN 与 DNS SAN。
     *
     * @param serviceName 服务名
     * @param publicKey   证书请求里的公钥
     * @param notBefore   生效时间
     * @param notAfter    到期时间
     * @return 证书链，叶子在前
     */
    public List<X509Certificate> certify(String serviceName, java.security.PublicKey publicKey, Instant notBefore,
                                         Instant notAfter) {
        GeneralNames names = new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.uniformResourceIdentifier, "spiffe://" + trustDomain + "/" + serviceName),
                new GeneralName(GeneralName.dNSName, serviceName + "." + trustDomain + ".internal")});
        X509Certificate leaf = sign(new X500Name("CN=" + serviceName), new KeyPair(publicKey, null), intermediate,
                intermediateKeys.getPrivate(), notBefore, notAfter, Usage.LEAF, names);
        return List.of(leaf, intermediate);
    }

    /**
     * 中间 CA 证书。
     *
     * @return 中间 CA 证书
     */
    public X509Certificate intermediate() {
        return intermediate;
    }

    /**
     * 给本机 HTTPS 服务（如容器里的 Keycloak）签服务端证书：根 CA 直接签（中间 CA 的名字约束只许本信任域的名字，签不了
     * {@code localhost} 与 IP），SAN 就是给的 DNS 名与 IP，扩展用途只有服务端认证，有效期与根证书相同（测试结果不随真实时间变化）。
     * 链里只有叶子证书，客户端以根证书为信任锚。
     *
     * @param dnsNames    DNS SAN，第一个也作 CN
     * @param ipAddresses IP SAN（字面地址），没有 DNS 名时第一个作 CN
     * @return 证书链（只有叶子）与 PKCS#8 私钥
     */
    public IssuedIdentity issueTlsServer(List<String> dnsNames, List<String> ipAddresses) {
        if (dnsNames.isEmpty() && ipAddresses.isEmpty()) {
            throw new IllegalArgumentException("服务端证书至少要有一个 DNS 名或 IP");
        }
        List<GeneralName> names = new ArrayList<>();
        dnsNames.forEach(dns -> names.add(new GeneralName(GeneralName.dNSName, dns)));
        ipAddresses.forEach(ip -> names.add(new GeneralName(GeneralName.iPAddress, ip)));
        String commonName = dnsNames.isEmpty() ? ipAddresses.getFirst() : dnsNames.getFirst();
        KeyPair keys = newKeyPair();
        X509Certificate leaf = sign(new X500Name("CN=" + commonName), keys, root, rootKeys.getPrivate(),
                CA_NOT_BEFORE, CA_NOT_AFTER, Usage.TLS_SERVER, new GeneralNames(names.toArray(GeneralName[]::new)));
        return new IssuedIdentity(List.of(leaf), keys.getPrivate(), keys);
    }

    private IssuedIdentity issueWithNames(String commonName, List<String> uris, List<String> dnsNames,
                                          Instant notBefore, Instant notAfter, KeyPair keys) {
        List<GeneralName> names = new ArrayList<>();
        uris.forEach(uri -> names.add(new GeneralName(GeneralName.uniformResourceIdentifier, uri)));
        dnsNames.forEach(dns -> names.add(new GeneralName(GeneralName.dNSName, dns)));
        X509Certificate leaf = sign(new X500Name("CN=" + commonName), keys, intermediate,
                intermediateKeys.getPrivate(), notBefore, notAfter, Usage.LEAF,
                names.isEmpty() ? null : new GeneralNames(names.toArray(GeneralName[]::new)));
        return new IssuedIdentity(List.of(leaf, intermediate), keys.getPrivate(), keys);
    }

    /**
     * 把根证书写成信任包文件。
     *
     * @param file 目标文件
     */
    public void writeBundle(Path file) {
        write(file, pem("CERTIFICATE", encoded(root)));
    }

    /**
     * 中间 CA 的证书加私钥（PEM），只给容器测试导入 OpenBao 用。
     *
     * @return PEM 字节
     */
    public byte[] intermediatePemBundle() {
        return (pem("CERTIFICATE", encoded(intermediate)) + pem("PRIVATE KEY", intermediateKeys.getPrivate().getEncoded()))
                .getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * 签发结果。
     *
     * @param chain      叶子在前、中间 CA 在后
     * @param privateKey 叶子的私钥
     * @param keyPair    叶子的密钥对
     */
    public record IssuedIdentity(List<X509Certificate> chain, PrivateKey privateKey, KeyPair keyPair) {

        /**
         * 写出 {@code cert.pem}（证书链）与 {@code key.pem}（PKCS#8 私钥）。
         *
         * @param directory 目录，不存在就建
         */
        public void writeTo(Path directory) {
            StringBuilder chainPem = new StringBuilder();
            chain.forEach(certificate -> chainPem.append(pem("CERTIFICATE", encoded(certificate))));
            write(directory.resolve("cert.pem"), chainPem.toString());
            write(directory.resolve("key.pem"), pem("PRIVATE KEY", privateKey.getEncoded()));
        }
    }

    private enum Usage { ROOT, INTERMEDIATE, LEAF, TLS_SERVER }

    private X509Certificate sign(X500Name subject, KeyPair subjectKeys, X509Certificate issuer, PrivateKey issuerKey,
                                 Instant notBefore, Instant notAfter, Usage usage, GeneralNames subjectAltNames) {
        try {
            JcaX509ExtensionUtils extensions = new JcaX509ExtensionUtils();
            X500Name issuerName = issuer == null ? subject : X500Name.getInstance(issuer.getSubjectX500Principal().getEncoded());
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(issuerName, new BigInteger(64, RANDOM).abs().add(BigInteger.ONE),
                    Date.from(notBefore), Date.from(notAfter), subject, subjectKeys.getPublic());
            builder.addExtension(Extension.subjectKeyIdentifier, false,
                    extensions.createSubjectKeyIdentifier(subjectKeys.getPublic()));
            if (issuer != null) {
                builder.addExtension(Extension.authorityKeyIdentifier, false,
                        extensions.createAuthorityKeyIdentifier(issuer));
            }
            switch (usage) {
                case ROOT -> {
                    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
                    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
                }
                case INTERMEDIATE -> {
                    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
                    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
                    builder.addExtension(Extension.nameConstraints, true, new NameConstraints(new GeneralSubtree[]{
                            new GeneralSubtree(new GeneralName(GeneralName.uniformResourceIdentifier, trustDomain)),
                            new GeneralSubtree(new GeneralName(GeneralName.dNSName, trustDomain + ".internal"))}, null));
                }
                case LEAF -> {
                    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
                    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
                    builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(
                            new KeyPurposeId[]{KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
                    if (subjectAltNames != null) {
                        builder.addExtension(Extension.subjectAlternativeName, false, subjectAltNames);
                    }
                }
                case TLS_SERVER -> {
                    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
                    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
                    builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
                    builder.addExtension(Extension.subjectAlternativeName, false, subjectAltNames);
                }
            }
            PrivateKey signingKey = issuerKey == null ? subjectKeys.getPrivate() : issuerKey;
            return new JcaX509CertificateConverter().getCertificate(
                    builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(signingKey)));
        } catch (Exception e) {
            throw new IllegalStateException("测试证书签发失败", e);
        }
    }

    private static KeyPair newKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("生成测试密钥失败", e);
        }
    }

    private static byte[] encoded(X509Certificate certificate) {
        try {
            return certificate.getEncoded();
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    /** 照登记工具的做法：目录 0700、文件 0600（设计第一期第 2 节）。 */
    private static void write(Path file, String content) {
        try {
            createPrivateDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.US_ASCII);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void createPrivateDirectories(Path directory) throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        createPrivateDirectories(directory.getParent());
        Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }
}
