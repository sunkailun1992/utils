package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.LocalRejection;
import com.kellen.config.dubbo.UnprocessedRequestFilter;
import com.kellen.config.dubbo.tls.patch.TripleRequestedServicePatch;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcAccessReason;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.ServerExpectation;
import io.netty.channel.Channel;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.netty.util.concurrent.Future;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.metadata.MetadataServiceV2;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.apache.dubbo.rpc.protocol.tri.h12.http2.Http2TripleClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * 消费方建流前核对服务端身份（公共 SPI {@code ClientStreamFactory}），排在内置建流工厂之前（order {@code -200}）。
 * 握手时只能核到“对方在本信任域里”（{@link FleetCertProvider}）：连接按地址共用，那时还不知道接下来调哪个接口。“这个接口该由哪个
 * 服务提供”要在建流前核，Dubbo 3.3.8 没有给它留扩展点，属过渡做法。
 *
 * <p>取 {@link ServerExpectationFilter} 放在调用线程上的期望，等这条连接的 TLS 握手完成（最多等本次调用的剩余时间，封顶 3 秒），
 * 读服务端证书的 SPIFFE ID；连接不是 TLS、TLS 层报错（握手失败）或身份与期望不符，都抛禁止访问，此时还没建流、没发请求帧，两种模式
 * 都拒绝。连接未就绪——取不到连接、连接已断开、握手没在等待时间内完成、握手途中连接断开——不是身份问题：不记身份判定，抛网络错误并
 * 标“未发出”，由统一重试处理。Dubbo 3.3.8 要握手成功才算连上，握手失败的连接多半到不了这里，调用先在
 * {@link UnprocessedRequestFilter} 按“未发出”失败。调用线程上没有期望的，是不经过过滤器链的调用：只有 Dubbo 取提供方元数据时自己建的 MetadataService、MetadataServiceV2 引用是这样，按这次调用
 * 自带的接口名（{@link TripleRequestedServicePatch}）认出它们，用与过滤器相同的规则求期望；其余一律按“没有期望”拒绝（见
 * {@link #DUBBO_METADATA_SERVICES}）。
 * 相符就在核对过的这条连接上建流（与内置 {@code Http2ClientStreamFactory} 相同的一行），不返回 {@code null} 交给内置工厂：
 * 内置工厂会再取一次连接，重连恰好在两次取连接之间完成时会拿到没核对过的新连接。未安装或启动模式是 {@code off} 时返回
 * {@code null}，由内置工厂照常建流。</p>
 *
 * <p>删除条件：Dubbo 提供按接口核对服务端身份的扩展点。</p>
 */
@Activate(order = -200)
public class ServerIdentityClientStreamFactory implements ClientStreamFactory {

    static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(3);

    private static final String UNKNOWN_SERVICE = "unknown";

    /**
     * 不经过滤器链、线程上没有期望时，只认这两个 Dubbo 内部的元数据接口（Dubbo 取提供方元数据时自己建的引用，路径由本端写死）。
     * 其余调用不经过滤器链，只可能是身份过滤器被配置去掉了（{@link IdentityFilterGuard} 在导出与引用时另有拒绝），而调用自带的接口名
     * 取自 URL 路径，应用级服务发现时由对端提供，不能拿来求期望。
     */
    static final Set<String> DUBBO_METADATA_SERVICES = Set.of(MetadataService.class.getName(), MetadataServiceV2.class.getName());

    @Override
    public ClientStream createClientStream(AbstractConnectionClient client, FrameworkModel frameworkModel, Executor executor,
                                           TripleClientCall clientCall, TripleWriteQueue writeQueue) {
        Optional<DubboIdentityBridge.Installed> installed =
                DubboIdentityBridge.forModel(client.getUrl().getOrDefaultApplicationModel())
                        .filter(candidate -> candidate.startupMode() != RpcSecurityMode.OFF);
        Optional<ServerExpectationHolder.Pending> pending = ServerExpectationHolder.current();
        if (installed.isEmpty()) {
            if (DubboIdentityBridge.missingWhileEnabled(client.getUrl().getOrDefaultApplicationModel())) {
                throw reject(pending.map(ServerExpectationHolder.Pending::interfaceName).orElse(UNKNOWN_SERVICE),
                        RpcAccessReason.IDENTITY_NOT_READY, Optional.empty(), pending);
            }
            return null;
        }
        String service;
        ServerExpectation expectation;
        if (pending.isPresent()) {
            service = pending.get().interfaceName();
            expectation = pending.get().expectation();
        } else {
            Optional<String> requested = TripleRequestedServicePatch.of(clientCall).filter(DUBBO_METADATA_SERVICES::contains);
            if (requested.isEmpty()) {
                throw reject(UNKNOWN_SERVICE, RpcAccessReason.NO_EXPECTATION, Optional.empty(), pending);
            }
            service = requested.get();
            expectation = ServerExpectationFilter.expectationFor(installed.get(), service);
        }
        if (!(client.getChannel(true) instanceof Channel channel)) {
            throw notReady(service, pending, "没有连接");
        }
        SslHandler ssl = channel.pipeline().get(SslHandler.class);
        if (ssl == null) {
            // 连接关闭后 Netty 会拆掉整条处理链，看不到 SslHandler 不等于明文
            if (!channel.isActive()) {
                throw notReady(service, pending, "连接已断开");
            }
            throw reject(service, RpcAccessReason.NO_TLS, Optional.empty(), pending);
        }
        Future<Channel> handshake = ssl.handshakeFuture();
        long waitMillis = handshakeWaitMillis(pending);
        if (!handshake.awaitUninterruptibly(waitMillis)) {
            throw notReady(service, pending, "TLS 握手 " + waitMillis + " 毫秒内没完成");
        }
        if (!handshake.isSuccess()) {
            if (transportFailure(handshake.cause())) {
                throw notReady(service, pending, "TLS 握手途中连接断开或读写失败");
            }
            throw reject(service, RpcAccessReason.HANDSHAKE_FAILED, Optional.empty(), pending);
        }
        if (!channel.isActive()) {
            throw notReady(service, pending, "连接已断开");
        }
        Optional<SpiffeId> peer = peerIdentity(ssl);
        RpcAccessReason reason = installed.get().policy().checkServer(expectation, peer);
        if (reason != RpcAccessReason.ALLOWED) {
            throw reject(service, reason, peer, pending);
        }
        RpcIdentityDecisions.record("consumer", service, "allowed", RpcAccessReason.ALLOWED, peer);
        return new Http2TripleClientStream(frameworkModel, executor, channel, clientCall, writeQueue);
    }

    private static Optional<SpiffeId> peerIdentity(SslHandler ssl) {
        try {
            Certificate[] chain = ssl.engine().getSession().getPeerCertificates();
            return chain.length > 0 && chain[0] instanceof X509Certificate leaf ? SpiffeId.fromCertificate(leaf) : Optional.empty();
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }

    /**
     * 握手失败是不是连接层的问题，而不是证书或 TLS 本身：原因链上有非 TLS 的 IO 异常（连接关闭、读写失败；Netty 4.2 把写 TLS 控制帧失败
     * 包成 {@code SSLException("failure when writing TLS control frames")}，原因才是 IO 异常），或是 Netty 自己的握手超时。
     * 证书不受信任、对端报警、对端回的不是 TLS 数据（{@code NotSslRecordException}）等，原因链上没有这样的 IO 异常。对端不回话就关连接
     * （例如提供方还是明文，Dubbo 的端口认不出 TLS 就关掉）原因链上是 {@code ClosedChannelException}，按连接未就绪处理，与 gRPC 把这类
     * 失败归为 {@code UNAVAILABLE} 一致。
     */
    static boolean transportFailure(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof SslHandshakeTimeoutException
                    || (current instanceof IOException && !(current instanceof SSLException))) {
                return true;
            }
        }
        return false;
    }

    /** 握手最多等本次调用的剩余时间，再封顶 3 秒；不经过滤器链的元数据调用没有截止时间，按 3 秒。 */
    private static long handshakeWaitMillis(Optional<ServerExpectationHolder.Pending> pending) {
        long cap = HANDSHAKE_TIMEOUT.toMillis();
        return pending.map(current -> Math.max(0, Math.min(cap,
                TimeUnit.NANOSECONDS.toMillis(current.deadlineNanos() - System.nanoTime())))).orElse(cap);
    }

    /**
     * 连接未就绪：还没建流、没发请求帧，不是身份问题，不记身份判定。经过滤器链的调用在调用对象上标“未发出”，统一重试按 gRFC A6 的
     * 透明重试处理（与 {@link UnprocessedRequestFilter} 相同）。
     */
    private static RpcException notReady(String service, Optional<ServerExpectationHolder.Pending> pending, String detail) {
        pending.ifPresent(current -> UnprocessedRequestFilter.markNotSent(current.invocation()));
        return new RpcException(RpcException.NETWORK_EXCEPTION, "请求未发出：到 " + service + " 的连接未就绪（" + detail + "）");
    }

    /**
     * 身份拒绝：还没建流、没发请求帧，是本进程拒绝的。经过滤器链的调用在调用对象上标 {@link LocalRejection}，熔断不把它算成对方的失败。
     */
    private static RpcException reject(String service, RpcAccessReason reason, Optional<SpiffeId> peer,
                                       Optional<ServerExpectationHolder.Pending> pending) {
        RpcIdentityDecisions.record("consumer", service, "rejected", reason, peer);
        pending.ifPresent(current -> LocalRejection.mark(current.invocation()));
        return new RpcException(RpcException.FORBIDDEN_EXCEPTION, "Server identity rejected: " + service + " " + reason);
    }
}
