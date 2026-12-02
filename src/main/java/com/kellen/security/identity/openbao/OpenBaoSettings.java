package com.kellen.security.identity.openbao;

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
}
