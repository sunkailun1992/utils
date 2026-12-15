package com.kellen.security.identity.openbao;

import com.kellen.security.identity.CertificateAuthorityException;
import com.kellen.security.identity.CertificateSigningRequests;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.IdentityFileStore;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentityValidator;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.util.Base64URL;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.ClientCertificateAuthentication;
import org.springframework.vault.authentication.ClientCertificateAuthenticationOptions;
import org.springframework.vault.client.VaultClients;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.Policy;
import org.springframework.vault.support.VaultCertificateRequest;
import org.springframework.vault.support.VaultInitializationRequest;
import org.springframework.vault.support.VaultInitializationResponse;
import org.springframework.vault.support.VaultMount;
import org.springframework.vault.support.VaultToken;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.kellen.security.identity.CertificateAuthorityException.Reason.LOGIN_DENIED;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.SIGN_DENIED;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.UNREACHABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对真实 OpenBao 跑证书认证、AppRole 与 PKI 签发（设计第一期“测试”第 8 项的本地版）。本机没有 Docker 时跳过，以 CI 为准。
 *
 * <p>镜像按摘要锁定，Task 13 的部署用同一个。容器以非开发模式启动：内存存储、TLS 监听（证书是 TestPki 签的
 * {@code spiffe://github-dev/openbao}），测试里初始化、解封，再按设计配好角色、认证与策略。
 *
 * <p>第三期加 Transit：钥 {@code fleet-txn-token} 为 {@code ecdsa-p256}、不可导出；证书认证角色 {@code user-tts} 的策略只能用这把钥签名
 * 与读公钥（计划取舍 3、4）。{@code rotate} 是否适用于 {@code ecdsa-p256}、读各版本公钥是否要求可导出，由这里的用例实测。
 */
@Tag("openbao")
@Testcontainers(disabledWithoutDocker = true)
class OpenBaoContainerIT {

    static final DockerImageName IMAGE = DockerImageName.parse(
            "openbao/openbao:2.7.3@sha256:ba4b133eb9586630024e71a617e66f37f29cc3534cdd46a6233e098ceded8dc9");

    static final TestPki PKI = TestPki.create("github-dev");

    static final TestPki.IssuedIdentity SERVER = PKI.issue("openbao", Duration.ofDays(1));

    static final String CONFIG = """
            storage "inmem" {}
            listener "tcp" {
              address       = "0.0.0.0:8200"
              tls_cert_file = "/tmp/tls/cert.pem"
              tls_key_file  = "/tmp/tls/key.pem"
            }
            disable_mlock = true
            """;

    @Container
    static final GenericContainer<?> OPENBAO = new GenericContainer<>(IMAGE)
            .withCreateContainerCmdModifier(command -> command.withEntrypoint("bao"))
            .withCommand("server", "-config=/tmp/server.hcl")
            .withCopyToContainer(Transferable.of(CONFIG), "/tmp/server.hcl")
            .withCopyToContainer(Transferable.of(pem(SERVER.chain()), 0644), "/tmp/tls/cert.pem")
            .withCopyToContainer(Transferable.of(keyPem(SERVER), 0644), "/tmp/tls/key.pem")
            .withExposedPorts(8200)
            .waitingFor(Wait.forListeningPort());

    static OpenBaoSettings settings;

    static String userRoleId;

    static String userSecretId;

    static VaultTemplate admin;

    @TempDir
    Path root;

    @BeforeAll
    static void configure() {
        settings = settings(SpiffeId.parse("spiffe://github-dev/openbao"));
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.anonymous(settings, List.of(PKI.root()));
        VaultEndpoint endpoint = VaultEndpoint.from(settings.uri());
        VaultTemplate anonymous = new VaultTemplate(endpoint, factory);
        VaultInitializationResponse init = anonymous.opsForSys().initialize(VaultInitializationRequest.create(1, 1));
        anonymous.opsForSys().unseal(init.getKeys().get(0));
        VaultToken rootToken = init.getRootToken();
        admin = new VaultTemplate(endpoint, factory, () -> rootToken);

        admin.opsForSys().mount("pki", VaultMount.builder().type("pki").config(Map.of("max_lease_ttl", "87600h")).build());
        admin.write("pki/config/ca", Map.of("pem_bundle", new String(PKI.intermediatePemBundle(), StandardCharsets.US_ASCII)));
        for (String service : List.of("user", "rag")) {
            admin.write("pki/roles/" + service, Map.ofEntries(
                    Map.entry("allowed_uri_sans", "spiffe://github-dev/" + service),
                    Map.entry("allowed_domains", List.of(service, service + ".github-dev.internal")),
                    Map.entry("allow_bare_domains", true),
                    Map.entry("allow_subdomains", false),
                    Map.entry("allow_ip_sans", false),
                    Map.entry("key_type", "ec"),
                    Map.entry("key_bits", 256),
                    Map.entry("ttl", "24h"),
                    Map.entry("max_ttl", "24h"),
                    Map.entry("server_flag", true),
                    Map.entry("client_flag", true)));
            admin.opsForSys().createOrUpdatePolicy(service + "-sign",
                    Policy.of(Policy.Rule.builder().path("pki/sign/" + service).capabilities("update").build()));
        }
        admin.opsForSys().authMount("cert", VaultMount.create("cert"));
        admin.write("auth/cert/certs/user", Map.of("certificate", pem(List.of(PKI.root())),
                "allowed_uri_sans", "spiffe://github-dev/user", "token_policies", "user-sign", "token_ttl", "5m"));
        admin.opsForSys().authMount("approle", VaultMount.create("approle"));
        admin.write("auth/approle/role/user", Map.of("token_policies", "user-sign", "token_ttl", "5m"));
        userRoleId = String.valueOf(admin.read("auth/approle/role/user/role-id").getRequiredData().get("role_id"));
        userSecretId = String.valueOf(admin.write("auth/approle/role/user/secret-id", Map.of())
                .getRequiredData().get("secret_id"));

        admin.opsForSys().mount("transit", VaultMount.create("transit"));
        admin.write("transit/keys/fleet-txn-token", Map.of("type", "ecdsa-p256"));
        admin.write("transit/keys/other-key", Map.of("type", "ecdsa-p256"));
        admin.opsForSys().createOrUpdatePolicy("user-tts", Policy.of(
                Policy.Rule.builder().path("transit/sign/fleet-txn-token").capabilities("update").build(),
                Policy.Rule.builder().path("transit/keys/fleet-txn-token").capabilities("read").build()));
        admin.write("auth/cert/certs/user-tts", Map.of("certificate", pem(List.of(PKI.root())),
                "allowed_uri_sans", "spiffe://github-dev/user", "token_policies", "user-tts",
                "token_ttl", "15m", "token_max_ttl", "1h"));
    }

    @Test
    void transitJwsSignatureIsRawEs256ThatNimbusVerifies() throws Exception {
        byte[] input = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ0In0".getBytes(StandardCharsets.US_ASCII);
        try (OpenBaoTransit transit = userTts()) {
            byte[] signature = transit.signJws("fleet-txn-token", 1, input);

            assertThat(signature).hasSize(64);
            ECPublicKey v1 = transit.readKey("fleet-txn-token").versions().get(1).publicKey();
            assertThat(new ECDSAVerifier(v1).verify(new JWSHeader(JWSAlgorithm.ES256), input, Base64URL.encode(signature))).isTrue();
        }
    }

    @Test
    void rotateWorksForEcdsaP256AndReadKeyListsEveryVersionWithoutExportable() throws Exception {
        admin.write("transit/keys/fleet-txn-token/rotate", null);
        byte[] input = "eyJhbGciOiJFUzI1NiJ9.eyJ2IjoyfQ".getBytes(StandardCharsets.US_ASCII);

        try (OpenBaoTransit transit = userTts()) {
            TransitKey key = transit.readKey("fleet-txn-token");

            assertThat(key.latestVersion()).isEqualTo(2);
            assertThat(key.versions()).containsOnlyKeys(1, 2);
            assertThat(key.versions().values()).allSatisfy(version -> {
                assertThat(version.publicKey()).isNotNull();
                assertThat(version.createdAt()).isNotNull();
            });
            assertThat(key.versions().get(2).createdAt()).isAfterOrEqualTo(key.versions().get(1).createdAt());
            byte[] signature = transit.signJws("fleet-txn-token", 2, input);
            assertThat(new ECDSAVerifier(key.versions().get(2).publicKey())
                    .verify(new JWSHeader(JWSAlgorithm.ES256), input, Base64URL.encode(signature))).isTrue();
        }
        assertThat(admin.read("transit/keys/fleet-txn-token").getRequiredData().get("exportable")).isEqualTo(false);
    }

    @Test
    void userTtsPolicyOnlySignsAndReadsItsOwnKey() throws Exception {
        byte[] input = "e30.e30".getBytes(StandardCharsets.US_ASCII);
        try (OpenBaoTransit transit = userTts()) {
            assertThatThrownBy(() -> transit.signJws("other-key", 1, input))
                    .isInstanceOf(TransitUnavailableException.class).hasMessageContaining("403");
            assertThatThrownBy(() -> transit.readKey("other-key"))
                    .isInstanceOf(TransitUnavailableException.class).hasMessageContaining("403");
        }

        WorkloadIdentity user = new FakeIdentitySource(PKI, "user").current();
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.forCertificateLogin(settings, user);
        try {
            VaultEndpoint endpoint = VaultEndpoint.from(settings.uri());
            VaultToken token = new ClientCertificateAuthentication(ClientCertificateAuthenticationOptions.builder()
                    .role("user-tts").build(), VaultClients.createRestTemplate(endpoint, factory)).login();
            VaultTemplate tts = new VaultTemplate(endpoint, factory, () -> token);

            assertThatThrownBy(() -> tts.write("transit/keys/fleet-txn-token/rotate", null))
                    .isInstanceOf(VaultException.class).hasMessageContaining("403");
        } finally {
            factory.destroy();
        }
    }

    @Test
    void bootstrapThenRenewWithCertificateLogin() throws Exception {
        IdentityFileStore store = store("user", true);
        OpenBaoCertificateAuthorityClient client = client(store, "user", settings);

        WorkloadIdentity first = client.bootstrap(CertificateSigningRequests.newKeyPair());
        new WorkloadIdentityValidator().validate(first, SpiffeId.forService("github-dev", "user"), Instant.now());
        WorkloadIdentity second = client.renew(first, CertificateSigningRequests.newKeyPair());
        new WorkloadIdentityValidator().validate(second, SpiffeId.forService("github-dev", "user"), Instant.now());

        assertThat(second.privateKey()).isNotEqualTo(first.privateKey());
        assertThat(second.leaf().getSerialNumber()).isNotEqualTo(first.leaf().getSerialNumber());
    }

    @Test
    void cannotSignAnotherServicesRole() throws Exception {
        IdentityFileStore ragStore = store("rag", true);

        assertThatThrownBy(() -> client(ragStore, "rag", settings).bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(SIGN_DENIED);
    }

    @Test
    void csrWithAnotherIdentityIsRejected() {
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.anonymous(settings, List.of(PKI.root()));
        VaultEndpoint endpoint = VaultEndpoint.from(settings.uri());
        VaultToken token = new AppRoleAuthentication(AppRoleAuthenticationOptions.builder()
                .roleId(AppRoleAuthenticationOptions.RoleId.provided(userRoleId))
                .secretId(AppRoleAuthenticationOptions.SecretId.provided(userSecretId))
                .build(), VaultClients.createRestTemplate(endpoint, factory)).login();
        KeyPair keys = CertificateSigningRequests.newKeyPair();
        String csrForRag = new String(CertificateSigningRequests.pem(keys, SpiffeId.forService("github-dev", "rag"),
                "rag.github-dev.internal", "rag"), StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> new VaultTemplate(endpoint, factory, () -> token).opsForPki("pki")
                .signCertificateRequest("user", csrForRag, VaultCertificateRequest.builder().commonName("rag")
                        .withUriSubjectAltName("spiffe://github-dev/rag").withAltName("rag.github-dev.internal").build()))
                .isInstanceOf(VaultException.class);
    }

    @Test
    void expiredCertificateCannotLogIn() throws Exception {
        TestPki.IssuedIdentity expired = PKI.issue("user", Instant.now().minus(Duration.ofDays(2)),
                Instant.now().minus(Duration.ofDays(1)));
        WorkloadIdentity identity = new WorkloadIdentity(SpiffeId.forService("github-dev", "user"), expired.chain(),
                expired.privateKey(), List.of(PKI.root()));

        // 监听器只请求、不校验客户端证书（生产模板同样如此，AppRole 首登不带客户端证书），过期证书由证书认证拒绝；OpenBao 把证书
        // 校验失败当服务端错误回 500，客户端按 5xx 归为 UNREACHABLE，说明里带 OpenBao 的原话。签不出证书
        assertThatThrownBy(() -> client(store("user", false), "user", settings).renew(identity, CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).hasMessageContaining("certificate has expired")
                .extracting("reason").isEqualTo(UNREACHABLE);
    }

    @Test
    void serverWithTheWrongIdentityIsRefused() throws Exception {
        OpenBaoSettings wrong = settings(SpiffeId.parse("spiffe://github-dev/other"));

        assertThatThrownBy(() -> client(store("user", true), "user", wrong).bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(UNREACHABLE);
    }

    private IdentityFileStore store(String service, boolean withUserAppRole) throws Exception {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", service);
        PKI.writeBundle(store.bundleFile());
        if (withUserAppRole) {
            Files.createDirectories(store.appRoleFile().getParent());
            Files.writeString(store.appRoleFile(), "{\"role_id\":\"" + userRoleId + "\",\"secret_id\":\"" + userSecretId + "\"}");
            Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-------"));
        }
        return store;
    }

    private static OpenBaoCertificateAuthorityClient client(IdentityFileStore store, String service, OpenBaoSettings settings) {
        return new OpenBaoCertificateAuthorityClient(settings, store, SpiffeId.forService("github-dev", service),
                service + ".github-dev.internal", service, rootSha256());
    }

    private static String rootSha256() {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(PKI.root().getEncoded()));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 经公开入口以 user 的证书登录 {@code user-tts}：服务器身份取缺省的 {@code spiffe://github-dev/openbao}，Transit 挂载点取缺省值。 */
    private static OpenBaoTransit userTts() {
        IdentityProperties properties = new IdentityProperties();
        properties.getOpenbao().setUri(settings.uri());
        return OpenBaoTransit.login(properties, new FakeIdentitySource(PKI, "user"), "user-tts", new SimpleMeterRegistry());
    }

    private static OpenBaoSettings settings(SpiffeId serverIdentity) {
        return new OpenBaoSettings(URI.create("https://" + OPENBAO.getHost() + ":" + OPENBAO.getMappedPort(8200)), "pki",
                "cert", "approle", serverIdentity, Duration.ofSeconds(5), Duration.ofSeconds(10));
    }

    private static String pem(List<java.security.cert.X509Certificate> certificates) {
        return new String(com.kellen.security.identity.Pem.encodeCertificates(certificates), StandardCharsets.US_ASCII);
    }

    private static String keyPem(TestPki.IssuedIdentity identity) {
        return new String(com.kellen.security.identity.Pem.encodePrivateKey(identity.privateKey()), StandardCharsets.US_ASCII);
    }
}
