package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.LocalRejection;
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
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消费方期望过滤器：期望按引用地址里的接口名求（泛化调用也一样），只在本次调用期间放在线程上，嵌套调用结束后还原外层的期望。
 * 本进程拒绝（身份没就绪、协议核对不了、接口不在策略表里）的调用标上 {@link LocalRejection}，熔断不把它算成对方的失败；放行的不标。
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
        Invocation notInstalled = invocation();
        filter.invoke(invoker, notInstalled);
        install(OFF);
        Invocation off = invocation();
        filter.invoke(invoker, off);

        assertThat(invoker.seen).containsExactly(Optional.empty(), Optional.empty());
        assertThat(LocalRejection.isMarked(notInstalled)).isFalse();
        assertThat(LocalRejection.isMarked(off)).isFalse();
    }

    @Test
    void missingBridgeInAJvmStartedOnRejectsBeforeCalling() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(STRICT);
        try {
            RecordingInvoker<RetryProbeService> invoker = new RecordingInvoker<>(RetryProbeService.class, SERVICE, () -> { });
            Invocation invocation = invocation();

            assertThatThrownBy(() -> filter.invoke(invoker, invocation)).isInstanceOfSatisfying(
                    org.apache.dubbo.rpc.RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(org.apache.dubbo.rpc.RpcException.FORBIDDEN_EXCEPTION));
            assertThat(invoker.seen).isEmpty();
            assertThat(LocalRejection.isMarked(invocation)).isTrue();
        } finally {
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
    }

    /** 只有 Triple 在建流前核对服务端证书；别的远程协议（如 dubbo）没有这一步：装了身份就两种模式都拒绝，不发请求。 */
    @Test
    void remoteProtocolOtherThanTripleIsRejectedInBothModes() {
        for (RpcSecurityMode mode : List.of(PERMISSIVE, STRICT)) {
            DubboIdentityBridge.clear();
            install(mode);
            RecordingInvoker<RetryProbeService> invoker = new RecordingInvoker<>(RetryProbeService.class, "dubbo", SERVICE, () -> { });
            Invocation invocation = invocation();

            assertThatThrownBy(() -> filter.invoke(invoker, invocation)).isInstanceOfSatisfying(
                    org.apache.dubbo.rpc.RpcException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(org.apache.dubbo.rpc.RpcException.FORBIDDEN_EXCEPTION));
            assertThat(invoker.seen).isEmpty();
            assertThat(LocalRejection.isMarked(invocation)).as(mode.name()).isTrue();
        }
        assertThat(decisions(SERVICE, "rejected", "no_tls")).isEqualTo(2.0);
    }

    /** 严格模式下接口不在策略表里：不求期望、不调用，抛禁止访问；宽松模式只记“本该拒绝”，照常调用，不标。 */
    @Test
    void unlistedInterfaceIsRejectedOnlyInStrictMode() {
        String unlisted = "com.kellen.rpc.unlisted.UnlistedService";
        install(STRICT);
        RecordingInvoker<RetryProbeService> strict = new RecordingInvoker<>(RetryProbeService.class, unlisted, () -> { });
        Invocation rejected = invocation();

        assertThatThrownBy(() -> filter.invoke(strict, rejected)).isInstanceOfSatisfying(
                org.apache.dubbo.rpc.RpcException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(org.apache.dubbo.rpc.RpcException.FORBIDDEN_EXCEPTION));
        assertThat(strict.seen).isEmpty();
        assertThat(LocalRejection.isMarked(rejected)).isTrue();
        assertThat(decisions(unlisted, "rejected", "interface_not_in_policy")).isEqualTo(1.0);

        DubboIdentityBridge.clear();
        install(PERMISSIVE);
        RecordingInvoker<RetryProbeService> permissive = new RecordingInvoker<>(RetryProbeService.class, unlisted, () -> { });
        Invocation passed = invocation();
        filter.invoke(permissive, passed);

        assertThat(permissive.seen).containsExactly(Optional.of(new AnyInTrustDomain("github-dev")));
        assertThat(LocalRejection.isMarked(passed)).isFalse();
        assertThat(decisions(unlisted, "would_reject", "interface_not_in_policy")).isEqualTo(1.0);
    }

    /** grpc 协议是 Triple 的子类（{@code GrpcProtocol extends TripleProtocol}），建流走同一个工厂、同样核对服务端证书，照常求期望。 */
    @Test
    void grpcProtocolIsTripleAndGetsAnExpectation() {
        install(STRICT);
        RecordingInvoker<RetryProbeService> invoker = new RecordingInvoker<>(RetryProbeService.class, "grpc", SERVICE, () -> { });
        Invocation invocation = invocation();

        filter.invoke(invoker, invocation);

        assertThat(invoker.seen).containsExactly(Optional.of(new Exact(SpiffeId.forService("github-dev", "user"))));
        assertThat(LocalRejection.isMarked(invocation)).isFalse();
    }

    /** injvm 调用不出进程，没有服务端可核对：不求期望直接调用（接口不在策略表里也一样），提供方那一侧记“本地”。 */
    @Test
    void injvmCallPassesThroughWithoutAnExpectation() {
        install(STRICT);
        String unlisted = "com.kellen.rpc.unlisted.UnlistedService";
        RecordingInvoker<RetryProbeService> invoker = new RecordingInvoker<>(RetryProbeService.class, "injvm", unlisted, () -> { });

        filter.invoke(invoker, invocation());

        assertThat(invoker.seen).containsExactly(Optional.empty());
        assertThat(decisions(unlisted, "rejected", "interface_not_in_policy")).isZero();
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

    private double decisions(String service, String result, String reason) {
        var counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", "consumer", "service", service, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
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
            this(type, "tri", serviceInterface, during);
        }

        private RecordingInvoker(Class<T> type, String protocol, String serviceInterface, Runnable during) {
            this.type = type;
            this.url = URL.valueOf(protocol + "://127.0.0.1:50051/" + serviceInterface + "?interface=" + serviceInterface)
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
