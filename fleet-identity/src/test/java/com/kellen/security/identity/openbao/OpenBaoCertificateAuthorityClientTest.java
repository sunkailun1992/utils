package com.kellen.security.identity.openbao;

import com.kellen.security.identity.CertificateAuthorityException;
import com.kellen.security.identity.CertificateSigningRequests;
import com.kellen.security.identity.IdentityFileStore;
import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.InvalidWorkloadIdentityException;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentity;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.StringReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.kellen.security.identity.CertificateAuthorityException.Reason.LOGIN_DENIED;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.NO_BOOTSTRAP_CREDENTIAL;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.SIGN_DENIED;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.UNREACHABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * OpenBao 客户端对着一个模拟 OpenBao 的 HTTPS 服务端：服务器证书是 {@code spiffe://github-dev/openbao}，会要客户端证书。
 * 证书认证续期要出示当前证书；AppRole 取证不出示证书；签发请求带身份与 {@code exclude_cn_from_sans}；用完吊销令牌。
 */
class OpenBaoCertificateAuthorityClientTest {

    private static final SpiffeId USER = SpiffeId.forService("github-dev", "user");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TestPki pki = TestPki.create("github-dev");

    private final MockWebServer server = new MockWebServer();

    private final FakeOpenBao openBao = new FakeOpenBao();

    @TempDir
    Path root;

    private IdentityFileStore store;

    @BeforeEach
    void start() throws Exception {
        store = new IdentityFileStore(root, "github-dev", "user");
        pki.writeBundle(store.bundleFile());
        server.useHttps(FakeOpenBaoTls.serverContext(pki).getSocketFactory());
        server.requestClientAuth();
        server.setDispatcher(openBao);
        server.start(InetAddress.getLoopbackAddress(), 0);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void renewLogsInWithTheCurrentCertificateAndSignsTheNewKey() throws Exception {
        WorkloadIdentity current = identity(pki.issue("user", Duration.ofHours(24)));
        KeyPair next = CertificateSigningRequests.newKeyPair();

        WorkloadIdentity renewed = client().renew(current, next);

        assertThat(openBao.paths()).containsExactly("/v1/auth/cert/login", "/v1/pki/sign/user", "/v1/auth/token/revoke-self");
        RecordedRequest login = openBao.request("/v1/auth/cert/login");
        assertThat(login.getHandshake().peerCertificates()).first().isEqualTo(current.leaf());
        assertThat(json(login).path("name").asString()).isEqualTo("user");

        RecordedRequest sign = openBao.request("/v1/pki/sign/user");
        assertThat(sign.getHeaders().get("X-Vault-Token")).isEqualTo("t-cert");
        JsonNode body = json(sign);
        assertThat(body.path("common_name").asString()).isEqualTo("user");
        assertThat(body.path("alt_names").asString()).isEqualTo("user.github-dev.internal");
        assertThat(body.path("uri_sans").asString()).isEqualTo("spiffe://github-dev/user");
        assertThat(body.path("format").asString()).isEqualTo("pem");
        assertThat(body.path("exclude_cn_from_sans").asBoolean()).isTrue();
        assertThat(body.path("ttl").asString()).matches("86400s?");
        PKCS10CertificationRequest csr = csr(body.path("csr").asString());
        assertThat(names(csr, GeneralName.uniformResourceIdentifier)).containsExactly("spiffe://github-dev/user");
        assertThat(names(csr, GeneralName.dNSName)).containsExactly("user.github-dev.internal");
        assertThat(new JcaPKCS10CertificationRequest(csr).getPublicKey()).isEqualTo(next.getPublic());
        assertThat(openBao.request("/v1/auth/token/revoke-self").getHeaders().get("X-Vault-Token")).isEqualTo("t-cert");

        assertThat(renewed.id()).isEqualTo(USER);
        assertThat(renewed.privateKey()).isEqualTo(next.getPrivate());
        assertThat(renewed.leaf().getPublicKey()).isEqualTo(next.getPublic());
        assertThat(renewed.chain()).hasSize(2).last().isEqualTo(pki.intermediate());
        assertThat(renewed.trustBundle()).containsExactly(pki.root());
    }

    @Test
    void bootstrapLogsInWithAppRoleWithoutAClientCertificate() throws Exception {
        writeAppRole("r-1", "s-1");

        WorkloadIdentity issued = client().bootstrap(CertificateSigningRequests.newKeyPair());

        RecordedRequest login = openBao.request("/v1/auth/approle/login");
        assertThat(login.getHandshake().peerCertificates()).isEmpty();
        assertThat(json(login).path("role_id").asString()).isEqualTo("r-1");
        assertThat(json(login).path("secret_id").asString()).isEqualTo("s-1");
        assertThat(openBao.request("/v1/pki/sign/user").getHeaders().get("X-Vault-Token")).isEqualTo("t-approle");
        assertThat(openBao.paths()).endsWith("/v1/auth/token/revoke-self");
        assertThat(issued.trustBundle()).containsExactly(pki.root());
    }

    @Test
    void bootstrapWithoutCredentialFailsWithReason() {
        assertThatThrownBy(() -> client().bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(NO_BOOTSTRAP_CREDENTIAL);
        assertThat(server.getRequestCount()).isZero();
    }

    /** 运行中证书过期改用 AppRole 时，信任包从磁盘重读：与配置的指纹不符就不连 OpenBao，免得把 AppRole 凭据交给换过根证书的一端。 */
    @Test
    void bootstrapRefusesABundleThatNoLongerMatchesTheConfiguredFingerprintBeforeConnecting() throws Exception {
        writeAppRole("r-1", "s-1");
        pki.otherRoot().writeBundle(store.bundleFile());

        assertThatThrownBy(() -> client().bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(InvalidWorkloadIdentityException.class).extracting("reason")
                .isEqualTo(InvalidWorkloadIdentityException.Reason.BUNDLE_FINGERPRINT_MISMATCH);
        assertThat(server.getRequestCount()).isZero();
    }

    /** Kubernetes 里首次取证：读 Pod 的投射令牌，经 kubernetes 认证登录（角色名缺省为服务名），不出示客户端证书，也不碰 AppRole。 */
    @Test
    void bootstrapLogsInWithTheProjectedServiceAccountTokenWhenConfigured() throws Exception {
        writeAppRole("r-1", "s-1");
        Path token = serviceAccountToken("jwt-1\n");

        WorkloadIdentity issued = kubernetesClient(token).bootstrap(CertificateSigningRequests.newKeyPair());

        assertThat(openBao.paths()).containsExactly("/v1/auth/kubernetes/login", "/v1/pki/sign/user", "/v1/auth/token/revoke-self");
        RecordedRequest login = openBao.request("/v1/auth/kubernetes/login");
        assertThat(login.getHandshake().peerCertificates()).isEmpty();
        assertThat(json(login).path("role").asString()).isEqualTo("user");
        assertThat(json(login).path("jwt").asString()).isEqualTo("jwt-1");
        assertThat(openBao.request("/v1/pki/sign/user").getHeaders().get("X-Vault-Token")).isEqualTo("t-kubernetes");
        assertThat(issued.trustBundle()).containsExactly(pki.root());
    }

    @Test
    void kubernetesBootstrapUsesTheConfiguredMountAndRole() throws Exception {
        Path token = serviceAccountToken("jwt-1");

        client(null, new OpenBaoSettings.KubernetesLogin("k8s-ci", "user-ci", token)).bootstrap(CertificateSigningRequests.newKeyPair());

        assertThat(json(openBao.request("/v1/auth/k8s-ci/login")).path("role").asString()).isEqualTo("user-ci");
    }

    /** 投射令牌由 kubelet 轮换：每次取证都从文件重读，不留在内存里。 */
    @Test
    void kubernetesBootstrapReadsTheTokenFileEveryTime() throws Exception {
        Path token = serviceAccountToken("jwt-1");
        OpenBaoCertificateAuthorityClient client = kubernetesClient(token);
        client.bootstrap(CertificateSigningRequests.newKeyPair());
        Files.writeString(token, "jwt-2");

        client.bootstrap(CertificateSigningRequests.newKeyPair());

        assertThat(openBao.requests("/v1/auth/kubernetes/login")).extracting(request -> json(request).path("jwt").asString())
                .containsExactly("jwt-1", "jwt-2");
    }

    @Test
    void kubernetesBootstrapWithoutTheTokenFileFailsWithReasonBeforeConnecting() {
        Path missing = root.resolve("no-such-token");

        assertThatThrownBy(() -> kubernetesClient(missing).bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).hasMessageContaining(missing.toString())
                .extracting("reason").isEqualTo(NO_BOOTSTRAP_CREDENTIAL);
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void kubernetesBootstrapWithAnEmptyTokenFileFailsWithReasonBeforeConnecting() throws Exception {
        Path empty = serviceAccountToken(" \n");

        assertThatThrownBy(() -> kubernetesClient(empty).bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).hasMessageContaining(empty.toString())
                .extracting("reason").isEqualTo(NO_BOOTSTRAP_CREDENTIAL);
        assertThat(server.getRequestCount()).isZero();
    }

    /** 同 AppRole：信任包与配置的指纹不符就不连，免得把服务账号令牌交给换过根证书的一端。 */
    @Test
    void kubernetesBootstrapRefusesABundleThatDoesNotMatchTheFingerprintBeforeSendingTheToken() throws Exception {
        Path token = serviceAccountToken("jwt-1");
        pki.otherRoot().writeBundle(store.bundleFile());

        assertThatThrownBy(() -> kubernetesClient(token).bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(InvalidWorkloadIdentityException.class).extracting("reason")
                .isEqualTo(InvalidWorkloadIdentityException.Reason.BUNDLE_FINGERPRINT_MISMATCH);
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void deniedKubernetesLoginIsLoginDeniedAndDoesNotLeakTheToken() throws Exception {
        Path token = serviceAccountToken("jwt-secret-1");
        openBao.denyLogin = true;

        CertificateAuthorityException error = catchThrowableOfType(CertificateAuthorityException.class,
                () -> kubernetesClient(token).bootstrap(CertificateSigningRequests.newKeyPair()));

        assertThat(error.reason()).isEqualTo(LOGIN_DENIED);
        for (Throwable t = error; t != null; t = t.getCause()) {
            assertThat(String.valueOf(t.getMessage())).doesNotContain("jwt-secret-1");
        }
    }

    @Test
    void kubernetesTokenNeverReachesDebugLogs() throws Exception {
        Path token = serviceAccountToken("jwt-secret-debug");
        ch.qos.logback.classic.Logger spring = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework");
        ch.qos.logback.classic.Level previous = spring.getLevel();
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        spring.setLevel(ch.qos.logback.classic.Level.DEBUG);
        spring.addAppender(appender);
        try {
            kubernetesClient(token).bootstrap(CertificateSigningRequests.newKeyPair());
        } finally {
            spring.detachAppender(appender);
            spring.setLevel(previous);
        }

        assertThat(appender.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("Writing"))
                .noneMatch(line -> line.contains("jwt-secret-debug"));
    }

    /** 共用一台 OpenBao 的第二个环境放在自己的命名空间里：证书登录、签发、吊销都带 X-Vault-Namespace。 */
    @Test
    void namespaceIsSentOnCertificateLoginSigningAndRevocation() throws Exception {
        WorkloadIdentity current = identity(pki.issue("user", Duration.ofHours(24)));

        client("github-test", null).renew(current, CertificateSigningRequests.newKeyPair());

        assertThat(openBao.paths()).containsExactly("/v1/auth/cert/login", "/v1/pki/sign/user", "/v1/auth/token/revoke-self");
        assertThat(openBao.headers("X-Vault-Namespace")).containsExactly("github-test", "github-test", "github-test");
    }

    @Test
    void namespaceIsSentOnBootstrapToo() throws Exception {
        Path token = serviceAccountToken("jwt-1");

        client("github-test", new OpenBaoSettings.KubernetesLogin("kubernetes", null, token))
                .bootstrap(CertificateSigningRequests.newKeyPair());

        assertThat(openBao.paths()).containsExactly("/v1/auth/kubernetes/login", "/v1/pki/sign/user", "/v1/auth/token/revoke-self");
        assertThat(openBao.headers("X-Vault-Namespace")).containsExactly("github-test", "github-test", "github-test");
    }

    @Test
    void noNamespaceHeaderUnlessConfigured() throws Exception {
        writeAppRole("r-1", "s-1");

        client().bootstrap(CertificateSigningRequests.newKeyPair());

        assertThat(openBao.headers("X-Vault-Namespace")).hasSize(3).containsOnlyNulls();
    }

    @Test
    void deniedLoginIsLoginDeniedAndDoesNotLeakSecrets() throws Exception {
        writeAppRole("r-1", "s-secret-1");
        openBao.denyLogin = true;

        CertificateAuthorityException error = catchThrowableOfType(CertificateAuthorityException.class,
                () -> client().bootstrap(CertificateSigningRequests.newKeyPair()));

        assertThat(error.reason()).isEqualTo(LOGIN_DENIED);
        for (Throwable t = error; t != null; t = t.getCause()) {
            assertThat(String.valueOf(t.getMessage())).doesNotContain("s-secret-1");
        }
    }

    /** OpenBao 封存或暂不可用时回 5xx：归为“连不上”，失败分析才会提示查 OpenBao，而不是去重新登记凭据。 */
    @Test
    void serverErrorFromASealedOpenBaoIsUnreachable() throws Exception {
        writeAppRole("r-1", "s-1");
        openBao.sealed = true;

        assertThatThrownBy(() -> client().bootstrap(CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(UNREACHABLE);
        assertThatThrownBy(() -> client().renew(identity(pki.issue("user", Duration.ofHours(24))),
                CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).hasMessageContaining("Vault is sealed")
                .extracting("reason").isEqualTo(UNREACHABLE);
    }

    /**
     * OpenBao 的证书认证把证书校验失败（过期、不链到信任的根）当服务端错误回 500：按 5xx 归类，但说明里要带上 OpenBao 的原话，
     * 不能只剩“可能还没解封”。
     */
    @Test
    void serverErrorKeepsOpenBaosOwnMessage() throws Exception {
        openBao.certificateRejectedAsServerError = true;

        assertThatThrownBy(() -> client().renew(identity(pki.issue("user", Duration.ofHours(24))),
                CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class)
                .hasMessageContaining("OpenBao 返回 500")
                .hasMessageContaining("failed to verify client's certificate: x509: certificate has expired")
                .extracting("reason").isEqualTo(UNREACHABLE);
    }

    /** Spring 的 HTTP 客户端在 DEBUG 下会把请求体写进日志：AppRole 登录体里的 secret_id 不能因此出现在日志里。 */
    @Test
    void appRoleSecretNeverReachesDebugLogs() throws Exception {
        writeAppRole("r-1", "s-secret-debug");
        ch.qos.logback.classic.Logger spring = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework");
        ch.qos.logback.classic.Level previous = spring.getLevel();
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        spring.setLevel(ch.qos.logback.classic.Level.DEBUG);
        spring.addAppender(appender);
        try {
            client().bootstrap(CertificateSigningRequests.newKeyPair());
        } finally {
            spring.detachAppender(appender);
            spring.setLevel(previous);
        }

        assertThat(appender.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("Writing"))
                .noneMatch(line -> line.contains("s-secret-debug"));
    }

    /**
     * 补审：Apache HttpClient 的 DEBUG 日志（wire、headers）会把 OpenBao 的令牌与 secret_id 原样写进日志，它的日志器 utils 管不住；
     * 发现开着就在跟 OpenBao 通信前记一条 WARN，写明风险与排查该看哪里。
     */
    @Test
    void apacheHttpClientDebugLoggingIsWarnedAboutBeforeTalkingToOpenBao() throws Exception {
        writeAppRole("r-1", "s-secret-wire");
        ch.qos.logback.classic.Logger http = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.apache.hc.client5.http");
        ch.qos.logback.classic.Level previous = http.getLevel();
        ch.qos.logback.classic.Logger ours = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OpenBaoCertificateAuthorityClient.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        http.setLevel(ch.qos.logback.classic.Level.DEBUG);
        ours.addAppender(appender);
        try {
            client().bootstrap(CertificateSigningRequests.newKeyPair());
        } finally {
            ours.detachAppender(appender);
            http.setLevel(previous);
        }

        assertThat(appender.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
            assertThat(event.getFormattedMessage()).contains("org.apache.hc.client5.http");
        });
    }

    @Test
    void deniedSigningIsSignDeniedAndTheTokenIsStillRevoked() {
        openBao.denySign = true;

        assertThatThrownBy(() -> client().renew(identity(pki.issue("user", Duration.ofHours(24))),
                CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(SIGN_DENIED);
        assertThat(openBao.paths()).endsWith("/v1/auth/token/revoke-self");
    }

    /**
     * Transit 签名单独设了更短的超时（{@code openbao.transit.*}），领证书仍按全局的连接 5 秒、读 10 秒：
     * 签发接口 600 毫秒才回，比这里给 Transit 的读超时（300 毫秒）长，领证书照样成功。
     */
    @Test
    void issuingKeepsTheGeneralTimeouts() throws Exception {
        IdentityProperties properties = new IdentityProperties();
        properties.getOpenbao().setUri(URI.create("https://127.0.0.1:" + server.getPort()));
        properties.getOpenbao().getTransit().setConnectTimeout(Duration.ofMillis(300));
        properties.getOpenbao().getTransit().setReadTimeout(Duration.ofMillis(300));

        OpenBaoSettings settings = OpenBaoSettings.from(properties.getOpenbao(), "github-dev");
        assertThat(settings.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(settings.readTimeout()).isEqualTo(Duration.ofSeconds(10));

        openBao.signDelay = Duration.ofMillis(600);
        WorkloadIdentity renewed = new OpenBaoCertificateAuthorityClient(settings, store, USER, "user.github-dev.internal", "user",
                rootSha256()).renew(identity(pki.issue("user", Duration.ofHours(24))), CertificateSigningRequests.newKeyPair());

        assertThat(renewed.id()).isEqualTo(USER);
        assertThat(openBao.paths()).containsExactly("/v1/auth/cert/login", "/v1/pki/sign/user", "/v1/auth/token/revoke-self");
    }

    @Test
    void serverWithTheWrongIdentityIsRefused() {
        assertThatThrownBy(() -> client(SpiffeId.parse("spiffe://github-dev/other"))
                .renew(identity(pki.issue("user", Duration.ofHours(24))), CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(UNREACHABLE);
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void unreachableServerIsUnreachable() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        OpenBaoSettings settings = new OpenBaoSettings(URI.create("https://127.0.0.1:" + closedPort), "pki", "cert",
                "approle", SpiffeId.parse("spiffe://github-dev/openbao"), Duration.ofSeconds(2), Duration.ofSeconds(2));
        assertThatThrownBy(() -> new OpenBaoCertificateAuthorityClient(settings, store, USER, "user.github-dev.internal", "user", rootSha256())
                .renew(identity(pki.issue("user", Duration.ofHours(24))), CertificateSigningRequests.newKeyPair()))
                .isInstanceOf(CertificateAuthorityException.class).extracting("reason").isEqualTo(UNREACHABLE);
    }

    private OpenBaoCertificateAuthorityClient client() {
        return client(SpiffeId.parse("spiffe://github-dev/openbao"));
    }

    private OpenBaoCertificateAuthorityClient client(SpiffeId serverIdentity) {
        OpenBaoSettings settings = new OpenBaoSettings(URI.create("https://127.0.0.1:" + server.getPort()), "pki", "cert",
                "approle", serverIdentity, Duration.ofSeconds(5), Duration.ofSeconds(10));
        return new OpenBaoCertificateAuthorityClient(settings, store, USER, "user.github-dev.internal", "user", rootSha256());
    }

    private OpenBaoCertificateAuthorityClient kubernetesClient(Path tokenFile) {
        return client(null, new OpenBaoSettings.KubernetesLogin("kubernetes", null, tokenFile));
    }

    private OpenBaoCertificateAuthorityClient client(String namespace, OpenBaoSettings.KubernetesLogin kubernetes) {
        OpenBaoSettings settings = new OpenBaoSettings(URI.create("https://127.0.0.1:" + server.getPort()), namespace, "pki", "cert",
                "approle", kubernetes, SpiffeId.parse("spiffe://github-dev/openbao"), Duration.ofSeconds(5), Duration.ofSeconds(10));
        return new OpenBaoCertificateAuthorityClient(settings, store, USER, "user.github-dev.internal", "user", rootSha256());
    }

    private Path serviceAccountToken(String content) throws Exception {
        return Files.writeString(root.resolve("token"), content);
    }

    private String rootSha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pki.root().getEncoded()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private WorkloadIdentity identity(TestPki.IssuedIdentity issued) {
        return new WorkloadIdentity(USER, issued.chain(), issued.privateKey(), List.of(pki.root()));
    }

    private void writeAppRole(String roleId, String secretId) throws Exception {
        Files.createDirectories(store.appRoleFile().getParent());
        Files.writeString(store.appRoleFile(), "{\"role_id\":\"" + roleId + "\",\"secret_id\":\"" + secretId + "\"}");
        Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-------"));
    }


    private static JsonNode json(RecordedRequest request) {
        return JSON.readTree(request.getBody() == null ? "{}" : request.getBody().utf8());
    }

    private static PKCS10CertificationRequest csr(String pem) throws Exception {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            return (PKCS10CertificationRequest) parser.readObject();
        }
    }

    private static List<String> names(PKCS10CertificationRequest csr, int type) {
        Extensions extensions = Extensions.getInstance(
                csr.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest)[0].getAttrValues().getObjectAt(0));
        GeneralNames names = GeneralNames.fromExtensions(extensions, Extension.subjectAlternativeName);
        return Arrays.stream(names.getNames()).filter(n -> n.getTagNo() == type).map(n -> n.getName().toString()).toList();
    }

    private static String pem(X509Certificate certificate) {
        try {
            return "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                    .encodeToString(certificate.getEncoded()) + "\n-----END CERTIFICATE-----\n";
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 模拟 OpenBao 的登录、签发与吊销接口；签发按证书请求里的公钥出证，ca_chain 里带上根，客户端要去掉它。 */
    private final class FakeOpenBao extends Dispatcher {

        private final List<RecordedRequest> requests = Collections.synchronizedList(new ArrayList<>());

        private volatile boolean denyLogin;

        private volatile boolean denySign;

        private volatile boolean sealed;

        /** 照 OpenBao 的实际行为：证书认证遇到过期证书回 500，原话是 x509 的校验错误。 */
        private volatile boolean certificateRejectedAsServerError;

        /** 签发接口晚多久回响应头。 */
        private volatile Duration signDelay = Duration.ZERO;

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            requests.add(request);
            String path = request.getUrl().encodedPath();
            if (sealed) {
                return error(503, "Vault is sealed");
            }
            return switch (path) {
                case "/v1/auth/cert/login" -> certificateRejectedAsServerError
                        ? error(500, "failed to verify client's certificate: x509: certificate has expired or is not yet valid")
                        : denyLogin ? error(400, "invalid certificate") : login("t-cert");
                case "/v1/auth/approle/login" -> denyLogin ? error(400, "invalid role or secret ID") : login("t-approle");
                case "/v1/auth/kubernetes/login", "/v1/auth/k8s-ci/login" -> denyLogin ? error(403, "permission denied")
                        : login("t-kubernetes");
                case "/v1/pki/sign/user" -> denySign ? error(403, "permission denied")
                        : sign(request).newBuilder().headersDelay(signDelay.toMillis(), TimeUnit.MILLISECONDS).build();
                case "/v1/auth/token/revoke-self" -> new MockResponse.Builder().code(204).build();
                default -> error(404, "no handler for " + path);
            };
        }

        List<String> paths() {
            return requests.stream().map(r -> r.getUrl().encodedPath()).toList();
        }

        RecordedRequest request(String path) {
            return requests.stream().filter(r -> r.getUrl().encodedPath().equals(path)).findFirst().orElseThrow();
        }

        List<RecordedRequest> requests(String path) {
            return requests.stream().filter(r -> r.getUrl().encodedPath().equals(path)).toList();
        }

        /** 每个请求里这个请求头的值，按到达顺序；没带的是 null。 */
        List<String> headers(String name) {
            return requests.stream().map(r -> r.getHeaders().get(name)).toList();
        }

        private MockResponse login(String token) {
            return jsonResponse(200, "{\"auth\":{\"client_token\":\"" + token
                    + "\",\"accessor\":\"a\",\"policies\":[\"user-sign\"],\"lease_duration\":300,\"renewable\":false}}");
        }

        private MockResponse sign(RecordedRequest request) {
            try {
                PublicKey publicKey = new JcaPKCS10CertificationRequest(csr(json(request).path("csr").asString())).getPublicKey();
                List<X509Certificate> chain = pki.certify("user", publicKey, Instant.now().minusSeconds(60),
                        Instant.now().plus(Duration.ofHours(24)));
                String body = JSON.writeValueAsString(java.util.Map.of("data", java.util.Map.of(
                        "certificate", pem(chain.get(0)),
                        "issuing_ca", pem(chain.get(1)),
                        "ca_chain", List.of(pem(chain.get(1)), pem(pki.root())),
                        "serial_number", chain.get(0).getSerialNumber().toString(16))));
                return jsonResponse(200, body);
            } catch (Exception e) {
                return error(500, e.getMessage());
            }
        }

        private MockResponse error(int code, String message) {
            return jsonResponse(code, "{\"errors\":[\"" + message + "\"]}");
        }

        private MockResponse jsonResponse(int code, String body) {
            return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
        }
    }
}
