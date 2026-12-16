package com.kellen.security.identity;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 服务身份的配置（{@code fleet.security.identity}）。三个每台机器不同的值走 OS 环境变量（Spring 宽松绑定，下划线当层级）：
 * {@code FLEET_SECURITY_IDENTITY_DIRECTORY}、{@code FLEET_SECURITY_IDENTITY_BUNDLE_SHA256}、
 * {@code FLEET_SECURITY_IDENTITY_OPENBAO_URI}。安全模式不是 off 时三者都必填。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "fleet.security.identity")
public class IdentityProperties {

    /** 私有目录（0700），下有 {@code <信任域>/bundle.pem} 与 {@code <信任域>/<服务名>/} 的证书、私钥、AppRole 凭据。 */
    private Path directory;

    /** 信任包。 */
    private final Bundle bundle = new Bundle();

    /** OpenBao。 */
    private final OpenBao openbao = new OpenBao();

    /**
     * 信任包。
     */
    @Getter
    @Setter
    public static class Bundle {

        /** 根证书 DER 的 SHA-256（64 位十六进制），启动时核对。 */
        private String sha256;
    }

    /**
     * OpenBao 的地址与挂载点。
     */
    @Getter
    @Setter
    public static class OpenBao {

        /** 地址，必须是 https。 */
        private URI uri;

        /** PKI 挂载点。 */
        private String pkiMount = "pki";

        /** 证书认证挂载点。 */
        private String certAuthMount = "cert";

        /** AppRole 挂载点。 */
        private String appRoleMount = "approle";

        /** Transit 挂载点（第三期：user 用其中的 {@code fleet-txn-token} 签事务令牌）。 */
        private String transitMount = "transit";

        /** OpenBao 服务器证书里的身份；不填为 {@code spiffe://<信任域>/openbao}。 */
        private String serverIdentity;

        /** 连接超时；连接池占满时等空闲连接也按它。 */
        private Duration connectTimeout = Duration.ofSeconds(5);

        /** 读超时。 */
        private Duration readTimeout = Duration.ofSeconds(10);

        /** Transit 签名会话的超时；领证书和续期用上面两个。 */
        private final Transit transit = new Transit();
    }

    /**
     * Transit 签名会话（user 签事务令牌）的超时，登录和签名都按它。签名在请求链路上：调用方等登录上下文一共 3 秒，
     * 所以比领证书、续期用的短（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）。
     */
    @Getter
    @Setter
    public static class Transit {

        /** 连接超时；连接池占满时等空闲连接也按它。 */
        private Duration connectTimeout = Duration.ofSeconds(1);

        /** 读超时：两次读之间最多等多久。 */
        private Duration readTimeout = Duration.ofSeconds(2);

        /**
         * 创建带缺省值的超时设置，由 Spring Boot 按前缀绑定。
         */
        public Transit() {
        }
    }
}
