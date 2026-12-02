package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.ssl.AuthPolicy;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.CertProvider;
import org.apache.dubbo.common.ssl.ProviderCert;

import java.net.SocketAddress;
import java.util.Optional;

/**
 * Dubbo 证书提供器（公共 SPI {@code CertProvider}）：从身份来源取当前证书，按生效模式给出 {@code AuthPolicy}。
 *
 * <p>排在 Dubbo 内置实现之前（{@code DubboCertProvider} 为 0，{@code SSLConfigCertProvider} 为
 * {@code Integer.MAX_VALUE - 10000}）。模式不是 {@code off} 时绝不返回空：返回空会落到内置实现，而它读证书失败会接受明文。
 */
@Activate(order = -1000)
public class FleetCertProvider implements CertProvider {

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
        return new ProviderCert(identity.chainPem(), identity.privateKeyPem(), identity.trustBundlePem(), policy);
    }

    @Override
    public Cert getConsumerConnectionConfig(URL remoteAddress) {
        WorkloadIdentity identity = identity(require(remoteAddress));
        return new Cert(identity.chainPem(), identity.privateKeyPem(), identity.trustBundlePem());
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
}
