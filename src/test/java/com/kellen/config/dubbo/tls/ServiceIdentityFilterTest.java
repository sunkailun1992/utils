package com.kellen.config.dubbo.tls;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 提供方身份过滤器的判定（不经网络，对端证书由替身给出）：严格模式拒绝时抛禁止访问、业务方法不执行；宽松模式只记“本该拒绝”；
 * 放行时调用方身份只在调用期间可读；框架自带接口在信任域内互通；日志不带证书与私钥。
 */
class ServiceIdentityFilterTest {

    private static final String SERVICE = RetryProbeService.class.getName();

    private final TestPki pki = TestPki.create("github-dev");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(RpcIdentityDecisions.class);

    private FrameworkModel framework;

    private ApplicationModel application;

    private Optional<List<X509Certificate>> peerChain = Optional.empty();

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        Metrics.globalRegistry.add(registry);
        logs.start();
        logger.addAppender(logs);
        RpcContext.getServiceContext().setRemoteAddress(new InetSocketAddress("127.0.0.1", 40001));
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        Metrics.globalRegistry.remove(registry);
        DubboIdentityBridge.clear();
        RpcContext.removeServiceContext();
        framework.destroy();
    }

    @Test
    void notInstalledOrOffPassesThrough() {
        RecordingInvoker invoker = new RecordingInvoker(SERVICE);
        filter().invoke(invoker, invocation());
        assertThat(invoker.calls).isEqualTo(1);

        install(RpcSecurityMode.OFF, List.of("ai"));
        filter().invoke(invoker, invocation());
        assertThat(invoker.calls).isEqualTo(2);
        assertThat(registry.find("fleet.rpc.identity.decisions").counters().stream().mapToDouble(c -> c.count()).sum()).isZero();
    }

    @Test
    void missingBridgeInAJvmStartedOnRejects() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(STRICT);
        try {
            RecordingInvoker invoker = new RecordingInvoker(SERVICE);

            assertThatThrownBy(() -> filter().invoke(invoker, invocation())).isInstanceOfSatisfying(RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));
            assertThat(invoker.calls).isZero();
            assertThat(decisions("rejected", "identity_not_ready")).isEqualTo(1.0);
        } finally {
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
    }

    @Test
    void strictRejectsAnUnlistedCallerWithForbidden() {
        install(STRICT, List.of("ai"));
        peerChain = Optional.of(pki.issue("mcp", java.time.Duration.ofHours(1)).chain());
        RecordingInvoker invoker = new RecordingInvoker(SERVICE);

        assertThatThrownBy(() -> filter().invoke(invoker, invocation()))
                .isInstanceOf(RpcException.class)
                .satisfies(e -> assertThat(((RpcException) e).getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION))
                .hasMessageContaining(SERVICE).hasMessageContaining("CALLER_NOT_ALLOWED");
        assertThat(invoker.calls).isZero();
        assertThat(decisions("rejected", "caller_not_allowed")).isEqualTo(1.0);
    }

    @Test
    void permissiveRecordsAndProceeds() {
        install(PERMISSIVE, List.of("ai"));
        peerChain = Optional.of(pki.issue("mcp", java.time.Duration.ofHours(1)).chain());
        RecordingInvoker invoker = new RecordingInvoker(SERVICE);

        filter().invoke(invoker, invocation());

        assertThat(invoker.calls).isEqualTo(1);
        assertThat(decisions("would_reject", "caller_not_allowed")).isEqualTo(1.0);
    }

    @Test
    void noPeerChainIsNoIdentity() {
        install(STRICT, List.of("ai"));
        RecordingInvoker invoker = new RecordingInvoker(SERVICE);

        assertThatThrownBy(() -> filter().invoke(invoker, invocation())).hasMessageContaining("NO_IDENTITY");
        assertThat(decisions("rejected", "no_identity")).isEqualTo(1.0);
    }

    @Test
    void allowedCallerIsReadableOnlyDuringTheCall() {
        install(STRICT, List.of("ai"));
        peerChain = Optional.of(pki.issue("ai", java.time.Duration.ofHours(1)).chain());
        RecordingInvoker invoker = new RecordingInvoker(SERVICE);

        filter().invoke(invoker, invocation());

        assertThat(invoker.seenCallers).containsExactly(Optional.of(SpiffeId.forService("github-dev", "ai")));
        assertThat(RpcCallerContext.current()).isEmpty();
        assertThat(decisions("allowed", "allowed")).isEqualTo(1.0);
    }

    /** injvm 调用在同一进程里、不经网络，没有对端证书：调用方就是本服务自己，记“放行（本地）”，严格模式也不拒绝。 */
    @Test
    void injvmCallIsAllowedAsLocalWithThisServiceAsTheCaller() {
        install(STRICT, List.of("ai"));
        RecordingInvoker invoker = new RecordingInvoker("injvm", SERVICE);

        filter().invoke(invoker, invocation());

        assertThat(invoker.seenCallers).containsExactly(Optional.of(SpiffeId.forService("github-dev", "user")));
        assertThat(decisions("allowed", "local")).isEqualTo(1.0);
        assertThat(decisions("rejected", "no_identity")).isZero();
    }

    @Test
    void frameworkInterfacesAcceptAnyAuthenticatedServiceInTheTrustDomain() {
        install(STRICT, List.of("ai"));
        peerChain = Optional.of(pki.issue("mcp", java.time.Duration.ofHours(1)).chain());
        RecordingInvoker invoker = new RecordingInvoker("org.apache.dubbo.metadata.MetadataService");

        filter().invoke(invoker, invocation());

        assertThat(invoker.calls).isEqualTo(1);
    }

    @Test
    void rejectionLogCarriesNoCertificateOrKeyMaterial() {
        install(STRICT, List.of("ai"));
        peerChain = Optional.of(pki.issue("mcp", java.time.Duration.ofHours(1)).chain());

        assertThatThrownBy(() -> filter().invoke(new RecordingInvoker(SERVICE), invocation()));

        assertThat(logs.list).isNotEmpty();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .allSatisfy(line -> assertThat(line).doesNotContain("BEGIN").doesNotContain("MII")
                        .contains(SERVICE).contains("spiffe://github-dev/mcp"));
    }

    private ServiceIdentityFilter filter() {
        return new ServiceIdentityFilter((address, remote) -> peerChain);
    }

    private void install(RpcSecurityMode mode, List<String> callers) {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(mode);
        properties.setTrustDomain("github-dev");
        properties.setServices(TlsDubboHarness.rules("user", callers.toArray(String[]::new)));
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "user"),
                new RpcAccessPolicy(() -> properties), mode));
    }

    private Invocation invocation() {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("read");
        invocation.setParameterTypes(new Class<?>[]{String.class});
        invocation.setArguments(new Object[]{"k"});
        return invocation;
    }

    private double decisions(String result, String reason) {
        var counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", "provider", "service", SERVICE, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private final class RecordingInvoker implements Invoker<RetryProbeService> {

        private final URL url;

        private int calls;

        private final List<Optional<SpiffeId>> seenCallers = new ArrayList<>();

        private RecordingInvoker(String service) {
            this("tri", service);
        }

        private RecordingInvoker(String protocol, String service) {
            this.url = URL.valueOf(protocol + "://127.0.0.1:50051/" + service).setScopeModel(application);
        }

        @Override
        public Class<RetryProbeService> getInterface() {
            return RetryProbeService.class;
        }

        @Override
        public Result invoke(Invocation invocation) {
            calls++;
            seenCallers.add(RpcCallerContext.current());
            return new AppResponse("ok");
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void destroy() {
        }
    }
}
