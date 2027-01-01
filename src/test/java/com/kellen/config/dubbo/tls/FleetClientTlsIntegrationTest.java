package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentitySource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.function.Consumer;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消费端交给 Dubbo 的 TLS 上下文（只在 tlsTest 里跑，真实 Triple 连接）：证书里只有服务名、没有 IP，照样按实例地址连上；握手时就
 * 要求对方是本信任域里的身份。
 */
@Tag("tls")
class FleetClientTlsIntegrationTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
    }

    @AfterEach
    void tearDown() {
        harness.close();
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void connectsByAddressAlthoughTheCertificateNamesOnlyTheService() {
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());

        assertThat(harness.refer(harness.withIdentity("ai", harness.identity("ai")), service).read("k")).isEqualTo("read:k");
    }

    /**
     * 两边都信任两个根，提供方的证书签发没有问题，只是身份属于别的信任域：握手阶段就拒绝，轮不到建流前那次核对
     * （{@link ServerIdentityClientStreamFactory}，它会记一次 {@code server_mismatch}）。
     */
    @Test
    void theHandshakeRejectsAServerFromAnotherTrustDomain() {
        TestPki elsewhere = TestPki.create("elsewhere");
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user",
                new AlsoTrusting(new FakeIdentitySource(elsewhere, "user"), harness.pki.root())), provider);
        RetryProbeService probe = harness.refer(harness.withIdentity("ai",
                new AlsoTrusting(harness.identity("ai"), elsewhere.root())), service);

        assertThatThrownBy(() -> probe.read("k")).isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(rejectedByTheConsumer("server_mismatch")).isZero();
    }

    private double rejectedByTheConsumer(String reason) {
        Counter counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", "consumer", "service", TlsDubboHarness.SERVICE, "result", "rejected", "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    /** 信任包里多一个根，其余照原来的身份来源。 */
    private record AlsoTrusting(FakeIdentitySource source, X509Certificate extraRoot) implements WorkloadIdentitySource {

        @Override
        public WorkloadIdentity current() {
            WorkloadIdentity own = source.current();
            return new WorkloadIdentity(own.id(), own.chain(), own.privateKey(), List.of(own.trustBundle().get(0), extraRoot));
        }

        @Override
        public AutoCloseable subscribe(Consumer<WorkloadIdentity> listener) {
            return source.subscribe(listener);
        }

        @Override
        public X509ExtendedKeyManager keyManager() {
            return source.keyManager();
        }

        @Override
        public X509ExtendedTrustManager trustManager() {
            throw new UnsupportedOperationException("消费端的信任管理器由 FleetTlsContexts 按信任包建");
        }
    }
}
