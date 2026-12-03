package com.kellen.security.identity;

import com.kellen.config.dubbo.tls.DubboIdentityBridge;
import com.kellen.config.dubbo.tls.JvmStartupModes;
import com.kellen.security.rpc.FleetRpcSecurityPolicyAutoConfiguration;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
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
 * 服务身份自动配置：off 不建身份来源；其它模式启动时做完检查、装好身份桥，失败就启动失败并带原因；每台机器的值从环境变量绑上。
 */
class FleetServiceIdentityAutoConfigurationTest {

    private static final Instant NOW = Instant.now();

    @TempDir
    Path root;

    private final TestPki pki = TestPki.create("github-dev");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FleetRpcSecurityPolicyAutoConfiguration.class,
                    FleetServiceIdentityAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues("spring.application.name=user", "fleet.security.rpc.trust-domain=github-dev");

    @AfterEach
    void clearBridge() {
        DubboIdentityBridge.clear();
    }

    @Test
    void offModeCreatesNoIdentitySource() {
        runner.withPropertyValues("fleet.security.rpc.mode=off").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
            assertThat(context).hasSingleBean(RpcAccessPolicy.class);
            assertThat(DubboIdentityBridge.forModel(null)).isEmpty();
        });
    }

    @Test
    void permissiveWithValidFilesInstallsTheBridge() throws Exception {
        IdentityFileStore store = store();
        WorkloadIdentity issued = identity(pki.issue("user", Duration.ofHours(24)));
        store.store(issued);

        runner.withPropertyValues(identityProperties("permissive", "https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasNotFailed();
            WorkloadIdentitySource source = context.getBean(WorkloadIdentitySource.class);
            assertThat(source.current().leaf()).isEqualTo(issued.leaf());
            assertThat(DubboIdentityBridge.forModel(null)).hasValueSatisfying(installed -> {
                assertThat(installed.startupMode()).isEqualTo(RpcSecurityMode.PERMISSIVE);
                assertThat(installed.source()).isSameAs(source);
            });
        });
        assertThat(DubboIdentityBridge.forModel(null)).as("上下文关闭后卸下").isEmpty();
    }

    /** 补审：同一 JVM 里后来的上下文换了模式，自动配置条件按本 JVM 的启动模式（补丁 1 的口径）：启动时 off 就不装身份。 */
    @Test
    void aJvmThatStartedOffInstallsNoIdentityEvenIfALaterContextSaysStrict() throws Exception {
        store().store(identity(pki.issue("user", Duration.ofHours(24))));
        JvmStartupModes.record(RpcSecurityMode.OFF);
        try {
            runner.withPropertyValues(identityProperties("strict", "https://127.0.0.1:" + closedPort())).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
                assertThat(DubboIdentityBridge.forModel(null)).isEmpty();
            });
        } finally {
            JvmStartupModes.reset();
        }
    }

    /** 补审：身份桥里的启动模式也按本 JVM 的启动模式，不按后来上下文里的配置。 */
    @Test
    void bridgeCarriesTheJvmStartupModeRatherThanTheContextMode() throws Exception {
        store().store(identity(pki.issue("user", Duration.ofHours(24))));
        JvmStartupModes.record(RpcSecurityMode.STRICT);
        try {
            runner.withPropertyValues(identityProperties("permissive", "https://127.0.0.1:" + closedPort())).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(DubboIdentityBridge.forModel(null)).hasValueSatisfying(installed ->
                        assertThat(installed.startupMode()).isEqualTo(RpcSecurityMode.STRICT));
            });
        } finally {
            JvmStartupModes.reset();
        }
    }

    @Test
    void missingFilesFailStartupWithTheReason() throws Exception {
        store();

        runner.withPropertyValues(identityProperties("strict", "https://127.0.0.1:" + closedPort())).run(context -> {
            assertThat(context).hasFailed();
            assertThat(reason(context.getStartupFailure())).isEqualTo(InvalidWorkloadIdentityException.Reason.MISSING);
            assertThat(DubboIdentityBridge.forModel(null)).isEmpty();
        });
    }

    /**
     * 计划 Review Focus 5：证书过期、OpenBao 不可达（地址指向不监听的端口），私有目录里有 AppRole 凭据：快速启动失败，原因 EXPIRED。
     */
    @Test
    void expiredCertificateWithUnreachableAuthorityFailsFastWithReason() throws Exception {
        IdentityFileStore store = store();
        store.store(identity(pki.issue("user", NOW.minus(Duration.ofHours(25)), NOW.minus(Duration.ofHours(1)))));
        Files.writeString(store.appRoleFile(), "{\"role_id\":\"r\",\"secret_id\":\"s\"}", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-------"));
        long start = System.nanoTime();

        runner.withPropertyValues(identityProperties("strict", "https://127.0.0.1:" + closedPort()))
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
        // 绑定与连接用同一个字面地址：按 getLoopbackAddress() 绑定在偏好 IPv6 时是 ::1，连 127.0.0.1 会被直接拒绝，测不到黑洞
        try (ServerSocket blackHole = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            long start = System.nanoTime();

            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> runner
                    .withPropertyValues(identityProperties("strict", "https://127.0.0.1:" + blackHole.getLocalPort()))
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

    /** 计划 Pre-flight Ruling P2：三个环境变量经宽松绑定落到属性上。 */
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

    private IdentityFileStore store() throws IOException {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        Files.createDirectories(store.bundleFile().getParent(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        pki.writeBundle(store.bundleFile());
        return store;
    }

    private String[] identityProperties(String mode, String openBao) throws Exception {
        return new String[]{"fleet.security.rpc.mode=" + mode, "fleet.security.identity.directory=" + root,
                "fleet.security.identity.bundle.sha256=" + HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(pki.root().getEncoded())),
                "fleet.security.identity.openbao.uri=" + openBao};
    }

    private WorkloadIdentity identity(TestPki.IssuedIdentity issued) {
        return new WorkloadIdentity(SpiffeId.forService("github-dev", "user"), issued.chain(), issued.privateKey(),
                List.of(pki.root()));
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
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
