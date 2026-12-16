package com.kellen.security.identity.openbao;

import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.SpiffeId;

import java.net.URI;
import java.time.Duration;

/**
 * 连 OpenBao 的参数。地址每台机器不同，经服务环境变量给出；挂载路径各环境相同。
 *
 * @param uri            OpenBao 地址，{@code https}
 * @param pkiMount       PKI 挂载路径，缺省 {@code pki}
 * @param certAuthMount  证书认证挂载路径，缺省 {@code cert}
 * @param appRoleMount   AppRole 挂载路径，缺省 {@code approle}
 * @param serverIdentity OpenBao 服务器证书里的身份，缺省 {@code spiffe://<信任域>/openbao}
 * @param connectTimeout 连接超时
 * @param readTimeout    读超时
 */
public record OpenBaoSettings(URI uri, String pkiMount, String certAuthMount, String appRoleMount, SpiffeId serverIdentity,
                              Duration connectTimeout, Duration readTimeout) {

    /**
     * 由服务身份配置组装连接参数：服务器身份不填时取 {@code spiffe://<信任域>/openbao}。地址是否已配、是否 https 由调用方先核对。
     *
     * @param openBao     {@code fleet.security.identity.openbao}
     * @param trustDomain 信任域
     * @return 连接参数
     */
    public static OpenBaoSettings from(IdentityProperties.OpenBao openBao, String trustDomain) {
        return of(openBao, trustDomain, openBao.getConnectTimeout(), openBao.getReadTimeout());
    }

    /**
     * 同 {@link #from}，超时换成 Transit 签名会话自己的（{@code fleet.security.identity.openbao.transit.*}）。
     *
     * @param openBao     {@code fleet.security.identity.openbao}
     * @param trustDomain 信任域
     * @return 签名会话用的连接参数
     */
    public static OpenBaoSettings forTransit(IdentityProperties.OpenBao openBao, String trustDomain) {
        return of(openBao, trustDomain, openBao.getTransit().getConnectTimeout(), openBao.getTransit().getReadTimeout());
    }

    private static OpenBaoSettings of(IdentityProperties.OpenBao openBao, String trustDomain, Duration connectTimeout,
                                      Duration readTimeout) {
        SpiffeId serverIdentity = openBao.getServerIdentity() == null || openBao.getServerIdentity().isBlank()
                ? SpiffeId.forService(trustDomain, "openbao") : SpiffeId.parse(openBao.getServerIdentity());
        return new OpenBaoSettings(openBao.getUri(), openBao.getPkiMount(), openBao.getCertAuthMount(), openBao.getAppRoleMount(),
                serverIdentity, connectTimeout, readTimeout);
    }
}
