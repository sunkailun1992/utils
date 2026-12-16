package com.kellen.security.identity.openbao;

import com.kellen.security.identity.TestPki;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;

/**
 * 模拟 OpenBao 的 HTTPS 服务端用的 TLS 上下文：服务器证书由测试 PKI 签给 {@code openbao}（身份 {@code spiffe://<信任域>/openbao}），
 * 信任测试根证书，要客户端证书时用它核对。
 */
final class FakeOpenBaoTls {

    private FakeOpenBaoTls() {
    }

    /**
     * 建服务端的 TLS 上下文。
     *
     * @param pki 测试 PKI
     * @return 服务端 TLS 上下文
     * @throws GeneralSecurityException 建密钥库或上下文失败
     * @throws IOException              初始化密钥库失败
     */
    static SSLContext serverContext(TestPki pki) throws GeneralSecurityException, IOException {
        TestPki.IssuedIdentity openbao = pki.issue("openbao", Duration.ofHours(24));
        char[] password = "test".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("openbao", openbao.privateKey(), password, openbao.chain().toArray(Certificate[]::new));
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("root", pki.root());
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance("PKIX");
        trustManagers.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        return context;
    }
}
