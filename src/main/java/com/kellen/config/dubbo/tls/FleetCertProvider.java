package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.mtls.FleetTlsContexts;
import com.kellen.security.rpc.RpcSecurityMode;
import io.netty.handler.ssl.SslContext;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.ssl.AuthPolicy;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.CertProvider;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.remoting.transport.netty4.ssl.FleetClientTls;

import java.net.SocketAddress;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dubbo 证书提供器（公共 SPI {@code CertProvider}）。
 *
 * <ul>
 *     <li>提供方：Dubbo 每条新连接来取一次，给当前证书，按生效模式给出 {@code AuthPolicy}；每条连接都完整握手，
 *     不让对方凭旧会话接着连（{@link PerConnectionCert}）。</li>
 *     <li>消费端：给一份长期用的 TLS 上下文（{@link FleetTlsContexts#nettyClient}），每次握手现取证书与信任包，所以换证书不用通知
 *     Dubbo；握手时就要求对方是本信任域里的身份，不核主机名（证书里只有服务名，没有 IP）。对方是不是该接口的提供方，由
 *     {@link ServerIdentityClientStreamFactory} 在建流前另核。</li>
 * </ul>
 *
 * <p>排在 Dubbo 内置实现之前（{@code DubboCertProvider} 为 0，{@code SSLConfigCertProvider} 为
 * {@code Integer.MAX_VALUE - 10000}）。模式不是 {@code off} 时绝不返回空：返回空会落到内置实现，而它读证书失败会接受明文。
 */
@Activate(order = -1000)
public class FleetCertProvider implements CertProvider {

    /** 每个身份来源一份客户端上下文。Dubbo 给每个框架各建一个本类的实例，缓存随实例一起回收。 */
    private final Map<WorkloadIdentitySource, SslContext> clientContexts = new ConcurrentHashMap<>();

    /**
     * Dubbo 按 SPI 创建。
     */
    public FleetCertProvider() {
    }

    @Override
    public boolean isSupport(URL address) {
        // 本 JVM 启动模式不是 off 却没装身份桥时也认领，随后拒绝，不让内置实现接管（证书文件缺失时会退回明文）。
        return installed(address).isPresent() || DubboIdentityBridge.missingWhileEnabled(address.getOrDefaultApplicationModel());
    }

    @Override
    public boolean isSupport(URL address, SocketAddress remoteAddress) {
        return isSupport(address);
    }

    @Override
    public ProviderCert getProviderConnectionConfig(URL localAddress) {
        return getProviderConnectionConfig(localAddress, null);
    }

    @Override
    public ProviderCert getProviderConnectionConfig(URL localAddress, SocketAddress remoteAddress) {
        DubboIdentityBridge.Installed installed = require(localAddress);
        WorkloadIdentity identity = identity(installed);
        AuthPolicy policy = installed.effectiveMode() == RpcSecurityMode.STRICT ? AuthPolicy.CLIENT_AUTH : AuthPolicy.NONE;
        return new PerConnectionCert(identity, policy);
    }

    @Override
    public Cert getConsumerConnectionConfig(URL remoteAddress) {
        DubboIdentityBridge.Installed installed = require(remoteAddress);
        String trustDomain = identity(installed).id().trustDomain();
        return FleetClientTls.cert(clientContexts.computeIfAbsent(installed.source(),
                source -> FleetTlsContexts.nettyClient(source, FleetTlsContexts.inTrustDomain(trustDomain))));
    }

    private static Optional<DubboIdentityBridge.Installed> installed(URL url) {
        return DubboIdentityBridge.forModel(url.getOrDefaultApplicationModel())
                .filter(installed -> installed.startupMode() != RpcSecurityMode.OFF);
    }

    private static DubboIdentityBridge.Installed require(URL url) {
        return installed(url).orElseThrow(() -> new IllegalStateException(
                "服务身份还没装好（或启动模式是 off），拒绝建 TLS 连接、也不退回明文：" + url.getAddress()));
    }

    private static WorkloadIdentity identity(DubboIdentityBridge.Installed installed) {
        try {
            WorkloadIdentity identity = installed.source().current();
            if (identity == null) {
                throw new IllegalStateException("身份来源没有当前身份");
            }
            return identity;
        } catch (RuntimeException e) {
            throw new IllegalStateException("服务身份不可用，拒绝退回明文：" + e.getMessage(), e);
        }
    }

    /**
     * 故意用子类：类型恰好是 {@link ProviderCert} 时，Dubbo 3.3.8 长期复用同一份服务端上下文，对方断线后凭旧的 TLS 会话就能接着连，不再
     * 出示证书，证书过期了也一样。给子类，它就给每条连接新建一份，每次都重新核对对方的证书。
     */
    private static final class PerConnectionCert extends ProviderCert {

        PerConnectionCert(WorkloadIdentity identity, AuthPolicy policy) {
            super(identity.chainPem(), identity.privateKeyPem(), identity.trustBundlePem(), policy);
        }
    }
}
