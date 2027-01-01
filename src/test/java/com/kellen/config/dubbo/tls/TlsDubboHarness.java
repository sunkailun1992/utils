package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MethodConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.remoting.transport.netty4.ssl.FleetClientTls;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

/**
 * 不经 Spring 起 Triple 加 TLS 的测试支架（做法同 ConsumerRetryTripleIntegrationTest 与实测代码）：每个“服务”一个
 * FrameworkModel，各自按应用模型安装身份，消费方直连。TripleProtocol#destroy 会关掉本进程所有框架的服务端，所以只在用例
 * 结束时统一销毁。
 *
 * <p>每次导出取一个空闲端口：端口填 -1 时 Dubbo 按协议名在整个进程里只取一次随机端口（ServiceConfig 的静态表），服务端
 * 又按地址全进程共用（PortUnificationExchanger），同一用例里第二个应用的提供方会挤进第一个应用的服务端。取空闲端口与 Dubbo
 * 绑定之间有空档，端口可能被别的连接或服务拿去（Address already in use）：这时换一个端口重新导出，至多 {@value #EXPORT_ATTEMPTS} 次。</p>
 */
final class TlsDubboHarness implements AutoCloseable {

    static final String SERVICE = RetryProbeService.class.getName();

    /** 一次导出最多试几个端口（含第一个）。 */
    static final int EXPORT_ATTEMPTS = 5;

    final TestPki pki = TestPki.create("github-dev");

    final RpcSecurityProperties policy = new RpcSecurityProperties();

    private final List<FrameworkModel> frameworks = new ArrayList<>();

    private final List<ServiceConfig<?>> services = new ArrayList<>();

    private final List<ReferenceConfig<?>> references = new ArrayList<>();

    /** 每次导出取端口的来源，测试支架自己的用例可以换掉。 */
    IntSupplier ports = TlsDubboHarness::freePort;

    TlsDubboHarness(RpcSecurityMode mode, Map<String, RpcSecurityProperties.ServiceRule> rules) {
        policy.setMode(mode);
        policy.setTrustDomain("github-dev");
        policy.setServices(rules);
    }

    static Map<String, RpcSecurityProperties.ServiceRule> rules(String provider, String... callers) {
        Map<String, RpcSecurityProperties.ServiceRule> rules = new LinkedHashMap<>();
        rules.put(SERVICE, rule(provider, callers));
        return rules;
    }

    static RpcSecurityProperties.ServiceRule rule(String provider, String... callers) {
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider(provider);
        rule.setCallers(List.of(callers));
        return rule;
    }

    /** 带身份的应用：按策略的启动模式安装身份来源。 */
    ApplicationModel withIdentity(String name, WorkloadIdentitySource identity) {
        return withIdentity(name, identity, policy);
    }

    /** 带身份、用自己那份策略表的应用（两边的表不一致，比如策略推送有先后）。 */
    ApplicationModel withIdentity(String name, WorkloadIdentitySource identity, RpcSecurityProperties ownPolicy) {
        ApplicationModel application = application(name);
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(identity,
                new RpcAccessPolicy(() -> ownPolicy), ownPolicy.getMode()));
        return application;
    }

    /** 不装身份的应用：明文。 */
    ApplicationModel plaintext(String name) {
        return application(name);
    }

    /** 走 TLS、信任提供方的根、不出示客户端证书；其余（含不核主机名）同 FleetCertProvider 给的上下文，连接不会因为别的原因失败。 */
    ApplicationModel tlsWithoutClientCertificate(String name) {
        ApplicationModel application = application(name);
        try {
            SslContext trustOnly = SslContextBuilder.forClient().trustManager(pki.root()).endpointIdentificationAlgorithm(null).build();
            SuppliedCertProvider.register(application, () -> FleetClientTls.cert(trustOnly));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return application;
    }

    FakeIdentitySource identity(String service) {
        return new FakeIdentitySource(pki, service);
    }

    ServiceConfig<RetryProbeService> export(ApplicationModel application, RetryProbeService implementation) {
        return export(application, RetryProbeService.class, implementation, null);
    }

    /**
     * 导出一个接口。
     *
     * @param tag 灰度标签（{@code dubbo.tag}），没有就传 {@code null}
     */
    <T> ServiceConfig<T> export(ApplicationModel application, Class<T> type, T implementation, String tag) {
        return export(application, type, implementation, tag, null);
    }

    /**
     * 导出一个接口，可指定服务上的 filter 配置。端口在取到之后被占用时换一个端口、在新模块里重新导出，至多
     * {@value #EXPORT_ATTEMPTS} 次；别的失败照抛。没导出成功的那份留到 {@link #close()} 随框架一起销毁。
     *
     * @param tag    灰度标签（{@code dubbo.tag}），没有就传 {@code null}
     * @param filter 服务上的 filter 配置，没有就传 {@code null}
     */
    <T> ServiceConfig<T> export(ApplicationModel application, Class<T> type, T implementation, String tag, String filter) {
        for (int attempt = 1; ; attempt++) {
            ServiceConfig<T> service = new ServiceConfig<>(application.newModule());
            service.setInterface(type);
            service.setRef(implementation);
            service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
            if (tag != null) {
                service.setTag(tag);
            }
            if (filter != null) {
                service.setFilter(filter);
            }
            ProtocolConfig protocol = new ProtocolConfig("tri", ports.getAsInt());
            protocol.setHost(InetAddress.getLoopbackAddress().getHostAddress());
            service.setProtocol(protocol);
            try {
                service.export();
            } catch (RuntimeException e) {
                if (attempt < EXPORT_ATTEMPTS && portTaken(e)) {
                    continue;
                }
                throw e;
            }
            services.add(service);
            return service;
        }
    }

    /** 导出失败是不是因为端口已被占用：Netty 绑定失败的 {@link BindException} 在 Dubbo 的 RemotingException 下面。 */
    private static boolean portTaken(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindException) {
                return true;
            }
        }
        return false;
    }

    RetryProbeService refer(ApplicationModel application, ServiceConfig<RetryProbeService> provider) {
        return reference(application, RetryProbeService.class, address(provider)).get();
    }

    /**
     * 建引用但不取代理，调用方还可以改超时、加参数。{@link RetryProbeService} 的 {@code read} 声明幂等。
     *
     * @param url 直连地址，多个用分号隔开
     */
    <T> ReferenceConfig<T> reference(ApplicationModel application, Class<T> type, String url) {
        ReferenceConfig<T> reference = new ReferenceConfig<>(application.newModule());
        reference.setInterface(type);
        reference.setUrl(url);
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        reference.setTimeout(3000);
        if (type == RetryProbeService.class) {
            MethodConfig read = new MethodConfig();
            read.setName("read");
            read.setParameters(Map.of("idempotent", "true"));
            reference.setMethods(List.of(read));
        }
        references.add(reference);
        return reference;
    }

    /** 提供方的直连地址（回环地址加导出的端口）。 */
    static String address(ServiceConfig<?> provider) {
        return "tri://" + InetAddress.getLoopbackAddress().getHostAddress() + ":"
                + provider.getExportedUrls().get(0).getPort() + "/" + provider.getInterface();
    }

    @Override
    public void close() {
        references.forEach(ReferenceConfig::destroy);
        services.forEach(ServiceConfig::unexport);
        frameworks.forEach(FrameworkModel::destroy);
        DubboIdentityBridge.clear();
        SuppliedCertProvider.clear();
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

    /**
     * 在消费方要连的回环地址上取端口。Dubbo 把 127.* 当作任意地址、绑在通配地址上，绑不到回环；通配地址取到的端口号在 macOS 上
     * 可能正被别的进程在 127.0.0.1 上监听，消费方连过去进了那个进程。在回环地址上取，内核不会分到这样的端口。
     */
    static int freePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
