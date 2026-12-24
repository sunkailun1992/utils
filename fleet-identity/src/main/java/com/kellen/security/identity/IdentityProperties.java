package com.kellen.security.identity;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 服务身份的配置（{@code fleet.security.identity}）。私有目录与信任包指纹是信任根，只走 OS 环境变量（Spring 宽松绑定，下划线当层级）：
 * {@code FLEET_SECURITY_IDENTITY_DIRECTORY}、{@code FLEET_SECURITY_IDENTITY_BUNDLE_SHA256}。OpenBao 地址取自该环境的 Nacos
 * 共享地址表，{@code FLEET_SECURITY_IDENTITY_OPENBAO_URI} 有值时以它为准。安全模式不是 off 时三者都必填。
 *
 * <p>Kubernetes 里另给三项：{@code FLEET_SECURITY_IDENTITY_BUNDLE_FILE}（信任包挂在私有目录之外）、
 * {@code FLEET_SECURITY_IDENTITY_OPENBAO_BOOTSTRAP=kubernetes} 与
 * {@code FLEET_SECURITY_IDENTITY_OPENBAO_KUBERNETES_TOKENFILE}（投射令牌；环境变量名要去掉属性名里的连字符）。</p>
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

        /**
         * 根证书 DER 的 SHA-256（64 位十六进制）。本制品每次从磁盘读出信任包都先按它核对：启动时自动配置核对一次，身份来源对
         * 装进内存的那一份再核对一次；手里没有可用证书、改凭 AppRole 或 Kubernetes 令牌取证前重读时也核对。凭证书续期沿用
         * 内存里核对过的那一份，不重读。
         */
        private String sha256;

        /**
         * 信任包文件；不填为私有目录里的 {@code <信任域>/bundle.pem}。Kubernetes 里私有目录是每个 Pod 新建的内存盘，信任包由
         * ConfigMap 挂在别处，用这一项指过去。它不是秘密，可以只读、别人可读；本制品每次从磁盘读出来都先按 {@link #sha256} 核对再用。
         */
        private Path file;
    }

    /**
     * OpenBao 的地址与挂载点。
     */
    @Getter
    @Setter
    public static class OpenBao {

        /** 地址，必须是 https。 */
        private URI uri;

        /**
         * OpenBao 命名空间（请求头 {@code X-Vault-Namespace}）；不填不带。几个环境共用一台 OpenBao 时，开发环境之外的各放在自己的
         * 命名空间里，下面几个挂载点在各命名空间内同名。
         */
        private String namespace;

        /** 手里没有可用证书时（首次启动、证书过期、私钥与证书不成对）凭什么登录取证，缺省 AppRole。 */
        private Bootstrap bootstrap = Bootstrap.APPROLE;

        /** {@link Bootstrap#KUBERNETES} 取证的参数。 */
        private final Kubernetes kubernetes = new Kubernetes();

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
     * 手里没有可用证书时的登录方式。
     */
    public enum Bootstrap {

        /** 私有目录里的 {@code approle.json}，由登记步骤放进去。 */
        APPROLE,

        /** Pod 的投射服务账号令牌，经 OpenBao 的 Kubernetes 认证换令牌；私有目录里不放任何长期凭据。 */
        KUBERNETES
    }

    /**
     * Kubernetes 取证的参数（{@code fleet.security.identity.openbao.kubernetes}）。
     */
    @Getter
    @Setter
    public static class Kubernetes {

        /** Kubernetes 认证的挂载点。 */
        private String mount = "kubernetes";

        /** OpenBao 里的角色名；不填为服务名。 */
        private String role;

        /**
         * 投射令牌文件：受众是 OpenBao 的那一个，不是 Pod 缺省的服务账号令牌。Kubernetes 取证时必填；kubelet 会轮换它，
         * 所以每次取证都重读。
         */
        private Path tokenFile;

        /**
         * 创建带缺省值的参数，由 Spring Boot 按前缀绑定。
         */
        public Kubernetes() {
        }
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
