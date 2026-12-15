package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.IdentityFileStore;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.rpc.FleetRpcSecurityPolicyAutoConfiguration;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dubbo 身份接线（由第一期 FleetServiceIdentityAutoConfigurationTest 的身份桥用例迁来）：RPC 启动模式不是 off 时把身份来源、策略与
 * 启动模式装进身份桥，上下文关闭后卸下；RPC 是 off 时不装，即使 HTTP 打开、身份来源已建。
 */
class FleetDubboIdentityAutoConfigurationTest {

    @TempDir
    Path root;

    private final TestPki pki = TestPki.create("github-dev");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FleetRpcSecurityPolicyAutoConfiguration.class,
                    FleetWorkloadIdentityAutoConfiguration.class, FleetDubboIdentityAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues("spring.application.name=user", "fleet.security.trust-domain=github-dev");

    @BeforeEach
    @AfterEach
    void reset() {
        DubboIdentityBridge.clear();
        JvmStartupModes.reset();
    }

    @Test
    void offModeCreatesNoIdentitySourceAndNoBridge() {
        JvmStartupModes.record(RpcSecurityMode.OFF);
        runner.withPropertyValues("fleet.security.rpc.mode=off").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
            assertThat(context).hasSingleBean(RpcAccessPolicy.class);
            assertThat(DubboIdentityBridge.forModel(null)).isEmpty();
        });
    }

    @Test
    void permissiveWithValidFilesInstallsTheBridge() throws Exception {
        WorkloadIdentity issued = identity();
        store().store(issued);
        JvmStartupModes.record(RpcSecurityMode.PERMISSIVE);

        runner.withPropertyValues(identityProperties("permissive")).run(context -> {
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

    /** 补审（第一期）：同一 JVM 里后来的上下文换了模式，按本 JVM 的启动模式（补丁 1 的口径）：启动时 off 就不装身份。 */
    @Test
    void aJvmThatStartedOffInstallsNoIdentityEvenIfALaterContextSaysStrict() throws Exception {
        store().store(identity());
        JvmStartupModes.record(RpcSecurityMode.OFF);

        runner.withPropertyValues(identityProperties("strict")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WorkloadIdentitySource.class);
            assertThat(DubboIdentityBridge.forModel(null)).isEmpty();
        });
    }

    /** 补审（第一期）：身份桥里的启动模式也按本 JVM 的启动模式，不按后来上下文里的配置。 */
    @Test
    void bridgeCarriesTheJvmStartupModeRatherThanTheContextMode() throws Exception {
        store().store(identity());
        JvmStartupModes.record(RpcSecurityMode.STRICT);

        runner.withPropertyValues(identityProperties("permissive")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(DubboIdentityBridge.forModel(null)).hasValueSatisfying(installed ->
                    assertThat(installed.startupMode()).isEqualTo(RpcSecurityMode.STRICT));
        });
    }

    @Test
    void rpcOffWithHttpOnInstallsNoDubboBridge() throws Exception {
        store().store(identity());
        JvmStartupModes.record(RpcSecurityMode.OFF);
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);

        runner.withPropertyValues(identityProperties("off")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(WorkloadIdentitySource.class);
            assertThat(DubboIdentityBridge.forModel(null)).isEmpty();
        });
    }

    private IdentityFileStore store() throws IOException {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        Files.createDirectories(store.bundleFile().getParent(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        pki.writeBundle(store.bundleFile());
        return store;
    }

    private WorkloadIdentity identity() {
        TestPki.IssuedIdentity issued = pki.issue("user", Duration.ofHours(24));
        return new WorkloadIdentity(SpiffeId.forService("github-dev", "user"), issued.chain(), issued.privateKey(),
                List.of(pki.root()));
    }

    private String[] identityProperties(String rpcMode) throws Exception {
        return new String[]{"fleet.security.rpc.mode=" + rpcMode, "fleet.security.identity.directory=" + root,
                "fleet.security.identity.bundle.sha256=" + HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(pki.root().getEncoded())),
                "fleet.security.identity.openbao.uri=https://127.0.0.1:" + closedPort()};
    }

    /** 在要连的 127.0.0.1 上取：通配地址取到的端口号在 macOS 上可能正被别的进程在 127.0.0.1 上监听，连过去不是“没人监听”。 */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }
}
