package com.kellen.config.dubbo.tls;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcSecurityProperties;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 加 TLS（只在 tlsTest 里跑）：提供方从对端证书得知调用方是谁，按接口白名单放行；严格模式拒绝明文、
 * 白名单外的调用方与别的根签的证书；宽松模式只记“本该拒绝”；白名单改了不用重启；拒绝不重试。
 */
@Tag("tls")
class ServiceIdentityTlsIntegrationTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(RpcIdentityDecisions.class);

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        if (harness != null) {
            harness.close();
        }
        logger.detachAppender(logs);
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void providerSeesTheCallerIdentity() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai", "rag"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);

        harness.refer(harness.withIdentity("ai", harness.identity("ai")), service).read("from-ai");
        harness.refer(harness.withIdentity("rag", harness.identity("rag")), service).read("from-rag");

        assertThat(provider.callers.get("from-ai")).contains(id("ai"));
        assertThat(provider.callers.get("from-rag")).contains(id("rag"));
    }

    @Test
    void concurrentCallersDoNotMix() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai", "rag"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService ai = harness.refer(harness.withIdentity("ai", harness.identity("ai")), service);
        RetryProbeService rag = harness.refer(harness.withIdentity("rag", harness.identity("rag")), service);

        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> IntStream.range(0, 50).forEach(i -> ai.read("ai-" + i))),
                CompletableFuture.runAsync(() -> IntStream.range(0, 50).forEach(i -> rag.read("rag-" + i)))).join();

        assertThat(provider.callers).hasSize(100);
        provider.callers.forEach((key, caller) -> assertThat(caller).contains(id(key.substring(0, key.indexOf('-')))));
    }

    @Test
    void plaintextClientPassesButIsRecordedInPermissive() {
        harness = new TlsDubboHarness(PERMISSIVE, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);

        assertThat(harness.refer(harness.plaintext("ai"), service).read("k")).isEqualTo("read:k");

        assertThat(decisions("would_reject", "no_identity")).isEqualTo(1.0);
        assertThat(provider.invocations.get()).isEqualTo(1);
    }

    @Test
    void plaintextClientIsRejectedInStrict() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);

        assertThatThrownBy(() -> harness.refer(harness.plaintext("ai"), service).read("k")).isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
    }

    @Test
    void tlsWithoutClientCertificateIsNoIdentityInPermissive() {
        harness = new TlsDubboHarness(PERMISSIVE, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);

        assertThat(harness.refer(harness.tlsWithoutClientCertificate("ai"), service).read("k")).isEqualTo("read:k");

        assertThat(decisions("would_reject", "no_identity")).isEqualTo(1.0);
    }

    @Test
    void callerOutsideTheWhitelistIsRejectedInStrict() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("mcp", harness.identity("mcp")), service).read("k"))
                .isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("rejected", "caller_not_allowed")).isEqualTo(1.0);
    }

    @Test
    void certificateFromAnotherRootFailsTheHandshake() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        FakeIdentitySource foreign = new FakeIdentitySource(harness.pki.otherRoot(), "ai");

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("ai", foreign), service).read("k"))
                .isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
    }

    /**
     * 提供方的表里已经没有这个接口，消费方的表还列着（策略推送有先后）：消费方照常发起，由提供方拒绝。两边的表一致时消费方就
     * 不发起了（见 ServerIdentityTlsIntegrationTest）。
     */
    @Test
    void interfaceNotInThePolicyIsRejected() {
        harness = new TlsDubboHarness(STRICT, Map.of());
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RpcSecurityProperties consumerView = new RpcSecurityProperties();
        consumerView.setMode(STRICT);
        consumerView.setTrustDomain("github-dev");
        consumerView.setServices(rules("user", "ai"));

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("ai", harness.identity("ai"), consumerView), service).read("k"))
                .isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("rejected", "interface_not_in_policy")).isEqualTo(1.0);
    }

    @Test
    void whitelistChangeTakesEffectWithoutRestart() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService mcp = harness.refer(harness.withIdentity("mcp", harness.identity("mcp")), service);
        assertThatThrownBy(() -> mcp.read("before")).isInstanceOf(RpcException.class);

        harness.policy.setServices(rules("user", "ai", "mcp"));

        assertThat(mcp.read("after")).isEqualTo("read:after");
    }

    @Test
    void rejectionIsNotRetried() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("mcp", harness.identity("mcp")), service).read("k"))
                .isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("rejected", "caller_not_allowed")).isEqualTo(1.0);
        var retries = registry.find("dubbo.consumer.retries").counters();
        assertThat(retries.stream().mapToDouble(c -> c.count()).sum()).isZero();
    }

    @Test
    void rejectionLogCarriesNoCertificateOrKeyMaterial() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("mcp", harness.identity("mcp")), service).read("k"));

        assertThat(logs.list).isNotEmpty();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(line -> line.contains("BEGIN") || line.contains("MII"));
    }

    private double decisions(String result, String reason) {
        var counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", "provider", "service", TlsDubboHarness.SERVICE, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }
}
