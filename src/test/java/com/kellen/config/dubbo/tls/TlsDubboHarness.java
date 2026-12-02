package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MethodConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 不经 Spring 起 Triple 加 TLS 的测试支架（做法同 ConsumerRetryTripleIntegrationTest 与实测代码）：每个“服务”一个
 * FrameworkModel，各自按应用模型安装身份；提供方只绑回环地址，消费方直连。TripleProtocol#destroy 会关掉本进程所有框架的
 * 服务端，所以只在用例结束时统一销毁。
 */
final class TlsDubboHarness implements AutoCloseable {

    static final String SERVICE = RetryProbeService.class.getName();

    final TestPki pki = TestPki.create("github-dev");

    final RpcSecurityProperties policy = new RpcSecurityProperties();

    private final List<FrameworkModel> frameworks = new ArrayList<>();

    private final List<ServiceConfig<?>> services = new ArrayList<>();

    private final List<ReferenceConfig<?>> references = new ArrayList<>();

    TlsDubboHarness(RpcSecurityMode mode, Map<String, RpcSecurityProperties.ServiceRule> rules) {
        policy.setMode(mode);
        policy.setTrustDomain("github-dev");
        policy.setServices(rules);
    }

    static Map<String, RpcSecurityProperties.ServiceRule> rules(String provider, String... callers) {
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider(provider);
        rule.setCallers(List.of(callers));
        Map<String, RpcSecurityProperties.ServiceRule> rules = new LinkedHashMap<>();
        rules.put(SERVICE, rule);
        return rules;
    }

    /** 带身份的应用：按策略的启动模式安装身份来源。 */
    ApplicationModel withIdentity(String name, FakeIdentitySource identity) {
        ApplicationModel application = application(name);
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(identity,
                new RpcAccessPolicy(() -> policy), policy.getMode()));
        return application;
    }

    /** 不装身份的应用：明文。 */
    ApplicationModel plaintext(String name) {
        return application(name);
    }

    /** 走 TLS、只带信任包、不出示客户端证书。 */
    ApplicationModel tlsWithoutClientCertificate(String name) {
        ApplicationModel application = application(name);
        TrustOnlyCertProvider.register(application, new FakeIdentitySource(pki, name).current().trustBundlePem());
        return application;
    }

    FakeIdentitySource identity(String service) {
        return new FakeIdentitySource(pki, service);
    }

    ServiceConfig<RetryProbeService> export(ApplicationModel application, RetryProbeService implementation) {
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(application.newModule());
        service.setInterface(RetryProbeService.class);
        service.setRef(implementation);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        ProtocolConfig protocol = new ProtocolConfig("tri", -1);
        protocol.setHost(InetAddress.getLoopbackAddress().getHostAddress());
        service.setProtocol(protocol);
        service.export();
        services.add(service);
        return service;
    }

    RetryProbeService refer(ApplicationModel application, ServiceConfig<RetryProbeService> provider) {
        ReferenceConfig<RetryProbeService> reference = new ReferenceConfig<>(application.newModule());
        reference.setInterface(RetryProbeService.class);
        reference.setUrl("tri://" + InetAddress.getLoopbackAddress().getHostAddress() + ":"
                + provider.getExportedUrls().get(0).getPort() + "/" + SERVICE);
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        reference.setTimeout(3000);
        MethodConfig read = new MethodConfig();
        read.setName("read");
        read.setParameters(Map.of("idempotent", "true"));
        reference.setMethods(List.of(read));
        references.add(reference);
        return reference.get();
    }

    @Override
    public void close() {
        references.forEach(ReferenceConfig::destroy);
        services.forEach(ServiceConfig::unexport);
        frameworks.forEach(FrameworkModel::destroy);
        DubboIdentityBridge.clear();
        TrustOnlyCertProvider.clear();
    }

    private ApplicationModel application(String name) {
        FrameworkModel framework = new FrameworkModel();
        frameworks.add(framework);
        ApplicationModel application = framework.defaultApplication();
        application.modelEnvironment().updateAppConfigMap(Map.of("dubbo.protocol.triple.rest.enabled", "false"));
        ApplicationConfig config = new ApplicationConfig(name);
        config.setQosEnable(false);
        config.setShutwait("100");
        application.getApplicationConfigManager().setApplication(config);
        return application;
    }

    static String localHost() {
        return NetUtils.getLocalHost();
    }
}
