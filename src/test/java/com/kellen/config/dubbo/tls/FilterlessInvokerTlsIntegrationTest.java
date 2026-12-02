package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.rpc.RpcSecurityMode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.metadata.InstanceMetadataChangedListener;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.remoting.http12.rest.OpenAPIRequest;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 加 TLS（只在 tlsTest 里跑）：Dubbo 自己建的引用不带过滤器链——3.3.7 的 MetadataUtils#referProxy 取协议时
 * 不要包装（{@code getExtension(协议, false)}），开了 auth 也只挂 {@code -default,consumersign}——消费方期望过滤器不执行，
 * 调用线程上没有期望。建流时要按这次调用自带的接口名求期望，规则与期望过滤器相同：表里的接口核对提供方，框架接口接受信任域内
 * 任意身份，表里没有的接口严格模式拒绝、宽松模式只记“本该拒绝”。
 */
@Tag("tls")
class FilterlessInvokerTlsIntegrationTest {

    private static final String METADATA_SERVICE = MetadataService.class.getName();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final List<Invoker<?>> invokers = new ArrayList<>();

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void tearDown() {
        invokers.forEach(Invoker::destroy);
        if (harness != null) {
            harness.close();
        }
        Metrics.globalRegistry.remove(registry);
    }

    /**
     * 补审 I-1：不经过滤器链的调用只认 Dubbo 内部的元数据接口。业务接口的调用不经过滤器链，只可能是过滤器被配置去掉了（导出与引用时
     * 另有兜底拒绝），这里不再按调用自带的接口名求期望——应用级服务发现时那个名字（URL 路径）由对端提供——两种模式都按求不出期望拒绝。
     */
    @ParameterizedTest
    @EnumSource(value = RpcSecurityMode.class, names = {"STRICT", "PERMISSIVE"})
    void businessInterfaceWithoutTheFilterChainIsRejectedWithNoExpectation(RpcSecurityMode mode) {
        harness = new TlsDubboHarness(mode, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService probe = filterless(harness.withIdentity("ai", harness.identity("ai")), RetryProbeService.class,
                TlsDubboHarness.address(service));

        assertThatThrownBy(() -> probe.read("k")).isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("consumer", "unknown", "rejected", "no_expectation")).isEqualTo(1.0);
        assertThat(decisions("consumer", TlsDubboHarness.SERVICE, "allowed", "allowed")).isZero();
    }

    /** 补审 I-1：调用自带的接口名（URL 路径）写成 Dubbo 框架包下的名字，也不能借框架接口“信任域内任意身份”的宽松规则发出去。 */
    @Test
    void frameworkLookingPathOnABusinessCallGetsNoLeniency() {
        harness = new TlsDubboHarness(STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        String spoofed = "tri://" + InetAddress.getLoopbackAddress().getHostAddress() + ":"
                + service.getExportedUrls().get(0).getPort() + "/org.apache.dubbo.metadata.Spoofed";
        RetryProbeService probe = filterless(harness.withIdentity("ai", harness.identity("ai")), RetryProbeService.class, spoofed);

        assertThatThrownBy(() -> probe.read("k")).isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("consumer", "unknown", "rejected", "no_expectation")).isEqualTo(1.0);
        assertThat(decisions("consumer", "org.apache.dubbo.metadata.Spoofed", "allowed", "allowed")).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = RpcSecurityMode.class, names = {"STRICT", "PERMISSIVE"})
    void wrongServerWithoutTheFilterChainReceivesNoRequest(RpcSecurityMode mode) {
        harness = new TlsDubboHarness(mode, rules("user", "ai"));
        IdentityRecordingProvider impostor = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("rag", harness.identity("rag")), impostor);
        RetryProbeService probe = filterless(harness.withIdentity("ai", harness.identity("ai")), RetryProbeService.class,
                TlsDubboHarness.address(service));

        assertThatThrownBy(() -> probe.read("k")).isInstanceOf(RpcException.class);

        assertThat(impostor.invocations.get()).isZero();
        assertThat(decisions("consumer", "unknown", "rejected", "no_expectation")).isEqualTo(1.0);
    }

    /** 照 Dubbo 取提供方元数据的做法调 MetadataService：框架接口不在策略表里，接受信任域内任意身份，两端都放行。 */
    @Test
    void metadataServiceCalledTheWayDubboDoesIsAllowedWithinTheTrustDomainInStrict() {
        harness = new TlsDubboHarness(STRICT, Map.of());
        ServiceConfig<MetadataService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                MetadataService.class, new FakeMetadataService("user"), null);
        MetadataService metadata = filterless(harness.withIdentity("ai", harness.identity("ai")), MetadataService.class,
                TlsDubboHarness.address(service));

        assertThat(metadata.serviceName()).isEqualTo("user");

        assertThat(decisions("consumer", METADATA_SERVICE, "allowed", "allowed")).isEqualTo(1.0);
        assertThat(decisions("provider", METADATA_SERVICE, "allowed", "allowed")).isEqualTo(1.0);
        assertThat(decisions("consumer", "unknown", "rejected", "no_expectation")).isZero();
    }

    @Test
    void unlistedInterfaceWithoutTheFilterChainIsRejectedInStrict() {
        harness = new TlsDubboHarness(STRICT, Map.of());
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService probe = filterless(harness.withIdentity("ai", harness.identity("ai")), RetryProbeService.class,
                TlsDubboHarness.address(service));

        // 拒绝发生在 invoker 内的建流处，Triple 把它包成一般的调用失败（错误码不再是 FORBIDDEN），所以看决定与提供方
        assertThatThrownBy(() -> probe.read("k")).isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("consumer", "unknown", "rejected", "no_expectation")).isEqualTo(1.0);
    }

    @Test
    void unlistedInterfaceWithoutTheFilterChainIsRejectedInPermissiveToo() {
        harness = new TlsDubboHarness(PERMISSIVE, Map.of());
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService probe = filterless(harness.withIdentity("ai", harness.identity("ai")), RetryProbeService.class,
                TlsDubboHarness.address(service));

        assertThatThrownBy(() -> probe.read("k")).isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("consumer", "unknown", "rejected", "no_expectation")).isEqualTo(1.0);
    }

    /**
     * 照 Dubbo 3.3.7 的 MetadataUtils#referProxy 建引用：在内部模块登记服务描述与消费者（元数据服务的描述 Dubbo 已登记，业务接口要先登记），取不带包装（因而没有过滤器链）的协议建
     * invoker，再用代理工厂拿代理。
     */
    private <T> T filterless(ApplicationModel application, Class<T> type, String address) {
        URL url = URL.valueOf(address).addParameter("side", "consumer").addParameter("check", "false")
                .addParameter("timeout", "3000").setScopeModel(application.getInternalModule());
        ModuleModel internal = application.getInternalModule();
        ServiceDescriptor descriptor = internal.getServiceRepository().registerService(type);
        ConsumerModel consumer = internal.registerInternalConsumer(type, url, descriptor);
        Protocol protocol = application.getExtensionLoader(Protocol.class).getExtension(url.getProtocol(), false);
        Invoker<T> invoker = protocol.refer(type, url.setServiceModel(consumer));
        invokers.add(invoker);
        return application.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension().getProxy(invoker);
    }

    private double decisions(String side, String service, String result, String reason) {
        Counter counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", side, "service", service, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    /** 提供方的 MetadataService：只答服务名，其余用不到。 */
    private record FakeMetadataService(String name) implements MetadataService {

        @Override
        public String serviceName() {
            return name;
        }

        @Override
        public URL getMetadataURL() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SortedSet<String> getExportedURLs(String serviceInterface, String group, String version, String protocol) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getServiceDefinition(String serviceKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MetadataInfo getMetadataInfo(String revision) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<MetadataInfo> getMetadataInfos() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void exportInstanceMetadata(String instanceMetadata) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, InstanceMetadataChangedListener> getInstanceMetadataChangedListenerMap() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getAndListenInstanceMetadata(String consumerId, InstanceMetadataChangedListener listener) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getOpenAPI(OpenAPIRequest request) {
            throw new UnsupportedOperationException();
        }
    }
}
