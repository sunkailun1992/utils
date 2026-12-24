package com.kellen.security.identity.openbao;

import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.SpiffeId;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * 连 OpenBao 的参数。地址取自该环境的 Nacos 共享地址表（策略文件引用），进程环境变量有值时以它为准；挂载路径各环境相同。
 *
 * @param uri            OpenBao 地址，{@code https}
 * @param namespace      命名空间（请求头 {@code X-Vault-Namespace}）；{@code null} 为不带
 * @param pkiMount       PKI 挂载路径，缺省 {@code pki}
 * @param certAuthMount  证书认证挂载路径，缺省 {@code cert}
 * @param appRoleMount   AppRole 挂载路径，缺省 {@code approle}
 * @param kubernetes     Kubernetes 取证的参数；{@code null} 为用 AppRole 取证
 * @param serverIdentity OpenBao 服务器证书里的身份，缺省 {@code spiffe://<信任域>/openbao}
 * @param connectTimeout 连接超时
 * @param readTimeout    读超时
 */
public record OpenBaoSettings(URI uri, String namespace, String pkiMount, String certAuthMount, String appRoleMount,
                              KubernetesLogin kubernetes, SpiffeId serverIdentity, Duration connectTimeout,
                              Duration readTimeout) {

    /**
     * 空白的命名空间按没有处理。
     */
    public OpenBaoSettings {
        namespace = namespace == null || namespace.isBlank() ? null : namespace.strip();
    }

    /**
     * 不带命名空间、用 AppRole 取证的连接参数。
     *
     * @param uri            OpenBao 地址，{@code https}
     * @param pkiMount       PKI 挂载路径
     * @param certAuthMount  证书认证挂载路径
     * @param appRoleMount   AppRole 挂载路径
     * @param serverIdentity OpenBao 服务器证书里的身份
     * @param connectTimeout 连接超时
     * @param readTimeout    读超时
     */
    public OpenBaoSettings(URI uri, String pkiMount, String certAuthMount, String appRoleMount, SpiffeId serverIdentity,
                           Duration connectTimeout, Duration readTimeout) {
        this(uri, null, pkiMount, certAuthMount, appRoleMount, null, serverIdentity, connectTimeout, readTimeout);
    }

    /**
     * Kubernetes 取证的参数：Pod 的投射令牌经 {@code auth/<挂载路径>/login} 换 OpenBao 令牌。
     *
     * @param mount     Kubernetes 认证的挂载路径，缺省 {@code kubernetes}
     * @param role      OpenBao 里的角色名；{@code null} 为服务名
     * @param tokenFile 投射令牌文件
     */
    public record KubernetesLogin(String mount, String role, Path tokenFile) {

        /**
         * 挂载路径与令牌文件必填；空白的角色名按没有处理。
         */
        public KubernetesLogin {
            Objects.requireNonNull(mount, "mount");
            Objects.requireNonNull(tokenFile, "tokenFile");
            role = role == null || role.isBlank() ? null : role.strip();
        }
    }

    /**
     * 由服务身份配置组装连接参数：服务器身份不填时取 {@code spiffe://<信任域>/openbao}。地址是否已配、是否 https 由调用方先核对。
     *
     * @param openBao     {@code fleet.security.identity.openbao}
     * @param trustDomain 信任域
     * @return 连接参数
     */
    public static OpenBaoSettings from(IdentityProperties.OpenBao openBao, String trustDomain) {
        IdentityProperties.Kubernetes kubernetes = openBao.getKubernetes();
        // 只有取证方式明确写了 kubernetes 才用它：一份留着 kubernetes.* 的配置拿到本机，不会悄悄换掉取证方式。令牌文件由调用方先核对已配。
        return of(openBao, trustDomain, openBao.getConnectTimeout(), openBao.getReadTimeout(),
                openBao.getBootstrap() == IdentityProperties.Bootstrap.KUBERNETES
                        ? new KubernetesLogin(kubernetes.getMount(), kubernetes.getRole(), kubernetes.getTokenFile()) : null);
    }

    /**
     * 同 {@link #from}，超时换成 Transit 签名会话自己的（{@code fleet.security.identity.openbao.transit.*}）。
     *
     * @param openBao     {@code fleet.security.identity.openbao}
     * @param trustDomain 信任域
     * @return 签名会话用的连接参数
     */
    public static OpenBaoSettings forTransit(IdentityProperties.OpenBao openBao, String trustDomain) {
        // 签名会话只凭当前证书登录，用不到取证方式
        return of(openBao, trustDomain, openBao.getTransit().getConnectTimeout(), openBao.getTransit().getReadTimeout(), null);
    }

    private static OpenBaoSettings of(IdentityProperties.OpenBao openBao, String trustDomain, Duration connectTimeout,
                                      Duration readTimeout, KubernetesLogin kubernetes) {
        SpiffeId serverIdentity = openBao.getServerIdentity() == null || openBao.getServerIdentity().isBlank()
                ? SpiffeId.forService(trustDomain, "openbao") : SpiffeId.parse(openBao.getServerIdentity());
        return new OpenBaoSettings(openBao.getUri(), openBao.getNamespace(), openBao.getPkiMount(), openBao.getCertAuthMount(),
                openBao.getAppRoleMount(), kubernetes, serverIdentity, connectTimeout, readTimeout);
    }
}
