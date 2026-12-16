package com.kellen.security.identity;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * 服务身份自动配置（由第一期 FleetServiceIdentityAutoConfigurationTest 迁来）：本 JVM 记下的启动模式里有一条链路不是 off（RPC 或 HTTP）
 * 就建身份来源，启动时做完检查，失败就启动失败并带原因；都是 off 不建；每台机器的值从环境变量绑上；信任域读共用的
 * {@code fleet.security.trust-domain}。装 Dubbo 身份桥的用例在 utils 的 FleetDubboIdentityAutoConfigurationTest。
 */
class FleetWorkloadIdentityAutoConfigurationTest {

    private static final Instant NOW = Instant.now();

    @TempDir
    Path root;

    private final TestPki pki = TestPki.create("github-dev");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FleetWorkloadIdentityAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues("spring.application.name=user", "fleet.security.trust-domain=github-dev");

    @BeforeEach
    @AfterEach
    void resetStartupModes() {
        SecurityStartupModes.resetForTests();
    }

    @Test
    void noDemandCreatesNoIdentity() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
        });
    }

    @Test
    void bothLinksStartedOffCreateNoIdentitySource() throws Exception {
        store().store(identity(pki.issue("user", Duration.ofHours(24))));
        SecurityStartupModes.record("rpc", SecurityMode.OFF);
        SecurityStartupModes.record("http", SecurityMode.OFF);

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
        });
    }

    /** 补审（第一期）：同一 JVM 里后来的上下文换了模式，自动配置条件按本 JVM 记下的启动模式：启动时 off 就不建身份来源。 */
    @Test
    void aJvmThatStartedOffCreatesNoIdentityEvenIfALaterContextSaysStrict() throws Exception {
        store().store(identity(pki.issue("user", Duration.ofHours(24))));
        SecurityStartupModes.record("rpc", SecurityMode.OFF);
        SecurityStartupModes.record("http", SecurityMode.OFF);

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort()))
                .withPropertyValues("fleet.security.rpc.mode=strict", "fleet.security.http.mode=strict").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
                });
    }

    @Test
    void rpcDemandWithValidFilesStartsTheSource() throws Exception {
        WorkloadIdentity issued = identity(pki.issue("user", Duration.ofHours(24)));
        store().store(issued);
        SecurityStartupModes.record("rpc", SecurityMode.PERMISSIVE);

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(WorkloadIdentitySource.class).current().leaf()).isEqualTo(issued.leaf());
        });
    }

    @Test
    void startsForHttpDemandAlone() throws Exception {
        WorkloadIdentity issued = identity(pki.issue("user", Duration.ofHours(24)));
        store().store(issued);
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(WorkloadIdentitySource.class);
            assertThat(context.getBean(WorkloadIdentitySource.class).current().leaf()).isEqualTo(issued.leaf());
        });
    }

    @Test
    void readsTheSharedTrustDomainKey() throws Exception {
        store().store(identity(pki.issue("user", Duration.ofHours(24))));
        SecurityStartupModes.record("http", SecurityMode.STRICT);

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(WorkloadIdentitySource.class).current().id())
                    .isEqualTo(SpiffeId.parse("spiffe://github-dev/user"));
        });
    }

    /** 旧键 fleet.security.rpc.trust-domain 不再读：只配旧键就按信任域未配置启动失败，不悄悄沿用。 */
    @Test
    void theOldRpcTrustDomainKeyAloneIsNotRead() throws Exception {
        store().store(identity(pki.issue("user", Duration.ofHours(24))));
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FleetWorkloadIdentityAutoConfiguration.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("spring.application.name=user", "fleet.security.rpc.trust-domain=github-dev")
                .withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort()))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("fleet.security.trust-domain");
                });
    }

    @Test
    void missingFilesFailStartupWithTheReason() throws Exception {
        store();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasFailed();
            assertThat(reason(context.getStartupFailure())).isEqualTo(InvalidWorkloadIdentityException.Reason.MISSING);
        });
    }

    /**
     * 第一期计划 Review Focus 5：证书过期、OpenBao 不可达（地址指向不监听的端口），私有目录里有 AppRole 凭据：快速启动失败，原因 EXPIRED。
     */
    @Test
    void expiredCertificateWithUnreachableAuthorityFailsFastWithReason() throws Exception {
        IdentityFileStore store = store();
        store.store(identity(pki.issue("user", NOW.minus(Duration.ofHours(25)), NOW.minus(Duration.ofHours(1)))));
        Files.writeString(store.appRoleFile(), "{\"role_id\":\"r\",\"secret_id\":\"s\"}", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-------"));
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        long start = System.nanoTime();

        runner.withPropertyValues(identityProperties("https://127.0.0.1:" + closedPort()))
                .withPropertyValues("fleet.security.identity.openbao.connect-timeout=2s").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(reason(context.getStartupFailure())).isEqualTo(InvalidWorkloadIdentityException.Reason.EXPIRED);
                });

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(15));
    }

    /**
     * Review Focus 5 的另一半：OpenBao 地址接得通 TCP 却从不应答（黑洞：防火墙吞包、进程挂住），启动也要在连接与读超时之内失败，
     * 不能挂住。用不调 accept 的监听套接字模拟：内核完成三次握手后把连接放进等待队列，TLS 的 ClientHello 发出去没有回应。
     */
    @Test
    void expiredCertificateWithABlackHoleAuthorityFailsWithinTheTimeouts() throws Exception {
        IdentityFileStore store = store();
        store.store(identity(pki.issue("user", NOW.minus(Duration.ofHours(25)), NOW.minus(Duration.ofHours(1)))));
        Files.writeString(store.appRoleFile(), "{\"role_id\":\"r\",\"secret_id\":\"s\"}", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-------"));
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        // 绑定与连接用同一个字面地址：按 getLoopbackAddress() 绑定在偏好 IPv6 时是 ::1，连 127.0.0.1 会被直接拒绝，测不到黑洞
        try (ServerSocket blackHole = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            long start = System.nanoTime();

            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> runner
                    .withPropertyValues(identityProperties("https://127.0.0.1:" + blackHole.getLocalPort()))
                    .withPropertyValues("fleet.security.identity.openbao.connect-timeout=1s",
                            "fleet.security.identity.openbao.read-timeout=2s")
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(reason(context.getStartupFailure())).isEqualTo(InvalidWorkloadIdentityException.Reason.EXPIRED);
                    }));

            // 下限说明确实等到了超时：被拒的连接几毫秒就失败
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(500), Duration.ofSeconds(15));
        }
    }

    /** 第一期计划 Pre-flight Ruling P2：三个环境变量经宽松绑定落到属性上。 */
    @Test
    void bindsIdentityPropertiesFromEnvironmentVariables() {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                        "FLEET_SECURITY_IDENTITY_DIRECTORY", "/opt/fleet/identity",
                        "FLEET_SECURITY_IDENTITY_BUNDLE_SHA256", "ab".repeat(32),
                        "FLEET_SECURITY_IDENTITY_OPENBAO_URI", "https://openbao.github-dev.internal:8200")));

        IdentityProperties properties = Binder.get(environment).bind("fleet.security.identity", IdentityProperties.class).get();

        assertThat(properties.getDirectory()).isEqualTo(Path.of("/opt/fleet/identity"));
        assertThat(properties.getBundle().getSha256()).isEqualTo("ab".repeat(32));
        assertThat(properties.getOpenbao().getUri()).isEqualTo(URI.create("https://openbao.github-dev.internal:8200"));
        assertThat(properties.getOpenbao().getPkiMount()).isEqualTo("pki");
        assertThat(properties.getOpenbao().getConnectTimeout()).isEqualTo(Duration.ofSeconds(5));
    }

    /** Transit 签名会话的超时单独绑定：缺省连接 1 秒、读 2 秒，按 {@code openbao.transit.*} 改，不动领证书用的两个。 */
    @Test
    void bindsTheTransitTimeoutsSeparately() {
        IdentityProperties properties = new Binder(new MapConfigurationPropertySource(Map.of(
                "fleet.security.identity.openbao.transit.read-timeout", "1500ms"))).bind("fleet.security.identity", IdentityProperties.class).get();

        assertThat(properties.getOpenbao().getTransit().getConnectTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(properties.getOpenbao().getTransit().getReadTimeout()).isEqualTo(Duration.ofMillis(1500));
        assertThat(properties.getOpenbao().getConnectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(properties.getOpenbao().getReadTimeout()).isEqualTo(Duration.ofSeconds(10));
    }

    private IdentityFileStore store() throws IOException {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        Files.createDirectories(store.bundleFile().getParent(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        pki.writeBundle(store.bundleFile());
        return store;
    }

    private String[] identityProperties(String openBao) throws Exception {
        return new String[]{"fleet.security.identity.directory=" + root,
                "fleet.security.identity.bundle.sha256=" + HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(pki.root().getEncoded())),
                "fleet.security.identity.openbao.uri=" + openBao};
    }

    private WorkloadIdentity identity(TestPki.IssuedIdentity issued) {
        return new WorkloadIdentity(SpiffeId.forService("github-dev", "user"), issued.chain(), issued.privateKey(),
                List.of(pki.root()));
    }

    /** 在要连的 127.0.0.1 上取：通配地址取到的端口号在 macOS 上可能正被别的进程在 127.0.0.1 上监听，连过去不是“没人监听”。 */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static InvalidWorkloadIdentityException.Reason reason(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof InvalidWorkloadIdentityException invalid) {
                return invalid.reason();
            }
        }
        throw new AssertionError("启动失败的原因链里没有 InvalidWorkloadIdentityException", failure);
    }
}
