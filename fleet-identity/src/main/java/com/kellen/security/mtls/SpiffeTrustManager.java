package com.kellen.security.mtls;

import com.kellen.security.identity.SpiffeId;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 按 SPIFFE 身份核对对端的信任管理器（设计第二期；计划取舍 5，做法同 java-spiffe 的 {@code SpiffeTrustManager}）。
 *
 * <ul>
 *   <li>每次校验按当前信任包做 PKIX；信任包换了就重建底层的 JDK 信任管理器，本对象不用重建。</li>
 *   <li>对端证书必须恰好一个合法的 SPIFFE URI SAN（X.509-SVID），且被 {@code acceptedPeer} 接受，否则抛 {@link CertificateException}，
 *   握手失败、请求不发出。</li>
 *   <li>不做主机名校验：证书只有 URI SAN 与 {@code <服务>.<信任域>.internal}，调用方按服务发现给的 IP 连接。带 {@link SSLEngine} 或
 *   {@link Socket} 的重载即使引擎要求 HTTPS 主机名校验也不做（JSSE 遇到 {@link X509ExtendedTrustManager} 不另做主机名校验）。</li>
 *   <li>服务端核对客户端证书（{@code checkClientTrusted}）同样核对身份。</li>
 * </ul>
 */
public final class SpiffeTrustManager extends X509ExtendedTrustManager {

    private final Supplier<List<X509Certificate>> trustBundle;

    private final Predicate<SpiffeId> acceptedPeer;

    private final AtomicReference<Pkix> pkix = new AtomicReference<>();

    /**
     * @param trustBundle  当前信任包（每次握手取一次）
     * @param acceptedPeer 接受哪些对端身份
     */
    public SpiffeTrustManager(Supplier<List<X509Certificate>> trustBundle, Predicate<SpiffeId> acceptedPeer) {
        this.trustBundle = Objects.requireNonNull(trustBundle, "trustBundle");
        this.acceptedPeer = Objects.requireNonNull(acceptedPeer, "acceptedPeer");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        verify(chain, authType, true);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        verify(chain, authType, true);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        verify(chain, authType, true);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        verify(chain, authType, false);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        verify(chain, authType, false);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        verify(chain, authType, false);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return trustBundle.get().toArray(X509Certificate[]::new);
    }

    private void verify(X509Certificate[] chain, String authType, boolean server) throws CertificateException {
        if (chain == null || chain.length == 0) {
            throw new CertificateException("对端没有出示证书");
        }
        X509TrustManager current = pkix();
        if (server) {
            current.checkServerTrusted(chain, authType);
        } else {
            current.checkClientTrusted(chain, authType);
        }
        SpiffeId peer = SpiffeId.fromCertificate(chain[0])
                .orElseThrow(() -> new CertificateException("对端证书不是恰好一个合法的 SPIFFE URI SAN"));
        if (!acceptedPeer.test(peer)) {
            throw new CertificateException("对端身份是 " + peer + "，不是期望的身份（" + acceptedPeer + "）");
        }
    }

    private X509TrustManager pkix() throws CertificateException {
        List<X509Certificate> bundle = List.copyOf(trustBundle.get());
        Pkix existing = pkix.get();
        if (existing != null && existing.bundle().equals(bundle)) {
            return existing.trustManager();
        }
        Pkix created = new Pkix(bundle, build(bundle));
        pkix.set(created);
        return created.trustManager();
    }

    private static X509TrustManager build(List<X509Certificate> bundle) throws CertificateException {
        if (bundle.isEmpty()) {
            throw new CertificateException("信任包是空的");
        }
        try {
            KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
            roots.load(null, null);
            for (int i = 0; i < bundle.size(); i++) {
                roots.setCertificateEntry("root-" + i, bundle.get(i));
            }
            TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
            factory.init(roots);
            for (TrustManager trustManager : factory.getTrustManagers()) {
                if (trustManager instanceof X509TrustManager x509) {
                    return x509;
                }
            }
            throw new CertificateException("JDK 没有提供 X509TrustManager");
        } catch (GeneralSecurityException | IOException e) {
            throw new CertificateException("信任包无法装载", e);
        }
    }

    private record Pkix(List<X509Certificate> bundle, X509TrustManager trustManager) {
    }
}
