package com.kellen.security.identity.openbao;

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

/**
 * 只作客户端用的信任管理器：按信任包做 PKIX 校验，再要求服务器证书恰好一个 URI SAN 且等于期望的身份，
 * 不做主机名校验（设计第一期第 2 节：各服务按信任包和身份核对 OpenBao）。
 */
public final class SpiffeServerTrustManager extends X509ExtendedTrustManager {

    private final List<X509Certificate> trustBundle;

    private final SpiffeId expected;

    private final X509TrustManager pkix;

    /**
     * 按信任包建 PKIX 校验器。
     *
     * @param trustBundle 信任包
     * @param expected    期望的服务器身份
     */
    public SpiffeServerTrustManager(List<X509Certificate> trustBundle, SpiffeId expected) {
        this.trustBundle = List.copyOf(trustBundle);
        this.expected = expected;
        this.pkix = pkix(this.trustBundle);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        pkix.checkServerTrusted(chain, authType);
        SpiffeId actual = SpiffeId.fromCertificate(chain[0]).orElseThrow(
                () -> new CertificateException("服务器证书不是恰好一个合法的 SPIFFE URI SAN"));
        if (!actual.equals(expected)) {
            throw new CertificateException("服务器身份是 " + actual + "，期望 " + expected);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("只用于核对服务器");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return trustBundle.toArray(X509Certificate[]::new);
    }

    private static X509TrustManager pkix(List<X509Certificate> bundle) {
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
            throw new IllegalStateException("JDK 没有提供 X509TrustManager");
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("信任包无法装载", e);
        }
    }
}
