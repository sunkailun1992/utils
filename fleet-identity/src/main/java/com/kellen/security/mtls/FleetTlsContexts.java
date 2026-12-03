package com.kellen.security.mtls;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.WorkloadIdentitySource;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.TrustManager;
import java.lang.ref.WeakReference;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 出站 HTTP 客户端的 TLS 上下文（设计第二期“调用方带客户端证书”）：密钥管理器每次握手取身份来源的当前证书，信任管理器按当前信任包与
 * 期望的服务端身份核对（{@link SpiffeTrustManager}），不做主机名校验。上下文建一次长期用，换证书不用重建。
 *
 * <p>换证书时作废上下文里缓存的客户端会话：TLS 1.3 的会话恢复不重新出示证书，服务端看到的仍是原会话里的旧证书（旧证书过期后
 * 也一样），不作废的话换证后新建的连接沿用旧证书。已建立的连接不受影响（设计已知边界：不设连接最长寿命）。订阅只弱引用上下文，
 * 上下文不再使用时可被回收。</p>
 */
public final class FleetTlsContexts {

    private FleetTlsContexts() {
    }

    /**
     * JDK 的客户端上下文（{@code java.net.http.HttpClient}、{@code RestClient} 的 JDK 请求工厂）。
     *
     * @param source         身份来源
     * @param acceptedServer 接受哪些服务端身份
     * @return TLS 上下文
     */
    public static SSLContext jdkClient(WorkloadIdentitySource source, Predicate<SpiffeId> acceptedServer) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(new KeyManager[]{source.keyManager()}, new TrustManager[]{trustManager(source, acceptedServer)}, null);
            invalidateSessionsOnRotation(source, context.getClientSessionContext());
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法建立客户端 TLS 上下文", e);
        }
    }

    /**
     * Netty 的客户端上下文（reactor-netty：网关的转发、{@code WebClient}）。主机名校验显式关掉，身份由信任管理器核对。
     *
     * @param source         身份来源
     * @param acceptedServer 接受哪些服务端身份
     * @return TLS 上下文
     */
    public static SslContext nettyClient(WorkloadIdentitySource source, Predicate<SpiffeId> acceptedServer) {
        try {
            SslContext context = SslContextBuilder.forClient()
                    .keyManager(source.keyManager())
                    .trustManager(trustManager(source, acceptedServer))
                    .endpointIdentificationAlgorithm(null)
                    .build();
            invalidateSessionsOnRotation(source, context.sessionContext());
            return context;
        } catch (SSLException e) {
            throw new IllegalStateException("无法建立客户端 TLS 上下文", e);
        }
    }

    /**
     * @param expected 期望的身份
     * @return 只接受这一个身份
     */
    public static Predicate<SpiffeId> exactly(SpiffeId expected) {
        Objects.requireNonNull(expected, "expected");
        return new Predicate<>() {
            @Override
            public boolean test(SpiffeId actual) {
                return expected.equals(actual);
            }

            @Override
            public String toString() {
                return expected.toString();
            }
        };
    }

    /**
     * @param trustDomain 信任域
     * @return 接受这个信任域里的任何身份（网关按路由另行核对具体服务）
     */
    public static Predicate<SpiffeId> inTrustDomain(String trustDomain) {
        Objects.requireNonNull(trustDomain, "trustDomain");
        return new Predicate<>() {
            @Override
            public boolean test(SpiffeId actual) {
                return trustDomain.equals(actual.trustDomain());
            }

            @Override
            public String toString() {
                return "spiffe://" + trustDomain + "/*";
            }
        };
    }

    private static void invalidateSessionsOnRotation(WorkloadIdentitySource source, SSLSessionContext sessions) {
        WeakReference<SSLSessionContext> reference = new WeakReference<>(sessions);
        source.subscribe(renewed -> {
            SSLSessionContext current = reference.get();
            if (current != null) {
                invalidateAll(current);
            }
        });
    }

    private static void invalidateAll(SSLSessionContext sessions) {
        for (byte[] id : Collections.list(sessions.getIds())) {
            SSLSession session = sessions.getSession(id);
            if (session != null) {
                session.invalidate();
            }
        }
    }

    private static SpiffeTrustManager trustManager(WorkloadIdentitySource source, Predicate<SpiffeId> acceptedServer) {
        return new SpiffeTrustManager(() -> source.current().trustBundle(), acceptedServer);
    }
}
