package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.rpc.ServerExpectation;
import com.kellen.security.rpc.ServerExpectation.AnyInTrustDomain;
import com.kellen.security.rpc.ServerExpectation.Exact;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.kellen.security.rpc.RpcSecurityMode.OFF;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消费方期望过滤器：期望按引用地址里的接口名求（泛化调用也一样），只在本次调用期间放在线程上，嵌套调用结束后还原外层的期望。
 */
class ServerExpectationFilterTest {

    private static final String SERVICE = RetryProbeService.class.getName();

    private static final String METADATA = "org.apache.dubbo.metadata.MetadataService";

    private final TestPki pki = TestPki.create("github-dev");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ServerExpectationFilter filter = new ServerExpectationFilter();

    private FrameworkModel framework;

    private ApplicationModel application;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
        DubboIdentityBridge.clear();
        framework.destroy();
    }

    @Test
    void notInstalledOrOffPassesThroughWithoutAnExpectation() {
        RecordingInvoker<RetryProbeService> invoker = new RecordingInvoker<>(RetryProbeService.class, SERVICE, () -> { });
        filter.invoke(invoker, invocation());
        install(OFF);
        filter.invoke(invoker, invocation());

        assertThat(invoker.seen).containsExactly(Optional.empty(), Optional.empty());
    }

    @Test
    void missingBridgeInAJvmStartedOnRejectsBeforeCalling() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(STRICT);
        try {
            RecordingInvoker<RetryProbeService> invoker = new RecordingInvoker<>(RetryProbeService.class, SERVICE, () -> { });

            assertThatThrownBy(() -> filter.invoke(invoker, invocation())).isInstanceOfSatisfying(
                    org.apache.dubbo.rpc.RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(org.apache.dubbo.rpc.RpcException.FORBIDDEN_EXCEPTION));
            assertThat(invoker.seen).isEmpty();
        } finally {
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
    }

    @Test
    void genericReferenceIsCheckedAgainstTheRealInterface() {
        install(STRICT);
        RecordingInvoker<GenericService> invoker = new RecordingInvoker<>(GenericService.class, SERVICE, () -> { });

        filter.invoke(invoker, invocation());

        assertThat(invoker.seen).containsExactly(Optional.of(new Exact(SpiffeId.forService("github-dev", "user"))));
    }

    @Test
    void expectationIsVisibleOnlyDuringTheCallAndANestedCallRestoresTheOuterOne() {
        install(STRICT);
        RecordingInvoker<RetryProbeService> inner = new RecordingInvoker<>(RetryProbeService.class, SERVICE, () -> { });
        List<Optional<ServerExpectation>> afterInner = new ArrayList<>();
        RecordingInvoker<GenericService> outer = new RecordingInvoker<>(GenericService.class, METADATA, () -> {
            filter.invoke(inner, invocation());
            afterInner.add(ServerExpectationHolder.get());
        });

        filter.invoke(outer, invocation());

        assertThat(outer.seen).containsExactly(Optional.of(new AnyInTrustDomain("github-dev")));
        assertThat(inner.seen).containsExactly(Optional.of(new Exact(SpiffeId.forService("github-dev", "user"))));
        assertThat(afterInner).containsExactly(Optional.of(new AnyInTrustDomain("github-dev")));
        assertThat(ServerExpectationHolder.get()).isEmpty();
    }

    private void install(RpcSecurityMode mode) {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(mode);
        properties.setTrustDomain("github-dev");
        properties.setServices(TlsDubboHarness.rules("user", "ai"));
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "ai"),
                new RpcAccessPolicy(() -> properties), mode));
    }

    private static Invocation invocation() {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("read");
        invocation.setParameterTypes(new Class<?>[]{String.class});
        invocation.setArguments(new Object[]{"k"});
        return invocation;
    }

    /** 记下每次调用时线程上的期望，再执行 {@code during}。 */
    private final class RecordingInvoker<T> implements Invoker<T> {

        private final Class<T> type;

        private final URL url;

        private final Runnable during;

        private final List<Optional<ServerExpectation>> seen = new ArrayList<>();

        private RecordingInvoker(Class<T> type, String serviceInterface, Runnable during) {
            this.type = type;
            this.url = URL.valueOf("tri://127.0.0.1:50051/" + serviceInterface + "?interface=" + serviceInterface)
                    .setScopeModel(application);
            this.during = during;
        }

        @Override
        public Class<T> getInterface() {
            return type;
        }

        @Override
        public Result invoke(Invocation invocation) {
            seen.add(ServerExpectationHolder.get());
            during.run();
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
