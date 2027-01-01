package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import io.netty.handler.ssl.SslContext;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.ssl.AuthPolicy;
import org.apache.dubbo.common.ssl.CertProvider;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.remoting.transport.netty4.ssl.SslContexts;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static com.kellen.security.rpc.RpcSecurityMode.OFF;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 证书提供器排在 Dubbo 内置实现之前，按 URL 所属的应用模型取身份；提供方每条新连接取当前证书，消费端给一份长期用的 TLS 上下文；
 * 严格模式要客户端证书，宽松模式也收明文；模式不是 off 时绝不返回空（返回空会落到内置实现，而它读证书失败会接受明文）。
 */
class FleetCertProviderTest {

    private final TestPki pki = TestPki.create("github-dev");

    private final FleetCertProvider provider = new FleetCertProvider();

    private final InetSocketAddress remote = new InetSocketAddress("127.0.0.1", 40000);

    private FrameworkModel framework;

    private ApplicationModel first;

    private ApplicationModel second;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        first = framework.newApplication();
        second = framework.newApplication();
    }

    @AfterEach
    void tearDown() {
        DubboIdentityBridge.clear();
        framework.destroy();
    }

    @Test
    void strictRequiresClientCertificatesAndPermissiveAcceptsPlaintext() {
        DubboIdentityBridge.install(first, installed(new FakeIdentitySource(pki, "user"), STRICT, STRICT));
        DubboIdentityBridge.install(second, installed(new FakeIdentitySource(pki, "user"), PERMISSIVE, PERMISSIVE));

        assertThat(provider.getProviderConnectionConfig(url(first), remote).getAuthPolicy()).isEqualTo(AuthPolicy.CLIENT_AUTH);
        assertThat(provider.getProviderConnectionConfig(url(second), remote).getAuthPolicy()).isEqualTo(AuthPolicy.NONE);
    }

    @Test
    void liveOffAfterANonOffStartIsTreatedAsPermissive() {
        DubboIdentityBridge.install(first, installed(new FakeIdentitySource(pki, "user"), STRICT, OFF));

        assertThat(provider.isSupport(url(first))).isTrue();
        assertThat(provider.getProviderConnectionConfig(url(first)).getAuthPolicy()).isEqualTo(AuthPolicy.NONE);
    }

    @Test
    void neverReturnsNullWhenNotOff() {
        FakeIdentitySource source = new FakeIdentitySource(pki, "user");
        source.failWith(new IllegalStateException("身份来源还没启动"));
        DubboIdentityBridge.install(first, installed(source, STRICT, STRICT));

        assertThatThrownBy(() -> provider.getConsumerConnectionConfig(url(first))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.getProviderConnectionConfig(url(first), remote)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void providersPickUpTheCurrentIdentityOnEveryCall() {
        FakeIdentitySource source = new FakeIdentitySource(pki, "user");
        DubboIdentityBridge.install(first, installed(source, STRICT, STRICT));
        byte[] before = provider.getProviderConnectionConfig(url(first), remote).getKeyCertChain();

        source.rotate("user");

        ProviderCert after = provider.getProviderConnectionConfig(url(first), remote);
        assertThat(after.getKeyCertChain()).isNotEqualTo(before).isEqualTo(source.current().chainPem());
        assertThat(after.getPrivateKey()).isEqualTo(source.current().privateKeyPem());
        assertThat(after.getTrustCert()).isEqualTo(source.current().trustBundlePem());
    }

    /**
     * 消费端交给 Dubbo 的是现成的 TLS 上下文，同一个身份来源只有一份、换证书以后还是它（每次握手现取证书，真实连接见
     * ConsumerCertificateRotationTlsIntegrationTest）；别的来源另有一份，不会拿错身份。
     */
    @Test
    void consumersShareOneLongLivedContextPerIdentitySource() {
        FakeIdentitySource source = new FakeIdentitySource(pki, "ai");
        DubboIdentityBridge.install(first, installed(source, STRICT, STRICT));
        DubboIdentityBridge.install(second, installed(new FakeIdentitySource(pki, "rag"), STRICT, STRICT));
        SslContext before = SslContexts.buildClientSslContext(url(first));

        source.rotate("ai");

        assertThat(before.isClient()).isTrue();
        assertThat(SslContexts.buildClientSslContext(url(first))).isSameAs(before);
        assertThat(SslContexts.buildClientSslContext(url(second))).isNotSameAs(before);
    }

    @Test
    void eachApplicationModelGetsItsOwnIdentity() {
        DubboIdentityBridge.install(first, installed(new FakeIdentitySource(pki, "user"), STRICT, STRICT));
        DubboIdentityBridge.install(second, installed(new FakeIdentitySource(pki, "ai"), STRICT, STRICT));

        assertThat(chainOf(first)).isEqualTo(DubboIdentityBridge.forModel(first).orElseThrow().source().current().chainPem());
        assertThat(chainOf(second)).isEqualTo(DubboIdentityBridge.forModel(second).orElseThrow().source().current().chainPem());
        assertThat(new String(chainOf(first), StandardCharsets.US_ASCII)).isNotEqualTo(new String(chainOf(second), StandardCharsets.US_ASCII));
    }

    @Test
    void offOrNotInstalledIsNotSupported() {
        assertThat(provider.isSupport(url(first))).isFalse();
        assertThat(provider.isSupport(url(first), remote)).isFalse();
        DubboIdentityBridge.install(first, installed(new FakeIdentitySource(pki, "user"), OFF, STRICT));
        assertThat(provider.isSupport(url(first))).isFalse();
        DubboIdentityBridge.install(second, installed(new FakeIdentitySource(pki, "user"), PERMISSIVE, PERMISSIVE));
        assertThat(provider.isSupport(url(second), remote)).isTrue();
    }

    @Test
    void theDefaultInstallationCoversModelsWithoutTheirOwn() {
        DubboIdentityBridge.installDefault(installed(new FakeIdentitySource(pki, "user"), STRICT, STRICT));

        assertThat(provider.isSupport(url(first))).isTrue();
        assertThat(provider.isSupport(url(second))).isTrue();
    }

    @Test
    void registeredAheadOfDubbosBuiltInProviders() {
        assertThat(framework.getExtensionLoader(CertProvider.class).getExtension("kellenFleet")).isInstanceOf(FleetCertProvider.class);
        java.util.List<String> order = framework.getExtensionLoader(CertProvider.class).getActivateExtensions().stream()
                .map(provider -> provider.getClass().getSimpleName()).toList();
        assertThat(order.indexOf("FleetCertProvider")).isNotNegative()
                .isLessThan(order.indexOf("DubboCertProvider"))
                .isLessThan(order.indexOf("SSLConfigCertProvider"));
    }

    /** 本 JVM 启动模式不是 off、身份桥却没装（排除了自动配置，或身份桥装好之前就触发了引用）：认领连接再拒绝，不让内置实现接管退回明文。 */
    @Test
    void missingBridgeInAJvmStartedOnRefusesInsteadOfLettingBuiltInProvidersTakeOver() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(PERMISSIVE);
        try {
            assertThat(provider.isSupport(url(first))).isTrue();
            assertThatThrownBy(() -> provider.getConsumerConnectionConfig(url(first))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> provider.getProviderConnectionConfig(url(first), remote)).isInstanceOf(IllegalStateException.class);
        } finally {
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
        assertThat(provider.isSupport(url(first))).as("JVM 启动时是 off 或没跑过后处理器：照旧不认领").isFalse();
    }

    private byte[] chainOf(ApplicationModel model) {
        return provider.getProviderConnectionConfig(url(model)).getKeyCertChain();
    }

    private static URL url(ApplicationModel model) {
        return URL.valueOf("tri://127.0.0.1:50051/com.kellen.rpc.user.UserRpcService").setScopeModel(model);
    }

    private static DubboIdentityBridge.Installed installed(FakeIdentitySource source, RpcSecurityMode startup, RpcSecurityMode live) {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(live);
        properties.setTrustDomain("github-dev");
        return new DubboIdentityBridge.Installed(source, new RpcAccessPolicy(() -> properties), startup);
    }
}
