package com.kellen.security.identity;

import java.security.KeyPair;

/**
 * 签发方客户端：用服务在本机生成的新密钥换一张新证书。目前的实现是 OpenBao，以后接 SPIRE 时另加实现。
 */
public interface CertificateAuthorityClient {

    /**
     * 凭当前证书登录，提交新密钥的证书请求。
     *
     * @param current 当前身份（未过期）
     * @param next    新密钥对
     * @return 新身份，私钥是 {@code next} 的
     * @throws CertificateAuthorityException 取证失败
     */
    WorkloadIdentity renew(WorkloadIdentity current, KeyPair next);

    /**
     * 不凭证书登录（私有目录里的 AppRole 凭据，或 Kubernetes 里 Pod 的投射令牌），提交新密钥的证书请求；用于首次登记与证书过期后。
     *
     * @param next 新密钥对
     * @return 新身份，私钥是 {@code next} 的
     * @throws CertificateAuthorityException 取证失败；没有凭据时原因为 {@code NO_BOOTSTRAP_CREDENTIAL}
     */
    WorkloadIdentity bootstrap(KeyPair next);

    /**
     * {@link #bootstrap} 用的登录方式，记进 {@code fleet.identity.renewals} 的 {@code method} 标签与日志。
     *
     * @return {@code approle} 或 {@code kubernetes}
     */
    default String bootstrapMethod() {
        return "approle";
    }
}
