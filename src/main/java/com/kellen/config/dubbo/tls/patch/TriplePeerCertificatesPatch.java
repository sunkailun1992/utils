package com.kellen.config.dubbo.tls.patch;

import io.netty.util.AttributeKey;
import io.netty.util.NetUtil;
import org.apache.dubbo.remoting.Constants;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * 过渡补丁 2：提供方读对端证书链。
 *
 * <p>上游现状：Dubbo 3.3.8 给 {@code HttpChannel} 加了 {@code sslSession()}，但过滤器拿得到的请求与响应对象都不给出通道，当前调用的
 * TLS 会话仍没有公共取法。做法照设计“实测记录”：按提供方地址在
 * {@code PortUnificationExchanger.getServers()} 里找服务端，按远端地址取连接，反射调包内类 {@code NettyChannel} 的
 * {@code getNioChannel()}，读通道属性 {@code ssl-session}。任何一步取不到都按“没有身份”处理。Triple 交给过滤器的远端地址是
 * 未解析的（只有主机字符串与端口），按 IP 字面量就地转成已解析的地址再查，不做 DNS 查询。
 *
 * <p>删除条件：过滤器能经公共接口取到当前调用的 TLS 会话。守护测试 {@code TriplePeerCertificatesPatchGuardTest} 在 Dubbo
 * 内部结构变化时失败。
 */
public final class TriplePeerCertificatesPatch {

    private static final Logger log = LoggerFactory.getLogger(TriplePeerCertificatesPatch.class);

    private static final AttributeKey<SSLSession> SSL_SESSION = AttributeKey.valueOf(Constants.SSL_SESSION_KEY);

    /** 每次调用都要读：{@code getNioChannel} 按通道类查一次、缓存（{@code NettyChannel} 之外的通道类没有这个方法，缓存为空）。 */
    private static final ClassValue<Optional<Method>> GET_NIO_CHANNEL = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            try {
                Method method = type.getMethod("getNioChannel");
                method.setAccessible(true);
                return Optional.of(method);
            } catch (NoSuchMethodException | RuntimeException notAvailable) {
                log.debug("通道类 {} 读不到 getNioChannel，它的连接按没有身份处理：{}", type.getName(), notAvailable.toString());
                return Optional.empty();
            }
        }
    };

    private TriplePeerCertificatesPatch() {
    }

    /**
     * 取对端证书链。
     *
     * @param providerAddress 提供方地址（调用者 URL 的 {@code host:port}）
     * @param remote          对端地址
     * @return 对端证书链，叶子在前；明文连接、对端没出示证书或任何一步取不到时为空
     */
    public static Optional<List<X509Certificate>> peerChain(String providerAddress, InetSocketAddress remote) {
        InetSocketAddress peer = remote == null ? null : resolvedLiteral(remote);
        if (providerAddress == null || peer == null) {
            return Optional.empty();
        }
        try {
            RemotingServer server = PortUnificationExchanger.getServers().get(providerAddress);
            org.apache.dubbo.remoting.Channel channel = server == null ? null : server.getChannel(peer);
            io.netty.channel.Channel netty = channel == null ? null : nioChannel(channel);
            if (netty == null || !netty.hasAttr(SSL_SESSION)) {
                return Optional.empty();
            }
            SSLSession session = netty.attr(SSL_SESSION).get();
            if (session == null) {
                return Optional.empty();
            }
            List<X509Certificate> chain = Arrays.stream(session.getPeerCertificates())
                    .filter(X509Certificate.class::isInstance)
                    .map(X509Certificate.class::cast)
                    .toList();
            return chain.isEmpty() ? Optional.empty() : Optional.of(chain);
        } catch (SSLPeerUnverifiedException noClientCertificate) {
            return Optional.empty();
        } catch (RuntimeException | ReflectiveOperationException e) {
            log.debug("读不到对端证书，按没有身份处理：{}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 未解析的地址只接受 IP 字面量，转成已解析的地址；不是 IP 字面量就返回空，不做 DNS 查询。 */
    static InetSocketAddress resolvedLiteral(InetSocketAddress remote) {
        if (!remote.isUnresolved()) {
            return remote;
        }
        InetAddress literal = NetUtil.createInetAddressFromIpAddressString(remote.getHostString());
        return literal == null ? null : new InetSocketAddress(literal, remote.getPort());
    }

    /** {@code NettyChannel} 是包内类，{@code getNioChannel} 只能反射调用。 */
    private static io.netty.channel.Channel nioChannel(org.apache.dubbo.remoting.Channel channel)
            throws ReflectiveOperationException {
        Optional<Method> method = GET_NIO_CHANNEL.get(channel.getClass());
        if (method.isEmpty()) {
            return null;
        }
        Object netty = method.get().invoke(channel);
        return netty instanceof io.netty.channel.Channel nettyChannel ? nettyChannel : null;
    }
}
