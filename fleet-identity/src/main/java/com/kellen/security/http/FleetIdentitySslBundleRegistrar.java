package com.kellen.security.http;

import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentitySource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.ssl.SslBundleRegistrar;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslStoreBundle;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.security.cert.X509Certificate;

/**
 * 把服务身份登记成 Spring Boot 的证书包 {@value #BUNDLE}（第二期计划取舍 2）：按当前身份在内存建 PKCS12 密钥库（别名带叶子序列号）
 * 与信任库（信任包），口令随机、只在内存；身份来源换证后用 {@link SslBundleRegistry#updateBundle} 成对换掉，Tomcat 与 Netty
 * 的 Web 服务器（主端口与独立管理端口）都登记了更新处理器，新连接用新证书，已建立的连接不动。
 *
 * <p>不用 {@code spring.ssl.bundle.pem.*.reload-on-update} 监视文件：它有 10 秒静默期，身份来源两次改名（先私钥后证书）之间若隔了
 * 超过 10 秒，会先重建出“新私钥配旧证书”。从内存成对更新没有这个问题。</p>
 */
public class FleetIdentitySslBundleRegistrar implements SslBundleRegistrar, DisposableBean {

    /** 证书包名。 */
    public static final String BUNDLE = "fleet-identity";

    private static final Logger log = LoggerFactory.getLogger(FleetIdentitySslBundleRegistrar.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final WorkloadIdentitySource source;

    private volatile AutoCloseable subscription;

    /**
     * @param source 身份来源
     */
    public FleetIdentitySslBundleRegistrar(WorkloadIdentitySource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public void registerBundles(SslBundleRegistry registry) {
        registry.registerBundle(BUNDLE, bundleOf(source.current()));
        subscription = source.subscribe(renewed -> {
            try {
                registry.updateBundle(BUNDLE, bundleOf(renewed));
                log.info("证书包 {} 已换成新证书（序列号 {}），新连接生效", BUNDLE, serial(renewed));
            } catch (RuntimeException e) {
                log.error("证书包 {} 换新证书失败，新连接仍用旧证书：{}", BUNDLE, e.getMessage(), e);
            }
        });
    }

    @Override
    public void destroy() throws Exception {
        AutoCloseable current = subscription;
        if (current != null) {
            current.close();
        }
    }

    /**
     * 按一份身份建证书包。
     *
     * @param identity 身份
     * @return 证书包
     */
    static SslBundle bundleOf(WorkloadIdentity identity) {
        try {
            String password = randomPassword();
            String alias = "fleet-identity-" + serial(identity);
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(null, null);
            keyStore.setKeyEntry(alias, identity.privateKey(), password.toCharArray(),
                    identity.chain().toArray(Certificate[]::new));
            KeyStore trustStore = KeyStore.getInstance("PKCS12");
            trustStore.load(null, null);
            List<X509Certificate> roots = identity.trustBundle();
            for (int i = 0; i < roots.size(); i++) {
                trustStore.setCertificateEntry("root-" + i, roots.get(i));
            }
            return SslBundle.of(SslStoreBundle.of(keyStore, password, trustStore), SslBundleKey.of(password, alias));
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("服务身份无法装成证书包：" + e.getMessage(), e);
        }
    }

    private static String serial(WorkloadIdentity identity) {
        return identity.leaf().getSerialNumber().toString(16);
    }

    private static String randomPassword() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
