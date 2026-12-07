package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static com.kellen.security.rpc.RpcSecurityMode.OFF;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 守卫把没写协议的引用限定为 Triple 协议族（{@code tri}、{@code grpc}）：只有它们在建流前核对服务端证书。提供方同时导出别的协议
 * 时，不限定的引用会按负载均衡随机选到别的协议的实例，被消费方期望过滤器按 {@code no_tls} 拒绝，也不会换实例重试。
 */
class IdentityFilterGuardTest {

    private final TestPki pki = TestPki.create("github-dev");

    private final FrameworkModel framework = new FrameworkModel();

    private final IdentityFilterGuard guard = new IdentityFilterGuard();

    @AfterEach
    void tearDown() {
        DubboIdentityBridge.clear();
        framework.destroy();
    }

    @Test
    void referenceWithoutAProtocolIsLimitedToTheTripleFamilyWhileEnforced() {
        ApplicationModel application = framework.newApplication();
        install(application, PERMISSIVE);
        ReferenceConfig<RetryProbeService> reference = reference(application, null);

        guard.postProcessReferConfig(reference);

        assertThat(reference.getProtocol()).isEqualTo("tri,grpc");
    }

    /** 写明的协议照旧（不是 Triple 的在调用时按 no_tls 拒绝）；off 模式与 Dubbo 内部模块的引用不动。 */
    @Test
    void explicitProtocolOffModeAndInternalReferencesAreLeftAlone() {
        ApplicationModel application = framework.newApplication();
        install(application, STRICT);
        ReferenceConfig<RetryProbeService> explicit = reference(application, "dubbo");
        ReferenceConfig<RetryProbeService> internal = new ReferenceConfig<>(application.getInternalModule());
        internal.setInterface(RetryProbeService.class);
        ApplicationModel off = framework.newApplication();
        install(off, OFF);
        ReferenceConfig<RetryProbeService> offReference = reference(off, null);

        guard.postProcessReferConfig(explicit);
        guard.postProcessReferConfig(internal);
        guard.postProcessReferConfig(offReference);

        assertThat(explicit.getProtocol()).isEqualTo("dubbo");
        assertThat(internal.getProtocol()).isNull();
        assertThat(offReference.getProtocol()).isNull();
    }

    /**
     * 事务令牌的过滤器（设计第三期）同身份过滤器一样不能被配置去掉：启动模式不是 off 时去掉了就拒绝引用或导出；去掉全部默认的再列回时，
     * 要把它一起列回。
     */
    @Test
    void excludingTheTxnFiltersFailsStartup() {
        ApplicationModel application = framework.newApplication();
        install(application, STRICT);
        ReferenceConfig<RetryProbeService> withoutConsumer = reference(application, null);
        withoutConsumer.setFilter("-kellenTxnTokenConsumer");
        ReferenceConfig<RetryProbeService> identityOnly = reference(application, null);
        identityOnly.setFilter("-default,kellenServerExpectation");
        ReferenceConfig<RetryProbeService> listedBack = reference(application, null);
        listedBack.setFilter("-default,kellenServerExpectation,kellenTxnTokenConsumer");

        assertThatThrownBy(() -> guard.postProcessReferConfig(withoutConsumer)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kellenTxnTokenConsumer");
        assertThatThrownBy(() -> guard.postProcessReferConfig(identityOnly)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kellenTxnTokenConsumer");
        guard.postProcessReferConfig(listedBack);

        ServiceConfig<RetryProbeService> withoutProvider = service(application, "-kellenTxnTokenProvider");
        ServiceConfig<RetryProbeService> providerIdentityOnly = service(application, "-default,kellenServiceIdentity");
        ServiceConfig<RetryProbeService> providerListedBack = service(application, "-default,kellenServiceIdentity,kellenTxnTokenProvider");

        assertThatThrownBy(() -> guard.postProcessServiceConfig(withoutProvider)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kellenTxnTokenProvider");
        assertThatThrownBy(() -> guard.postProcessServiceConfig(providerIdentityOnly)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kellenTxnTokenProvider");
        guard.postProcessServiceConfig(providerListedBack);
    }

    private ServiceConfig<RetryProbeService> service(ApplicationModel application, String filter) {
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(application.newModule());
        service.setInterface(RetryProbeService.class);
        service.setFilter(filter);
        return service;
    }

    private ReferenceConfig<RetryProbeService> reference(ApplicationModel application, String protocol) {
        ReferenceConfig<RetryProbeService> reference = new ReferenceConfig<>(application.newModule());
        reference.setInterface(RetryProbeService.class);
        reference.setProtocol(protocol);
        return reference;
    }

    private void install(ApplicationModel application, RpcSecurityMode mode) {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(mode);
        properties.setTrustDomain("github-dev");
        properties.setServices(TlsDubboHarness.rules("user", "ai"));
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "ai"),
                new RpcAccessPolicy(() -> properties), mode));
    }
}
