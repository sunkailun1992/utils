package org.apache.dubbo.remoting.transport.netty4.ssl;

import io.netty.handler.ssl.SslContext;
import org.apache.dubbo.common.ssl.Cert;

/**
 * 把我们自己的客户端 TLS 上下文原样交给 Dubbo。
 *
 * <p>放在 Dubbo 的包里，是因为能直接带上下文的 {@code RefreshingTcpSslContexts.PreparedClientCert} 只在包内可见。走公开接口（普通
 * {@link Cert}）有两处不合用：自定义证书提供器给的证书，Dubbo 在建连接客户端那一刻就固定下来，以后换证书、断线重连仍出示旧的
 * （{@code dubbo.ssl.refresh-interval-ms} 只管它自带的文件证书）；它还按实例地址核主机名，而我们的证书里只有服务名。</p>
 *
 * <p>删除条件：Dubbo 让自定义证书提供器给的证书也能更新，或者把直接给上下文的做法公开出来。
 * {@code ConsumerCertificateRotationTlsIntegrationTest#aPlainCertStillPinsTheOriginalCertificate} 守着，上游一改就变红；那个包内类改名
 * 或改参数时，这里直接编译不过。</p>
 */
public final class FleetClientTls {

    private FleetClientTls() {
    }

    /**
     * 消费端每建一条新连接都用这个上下文。
     *
     * @param context 客户端上下文，证书与信任包由它自己在每次握手时现取
     * @return 交给 Dubbo 的证书
     */
    public static Cert cert(SslContext context) {
        return new RefreshingTcpSslContexts.PreparedClientCert(() -> context);
    }
}
