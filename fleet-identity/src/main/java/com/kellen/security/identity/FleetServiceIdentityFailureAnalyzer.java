package com.kellen.security.identity;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/**
 * 服务身份启动检查失败时，把原因翻成“原因与做法”。证书缺失或过期又取不到新证书时，按签发方的失败原因给做法。
 */
class FleetServiceIdentityFailureAnalyzer extends AbstractFailureAnalyzer<InvalidWorkloadIdentityException> {

    FleetServiceIdentityFailureAnalyzer() {
    }

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, InvalidWorkloadIdentityException cause) {
        return new FailureAnalysis("服务身份检查没通过（" + cause.reason() + "）：" + cause.getMessage(), action(cause), cause);
    }

    private static String action(InvalidWorkloadIdentityException cause) {
        CertificateAuthorityException authority = authorityFailure(cause);
        return switch (cause.reason()) {
            case MISSING -> authority != null ? action(authority)
                    : "私有目录里缺少身份文件（路径见上）。按交付文档登记：写入本环境的信任包 bundle.pem，把本服务的 AppRole 凭据写到 "
                            + "服务目录下的 approle.json（目录 0700、文件 0600），服务启动时会用它取证书。Kubernetes 里缺的是信任包："
                            + "核对它的 ConfigMap 挂载与 fleet.security.identity.bundle.file。";
            case EXPIRED -> "证书已过期，又没能取到新证书。" + (authority != null ? action(authority)
                    : "确认私有目录里有本服务的 approle.json，且 OpenBao 可达后再启动。");
            case KEY_MISMATCH -> "私钥与证书不是一对（换证书可能在两次改名之间中断），又没能用 AppRole 重新取证。"
                    + (authority != null ? action(authority) : "确认私有目录里有本服务的 approle.json，且 OpenBao 可达后再启动。");
            case UNTRUSTED_CHAIN -> "证书链不到信任包：核对 bundle.pem 是不是本环境的根证书、证书是不是本环境的 OpenBao 签的。";
            case NOT_YET_VALID -> "证书还没到生效时间：检查本机的时间同步（NTP、chrony）。";
            case URI_SAN_COUNT -> "证书里的 URI 身份不是恰好一个，不是按本平台的签发角色签的：删掉 cert.pem 与 key.pem 后重启，重新取证。";
            case IDENTITY_MISMATCH -> "证书身份与本服务不符：核对 spring.application.name 与 fleet.security.trust-domain，"
                    + "以及私有目录里是不是放了别的服务的证书。";
            case BUNDLE_FINGERPRINT_MISMATCH -> "信任包与配置的指纹不符：核对交付的 bundle.pem（只放一张根证书）与环境变量 "
                    + "FLEET_SECURITY_IDENTITY_BUNDLE_SHA256。";
            case INSECURE_PERMISSIONS -> "把私有目录及其子目录改成 0700，cert.pem、key.pem、approle.json 改成 0600，再启动。";
        };
    }

    private static String action(CertificateAuthorityException authority) {
        return switch (authority.reason()) {
            case NO_BOOTSTRAP_CREDENTIAL -> "按交付文档登记：AppRole 取证把本服务的凭据写到私有目录的 approle.json（0600）；Kubernetes 取证"
                    + "核对 Pod 挂了受众是 OpenBao 的投射令牌、fleet.security.identity.openbao.kubernetes.token-file 指向它。然后再启动。";
            case UNREACHABLE -> "先看上面 OpenBao 返回的原话；再查 OpenBao 是否可达：fleet.security.identity.openbao.uri 是否正确、"
                    + "网络与端口是否通、OpenBao 是否已解封；最后确认取证凭据（AppRole 凭据或 Kubernetes 的投射令牌）仍然有效。";
            case LOGIN_DENIED -> "登录 OpenBao 被拒。AppRole 取证：凭据无效或已吊销，按交付文档重新登记本服务的 secret_id。Kubernetes 取证："
                    + "核对 OpenBao 里本服务的角色绑的是不是这个命名空间的这个服务账号、投射令牌的受众与角色要求的是否一致。";
            case SIGN_DENIED -> "OpenBao 拒绝签发：检查本服务的 PKI 角色与签发策略是否已按交付文档配置。";
            case BAD_RESPONSE -> "OpenBao 返回的结果不符合要求：检查挂载点（pki、cert、approle 或 kubernetes）与本服务 PKI 角色的配置。";
        };
    }

    private static CertificateAuthorityException authorityFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof CertificateAuthorityException authority) {
                return authority;
            }
        }
        return null;
    }
}
