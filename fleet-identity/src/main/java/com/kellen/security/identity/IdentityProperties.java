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

        /** 连接超时。 */
        private Duration connectTimeout = Duration.ofSeconds(5);

        /** 读超时。 */
        private Duration readTimeout = Duration.ofSeconds(10);
    }
}
