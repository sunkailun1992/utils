package com.kellen.security.identity.openbao;

import com.kellen.security.identity.AppRoleCredential;
import com.kellen.security.identity.CertificateAuthorityClient;
import com.kellen.security.identity.CertificateAuthorityException;
import com.kellen.security.identity.CertificateSigningRequests;
import com.kellen.security.identity.IdentityFileStore;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentityValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.vault.client.VaultResponses;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestOperations;
import org.springframework.vault.authentication.ClientCertificateAuthentication;
import org.springframework.vault.authentication.ClientCertificateAuthenticationOptions;
import org.springframework.vault.client.VaultClients;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.Certificate;
import org.springframework.vault.support.VaultCertificateRequest;
import org.springframework.vault.support.VaultResponse;
import org.springframework.vault.support.VaultSignCertificateRequestResponse;
import org.springframework.vault.support.VaultToken;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.kellen.security.identity.CertificateAuthorityException.Reason.BAD_RESPONSE;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.LOGIN_DENIED;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.NO_BOOTSTRAP_CREDENTIAL;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.SIGN_DENIED;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.UNREACHABLE;

/**
 * OpenBao 签发方客户端（设计第一期第 2 节），只用 Vault 与 OpenBao 都有的接口：证书认证、AppRole、Kubernetes 认证、PKI 的 {@code sign}。
 *
 * <ul>
 *   <li>{@link #renew}：用当前证书做 mTLS，经证书认证登录（角色名为服务名），提交新密钥的证书请求。</li>
 *   <li>{@link #bootstrap}：用私有目录里的 AppRole 凭据登录；连接参数里配了 Kubernetes 取证时，改用 Pod 的投射令牌经 Kubernetes 认证
 *   登录（私有目录里不放长期凭据）。然后提交新密钥的证书请求。</li>
 *   <li>签发用 {@code pki/sign/<服务名>}，不用 {@code issue}：私钥只在服务本机产生。令牌只用这一次，用完即吊销。</li>
 * </ul>
 */
public class OpenBaoCertificateAuthorityClient implements CertificateAuthorityClient {

    private static final Logger log = LoggerFactory.getLogger(OpenBaoCertificateAuthorityClient.class);

    private static final Duration CERTIFICATE_TTL = Duration.ofHours(24);

    private final OpenBaoSettings settings;

    private final IdentityFileStore store;

    private final SpiffeId self;

    private final String dnsName;

    private final String commonName;

    private final String bundleSha256;

    /**
     * 已就 Apache HttpClient 的 DEBUG 日志警告过（每个客户端一次，免得每次续期都刷屏）。
     */
    private final AtomicBoolean warnedAboutHttpDebugLogging = new AtomicBoolean();

    /**
     * 组装客户端。
     *
     * @param settings   连接参数
     * @param store      身份文件（读 AppRole 凭据与信任包）
     * @param self       本服务的身份
     * @param dnsName    DNS SAN，例如 {@code user.github-dev.internal}
     * @param commonName CN，即服务名
     * @param bundleSha256 信任包根证书的 SHA-256 指纹（{@code fleet.security.identity.bundle.sha256}）：AppRole 取证从磁盘读信任包，
     *                     先核对再连 OpenBao
     */
    public OpenBaoCertificateAuthorityClient(OpenBaoSettings settings, IdentityFileStore store, SpiffeId self,
                                             String dnsName, String commonName, String bundleSha256) {
        this.settings = settings;
        this.store = store;
        this.self = self;
        this.dnsName = dnsName;
        this.commonName = commonName;
        this.bundleSha256 = bundleSha256;
    }

    /**
     * Apache HttpClient 的 DEBUG 日志（{@code org.apache.hc.client5.http.wire}、{@code .headers}）会把 OpenBao 的令牌头与 AppRole 的
     * secret_id 原样写进日志，这两个日志器由各服务的日志配置决定，utils 管不住；发现开着就在通信前记一条 WARN，写明风险与排查该看哪里。
     */
    private void warnIfHttpDebugLoggingExposesSecrets() {
        boolean exposed = LoggerFactory.getLogger("org.apache.hc.client5.http.wire").isDebugEnabled()
                || LoggerFactory.getLogger("org.apache.hc.client5.http.headers").isDebugEnabled();
        if (exposed && warnedAboutHttpDebugLogging.compareAndSet(false, true)) {
            log.warn("org.apache.hc.client5.http 的 DEBUG 日志开着：它会把 OpenBao 的令牌与 AppRole 的 secret_id、Kubernetes 的服务账号令牌原样写进日志，"
                    + "请调回 INFO。排查 OpenBao 连接看本类的日志、fleet.identity.renewals 指标与 OpenBao 的审计日志");
        }
    }

    @Override
    public WorkloadIdentity renew(WorkloadIdentity current, KeyPair next) {
        warnIfHttpDebugLoggingExposesSecrets();
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.forCertificateLogin(settings, current);
        try {
            VaultToken token = login(() -> new ClientCertificateAuthentication(ClientCertificateAuthenticationOptions.builder()
                    .path(settings.certAuthMount()).role(self.serviceName()).build(),
                    VaultClients.createRestTemplate(endpoint(), factory)).login());
            return sign(factory, token, next, current.trustBundle());
        } finally {
            close(factory);
        }
    }

    @Override
    public WorkloadIdentity bootstrap(KeyPair next) {
        warnIfHttpDebugLoggingExposesSecrets();
        OpenBaoSettings.KubernetesLogin kubernetes = settings.kubernetes();
        String mount = kubernetes == null ? settings.appRoleMount() : kubernetes.mount();
        MaskedLoginBody credential = kubernetes == null ? appRoleCredential() : serviceAccountToken(kubernetes);
        List<X509Certificate> bundle = store.loadBundle();
        // 信任包是这条连接唯一的信任锚，每次从磁盘重读：先按配置的指纹核对，不符就不连，免得把 AppRole 凭据或服务账号令牌
        // 交给换过根证书的一端。
        new WorkloadIdentityValidator().validateBundle(bundle, bundleSha256);
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.anonymous(settings, bundle);
        try {
            VaultToken token = login(() -> credentialLogin(VaultClients.createRestTemplate(endpoint(), factory), mount, credential));
            return sign(factory, token, next, bundle);
        } finally {
            close(factory);
        }
    }

    @Override
    public String bootstrapMethod() {
        return settings.kubernetes() == null ? "approle" : "kubernetes";
    }

    private MaskedLoginBody appRoleCredential() {
        AppRoleCredential credential = store.loadAppRole().orElseThrow(() -> new CertificateAuthorityException(
                NO_BOOTSTRAP_CREDENTIAL, "私有目录里没有 AppRole 凭据：" + store.appRoleFile()));
        MaskedLoginBody body = new MaskedLoginBody();
        body.put("role_id", credential.roleId());
        body.put("secret_id", credential.secretId());
        return body;
    }

    /** Kubernetes 认证的登录体：角色名不填为服务名；投射令牌由 kubelet 轮换，每次取证都从文件重读，不留在内存里。 */
    private MaskedLoginBody serviceAccountToken(OpenBaoSettings.KubernetesLogin kubernetes) {
        String jwt;
        try {
            jwt = Files.readString(kubernetes.tokenFile(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new CertificateAuthorityException(NO_BOOTSTRAP_CREDENTIAL,
                    "读不到 Kubernetes 服务账号令牌（" + e.getClass().getSimpleName() + "）：" + kubernetes.tokenFile(), e);
        }
        if (jwt.isEmpty()) {
            throw new CertificateAuthorityException(NO_BOOTSTRAP_CREDENTIAL,
                    "Kubernetes 服务账号令牌文件是空的：" + kubernetes.tokenFile());
        }
        MaskedLoginBody body = new MaskedLoginBody();
        body.put("role", kubernetes.role() == null ? self.serviceName() : kubernetes.role());
        body.put("jwt", jwt);
        return body;
    }

    private WorkloadIdentity sign(HttpComponentsClientHttpRequestFactory factory, VaultToken token, KeyPair next,
                                  List<X509Certificate> bundle) {
        VaultTemplate template = new VaultTemplate(endpoint(), factory, () -> token);
        try {
            String csr = new String(CertificateSigningRequests.pem(next, self, dnsName, commonName), StandardCharsets.US_ASCII);
            VaultSignCertificateRequestResponse response;
            try {
                response = template.opsForPki(settings.pkiMount()).signCertificateRequest(self.serviceName(), csr,
                        VaultCertificateRequest.builder()
                                .commonName(commonName)
                                .withAltName(dnsName)
                                .withUriSubjectAltName(self.toString())
                                .ttl(CERTIFICATE_TTL)
                                .format("pem")
                                .excludeCommonNameFromSubjectAltNames()
                                .build());
            } catch (RuntimeException e) {
                throw mapped(e, SIGN_DENIED, "OpenBao 拒绝签发");
            }
            return identity(response, next, bundle);
        } finally {
            revoke(template);
        }
    }

    private WorkloadIdentity identity(VaultSignCertificateRequestResponse response, KeyPair next, List<X509Certificate> bundle) {
        try {
            Certificate certificate = response.getRequiredData();
            List<X509Certificate> chain = new ArrayList<>();
            chain.add(certificate.getX509Certificate());
            List<X509Certificate> issuers = certificate.getCaChain() == null || certificate.getCaChain().isEmpty()
                    ? List.of(certificate.getX509IssuerCertificate())
                    : certificate.getX509IssuerCertificates();
            issuers.stream().filter(issuer -> !isSelfSigned(issuer)).forEach(chain::add);
            return new WorkloadIdentity(self, chain, next.getPrivate(), bundle);
        } catch (RuntimeException e) {
            throw new CertificateAuthorityException(BAD_RESPONSE, "OpenBao 返回的证书无法解析", e);
        }
    }

    /**
     * 凭据登录（POST auth/&lt;挂载点&gt;/login），AppRole 与 Kubernetes 认证共用。不用 Spring Vault 的 AppRoleAuthentication、
     * KubernetesAuthentication：Spring 的 HTTP 客户端在 DEBUG 下会把请求体写进日志，登录体里有 secret_id 或服务账号令牌。
     * 这里的请求体打印出来只有打码后的内容，序列化成 JSON 时仍是原值。
     */
    private VaultToken credentialLogin(RestOperations rest, String mount, MaskedLoginBody credential) {
        VaultResponse response = rest.postForObject("auth/{mount}/login", credential, VaultResponse.class, mount);
        Object token = response == null || response.getAuth() == null ? null : response.getAuth().get("client_token");
        if (!(token instanceof String value) || value.isBlank()) {
            throw new CertificateAuthorityException(BAD_RESPONSE, "登录 OpenBao（" + mount + "）没有返回令牌");
        }
        return VaultToken.of(value);
    }

    private VaultToken login(Supplier<VaultToken> login) {
        try {
            return login.get();
        } catch (CertificateAuthorityException e) {
            throw e;
        } catch (RuntimeException e) {
            throw mapped(e, LOGIN_DENIED, "OpenBao 拒绝登录");
        }
    }

    /** 本次令牌用完即吊销；失败不影响已签出的证书，令牌也会在几分钟后过期。 */
    private void revoke(VaultTemplate template) {
        try {
            template.doWithSession(rest -> rest.postForEntity("auth/token/revoke-self", null, Void.class));
        } catch (RuntimeException e) {
            log.debug("吊销 OpenBao 令牌失败，令牌将自行过期：{}", e.getMessage());
        }
    }

    private VaultEndpoint endpoint() {
        return VaultEndpoint.from(settings.uri());
    }

    private static boolean isSelfSigned(X509Certificate certificate) {
        if (!certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
            return false;
        }
        try {
            certificate.verify(certificate.getPublicKey());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static CertificateAuthorityException mapped(RuntimeException e, CertificateAuthorityException.Reason denied,
                                                        String what) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpStatusCodeException http && http.getStatusCode().is5xxServerError()) {
                // 503 多是未解封或备用节点；证书认证遇到过期等无效证书时 OpenBao 也回 500，所以把它的原话带上
                return new CertificateAuthorityException(UNREACHABLE, "OpenBao 返回 " + http.getStatusCode().value() + "："
                        + VaultResponses.getError(http.getResponseBodyAsString()), e);
            }
            if (cause instanceof ConnectException || cause instanceof SocketTimeoutException
                    || cause instanceof UnknownHostException || cause instanceof SSLException
                    || cause instanceof org.apache.hc.client5.http.ConnectTimeoutException
                    || cause instanceof org.springframework.web.client.ResourceAccessException) {
                return new CertificateAuthorityException(UNREACHABLE, "连不上 OpenBao 或 TLS 握手失败：" + cause.getMessage(), e);
            }
        }
        return new CertificateAuthorityException(denied, what + "：" + e.getMessage(), e);
    }

    /** 登录体（AppRole 的 role_id、secret_id，或 Kubernetes 的 role、jwt）：打印出来各项都是打码的，Jackson 序列化时用的是原值。 */
    private static final class MaskedLoginBody extends LinkedHashMap<String, String> {

        @Override
        public String toString() {
            return keySet().stream().map(key -> key + "=<redacted>").collect(Collectors.joining(", ", "{", "}"));
        }
    }

    private static void close(HttpComponentsClientHttpRequestFactory factory) {
        try {
            factory.destroy();
        } catch (Exception e) {
            log.debug("关闭连 OpenBao 的 HTTP 客户端失败：{}", e.getMessage());
        }
    }
}
