package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.builders.InternalServiceConfigBuilder;
import org.apache.dubbo.config.metadata.ConfigurableMetadataServiceExporter;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.metadata.MetadataServiceV2;
import org.apache.dubbo.registry.client.metadata.MetadataServiceDelegation;
import org.apache.dubbo.registry.client.metadata.MetadataServiceDelegationV2;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.InetAddress;
import java.util.Map;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 补审 I-1：身份过滤器是执行策略的地方，任何配置都不能把它去掉。启动模式不是 off 时，服务或引用最终的 filter 配置（提供方或
 * 消费方配置与服务、引用自己的配置按 Dubbo 的规则拼在一起，含 Nacos 外部配置）去掉了身份过滤器，就在导出或引用之前失败，
 * 不放出一个不核对身份的提供方或消费方。
 */
@Tag("tls")
class IdentityFilterGuardTlsIntegrationTest {

    private TlsDubboHarness harness;

    @AfterEach
    void tearDown() {
        if (harness != null) {
            harness.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = RpcSecurityMode.class, names = {"PERMISSIVE", "STRICT"})
    void exportWithTheIdentityFilterRemovedFails(RpcSecurityMode mode) {
        harness = new TlsDubboHarness(mode, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));

        assertThatThrownBy(() -> harness.export(user, RetryProbeService.class, new IdentityRecordingProvider(), null,
                "-kellenServiceIdentity"))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    @Test
    void exportWithAllDefaultFiltersRemovedFails() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));

        assertThatThrownBy(() -> harness.export(user, RetryProbeService.class, new IdentityRecordingProvider(), null, "-default"))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    /** 复查者的探针：Dubbo 从注册中心分组读到的外部配置里写一行提供方 filter。 */
    @Test
    void providerFilterFromExternalConfigurationCannotRemoveTheIdentityFilter() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        user.modelEnvironment().updateAppExternalConfigMap(Map.of("dubbo.provider.filter", "-kellenServiceIdentity"));

        assertThatThrownBy(() -> harness.export(user, new IdentityRecordingProvider()))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    /** 去掉全部默认过滤器、再显式列回身份与事务令牌过滤器：身份过滤器仍在，照常导出并执行白名单。 */
    @Test
    void identityFilterListedExplicitlyAfterRemovingDefaultsIsAllowedAndStillEnforces() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                RetryProbeService.class, provider, null, "-default,kellenServiceIdentity,kellenTxnTokenProvider");
        RetryProbeService outsider = harness.refer(harness.withIdentity("mcp", harness.identity("mcp")), service);

        assertThatThrownBy(() -> outsider.read("x")).isInstanceOf(RpcException.class);
        assertThat(provider.invocations.get()).isZero();
    }

    /** 启动模式是 off（不装身份）：本来就不核对身份，filter 怎么配都不管。 */
    @Test
    void offModeDoesNotCheckFilters() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.plaintext("user"), RetryProbeService.class,
                new IdentityRecordingProvider(), null, "-kellenServiceIdentity");

        assertThat(service.isExported()).isTrue();
    }

    /**
     * 2.1.5 上线复验发现：Dubbo 自己导出元数据服务时用 InternalServiceConfigBuilder 在内部模块建服务，固定 filter=-default
     * （框架接口不经过滤器链）。守卫把它当成“配置去掉了身份过滤器”拒绝导出，提供方就没有 MetadataService 与 MetadataServiceV2，
     * 消费方本地元数据缓存未命中时取不到提供方元数据、找不到服务。这里走 Dubbo 自己的导出器，建法与 ExporterDeployListener 相同。
     */
    @ParameterizedTest
    @EnumSource(value = RpcSecurityMode.class, names = {"PERMISSIVE", "STRICT"})
    void dubboExportsItsOwnMetadataServicesWhileTheGuardIsEnforced(RpcSecurityMode mode) {
        harness = new TlsDubboHarness(mode, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        ApplicationConfig application = user.getApplicationConfigManager().getApplicationOrElseThrow();
        application.setMetadataServiceProtocol("tri");
        application.setMetadataServicePort(TlsDubboHarness.freePort());
        user.getApplicationConfigManager().addProtocol(loopbackTriple());
        ConfigurableMetadataServiceExporter exporter = new ConfigurableMetadataServiceExporter(user,
                user.getBeanFactory().getOrRegisterBean(MetadataServiceDelegation.class),
                user.getBeanFactory().getOrRegisterBean(MetadataServiceDelegationV2.class));
        try {
            exporter.export();

            assertThat(exporter.getExportedUrls()).extracting(URL::getServiceInterface)
                    .containsExactlyInAnyOrder(MetadataService.class.getName(), MetadataServiceV2.class.getName());
        } finally {
            exporter.unexport();
        }
    }

    /** 只放过 Dubbo 内部模块里的这两个接口：业务模块里导出同名接口并去掉身份过滤器，照样拒绝。 */
    @Test
    void metadataInterfaceExportedFromABusinessModuleIsStillChecked() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        MetadataServiceDelegation delegation = user.getBeanFactory().getOrRegisterBean(MetadataServiceDelegation.class);

        assertThatThrownBy(() -> harness.export(user, MetadataService.class, delegation, null, "-default"))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    /**
     * Dubbo 的其他内部服务（指标服务、MCP 等，同样由 InternalServiceConfigBuilder 建、filter=-default）不放过：打开它们之前要先定
     * 身份怎么核对，启动失败比悄悄放出一个不核对身份的服务好。
     */
    @Test
    void otherDubboInternalServicesWithoutTheIdentityFilterStillFail() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        user.getApplicationConfigManager().addProtocol(loopbackTriple());
        ServiceConfig<RetryProbeService> internal = InternalServiceConfigBuilder.<RetryProbeService>newBuilder(user)
                .interfaceClass(RetryProbeService.class)
                .protocol("tri")
                .port(TlsDubboHarness.freePort())
                .registryId("internal-probe-registry")
                .ref(new IdentityRecordingProvider())
                .build();

        assertThatThrownBy(internal::export).hasStackTraceContaining("kellenServiceIdentity");
    }

    @Test
    void referenceWithTheExpectationFilterRemovedFails() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        ReferenceConfig<RetryProbeService> reference = harness.reference(harness.withIdentity("ai", harness.identity("ai")),
                RetryProbeService.class, TlsDubboHarness.address(service));
        reference.setFilter("-kellenServerExpectation");

        assertThatThrownBy(reference::get).hasStackTraceContaining("kellenServerExpectation");
    }

    @Test
    void consumerFilterFromExternalConfigurationCannotRemoveTheExpectationFilter() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        ApplicationModel ai = harness.withIdentity("ai", harness.identity("ai"));
        ai.modelEnvironment().updateAppExternalConfigMap(Map.of("dubbo.consumer.filter", "-default"));

        assertThatThrownBy(() -> harness.refer(ai, service)).hasStackTraceContaining("kellenServerExpectation");
    }

    /** 应用级的 Triple 协议配置，只监听回环地址（内部服务的协议配置会并入它的主机）。 */
    private static ProtocolConfig loopbackTriple() {
        ProtocolConfig triple = new ProtocolConfig("tri");
        triple.setHost(InetAddress.getLoopbackAddress().getHostAddress());
        return triple;
    }
}
