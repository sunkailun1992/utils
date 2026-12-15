package com.kellen.security.oauth2;

import com.kellen.security.identity.TestPki;
import com.kellen.test.containers.SharedKeycloak;
import com.kellen.test.containers.SharedKeycloak.KeycloakConnection;
import com.kellen.test.containers.SharedKeycloak.TlsKeycloak;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 同 {@link KeycloakContainerIT} 的三条，但 Keycloak 走 HTTPS：证书由 {@link TestPki#issueTlsServer(List, List)} 现签
 * （SAN 为 {@code localhost} 与 {@code 127.0.0.1}），经 {@code IssuedIdentity.writeTo} 写出的 PEM 文件交给容器，
 * 与正式部署用同一种文件。发现文档、公钥集、登录与令牌交换都走 https，主机名照常校验。
 *
 * <p>资源服务器、OAuth2 客户端与登录工具用的都是 JVM 缺省的 TLS 设置，所以本类在起 Spring 上下文之前把
 * {@link SSLContext#getDefault()} 与 {@link HttpsURLConnection#getDefaultSSLSocketFactory()} 换成“JDK 缺省信任库加测试根证书”，
 * 结束时换回原对象并核对确实换回，不影响同一 JVM 里的其他测试类。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class KeycloakTlsContainerIT extends KeycloakEndToEndTestSupport {

    private static TlsKeycloak keycloak;

    private static SSLContext originalContext;

    private static SSLSocketFactory originalSocketFactory;

    @BeforeAll
    static void startHttpsKeycloak(@TempDir Path directory) throws Exception {
        TestPki pki = TestPki.create("github-dev");
        pki.issueTlsServer(List.of("localhost"), List.of("127.0.0.1")).writeTo(directory);
        keycloak = SharedKeycloak.startTls(Files.readString(directory.resolve("cert.pem")),
                Files.readString(directory.resolve("key.pem")));

        originalContext = SSLContext.getDefault();
        originalSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
        SSLContext trusting = trustingJdkDefaultsAnd(pki.root());
        SSLContext.setDefault(trusting);
        HttpsURLConnection.setDefaultSSLSocketFactory(trusting.getSocketFactory());
    }

    @AfterAll
    static void restoreTlsDefaultsAndStop() throws Exception {
        try {
            if (originalContext != null) {
                SSLContext.setDefault(originalContext);
                HttpsURLConnection.setDefaultSSLSocketFactory(originalSocketFactory);
                assertThat(SSLContext.getDefault()).isSameAs(originalContext);
                assertThat(HttpsURLConnection.getDefaultSSLSocketFactory()).isSameAs(originalSocketFactory);
            }
        } finally {
            if (keycloak != null) {
                keycloak.close();
            }
        }
    }

    @DynamicPropertySource
    static void container(DynamicPropertyRegistry registry) {
        register(registry, () -> keycloak.connection().issuer(), () -> keycloak.connection().aiClientSecret());
    }

    @Override
    protected Account account() {
        KeycloakConnection connection = keycloak.connection();
        assertThat(connection.issuer()).startsWith("https://");
        return new Account(connection.issuer(), connection.testUsername(), connection.testPassword(), connection.testUserId(),
                connection.gatewayClientSecret());
    }

    /** JDK 缺省信任库里的根证书，加上测试根证书。 */
    private static SSLContext trustingJdkDefaultsAnd(X509Certificate testRoot) throws Exception {
        TrustManagerFactory jdkDefaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        jdkDefaults.init((KeyStore) null);
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        int index = 0;
        for (TrustManager manager : jdkDefaults.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                for (X509Certificate issuer : x509.getAcceptedIssuers()) {
                    trusted.setCertificateEntry("jdk-" + index++, issuer);
                }
            }
        }
        trusted.setCertificateEntry("fleet-test-root", testRoot);
        TrustManagerFactory combined = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        combined.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, combined.getTrustManagers(), null);
        return context;
    }
}
