package com.kellen.security.identity;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 每次握手按当前信任包做 PKIX 校验的信任管理器；信任包变了就重建底层的 JDK 信任管理器。
 */
public class DynamicX509TrustManager extends X509ExtendedTrustManager {

    private final Supplier<WorkloadIdentity> current;

    private final AtomicReference<Delegate> delegate = new AtomicReference<>();

    /**
     * 指定当前身份的来源。
     *
     * @param current 当前身份
     */
    public DynamicX509TrustManager(Supplier<WorkloadIdentity> current) {
        this.current = current;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        delegate().checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        delegate().checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        delegate().checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        delegate().checkServerTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate().checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate().checkServerTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return current.get().trustBundle().toArray(X509Certificate[]::new);
    }

    private X509ExtendedTrustManager delegate() throws CertificateException {
        List<X509Certificate> bundle = current.get().trustBundle();
        Delegate existing = delegate.get();
        if (existing != null && existing.bundle.equals(bundle)) {
            return existing.trustManager;
        }
        Delegate created = new Delegate(bundle, build(bundle));
        delegate.set(created);
        return created.trustManager;
    }

    private static X509ExtendedTrustManager build(List<X509Certificate> bundle) throws CertificateException {
        try {
            KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
            roots.load(null, null);
            for (int i = 0; i < bundle.size(); i++) {
                roots.setCertificateEntry("root-" + i, bundle.get(i));
            }
            TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
            factory.init(roots);
            for (TrustManager trustManager : factory.getTrustManagers()) {
                if (trustManager instanceof X509ExtendedTrustManager extended) {
                    return extended;
                }
            }
            throw new CertificateException("JDK 没有提供 X509ExtendedTrustManager");
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new CertificateException("信任包无法装载", e);
        }
    }

    private record Delegate(List<X509Certificate> bundle, X509ExtendedTrustManager trustManager) {
    }
}
