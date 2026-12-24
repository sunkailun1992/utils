package com.kellen.security.identity.openbao;

import com.kellen.security.identity.DynamicX509KeyManager;
import com.kellen.security.identity.WorkloadIdentity;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * 连 OpenBao 的 HTTP 客户端（Apache HttpClient 5）：关掉主机名校验，改由 {@link SpiffeServerTrustManager} 核对服务器身份。
 * 每次续期按当时的证书新建，用完由调用方关闭。连接池占满时等空闲连接也按连接超时放弃（库缺省等 3 分钟）。
 */
public final class OpenBaoTlsClients {

    /** OpenBao（与 Vault）的命名空间请求头；配了 {@link OpenBaoSettings#namespace()} 时每个请求都带。 */
    static final String NAMESPACE_HEADER = "X-Vault-Namespace";

    private OpenBaoTlsClients() {
    }

    /**
     * 证书认证登录用：TLS 握手时出示当前证书。
     *
     * @param settings 连接参数
     * @param current  当前身份
     * @return 请求工厂，用完调 {@code destroy()}
     */
    public static HttpComponentsClientHttpRequestFactory forCertificateLogin(OpenBaoSettings settings, WorkloadIdentity current) {
        return create(settings, current.trustBundle(), new KeyManager[]{new DynamicX509KeyManager(() -> current)});
    }

    /**
     * AppRole 与 Kubernetes 登录用：不出示客户端证书。
     *
     * @param settings    连接参数
     * @param trustBundle 信任包
     * @return 请求工厂，用完调 {@code destroy()}
     */
    public static HttpComponentsClientHttpRequestFactory anonymous(OpenBaoSettings settings, List<X509Certificate> trustBundle) {
        return create(settings, trustBundle, null);
    }

    private static HttpComponentsClientHttpRequestFactory create(OpenBaoSettings settings, List<X509Certificate> trustBundle,
                                                                 KeyManager[] keyManagers) {
        try {
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(keyManagers, new TrustManager[]{new SpiffeServerTrustManager(trustBundle, settings.serverIdentity())}, null);
            PoolingHttpClientConnectionManager connections = PoolingHttpClientConnectionManagerBuilder.create()
                    .setTlsSocketStrategy(ClientTlsStrategyBuilder.create()
                            .setSslContext(ssl)
                            .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
                            .setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                            .buildClassic())
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(Timeout.of(settings.connectTimeout()))
                            .setSocketTimeout(Timeout.of(settings.readTimeout()))
                            .build())
                    .build();
            HttpClientBuilder builder = HttpClients.custom()
                    .setConnectionManager(connections)
                    .setDefaultRequestConfig(RequestConfig.custom()
                            .setConnectionRequestTimeout(Timeout.of(settings.connectTimeout()))
                            .build())
                    .disableAutomaticRetries();
            if (settings.namespace() != null) {
                // 命名空间放在客户端的缺省请求头上：登录、签发、吊销与 Transit 签名都经这里建的客户端，不用各处各加一遍
                builder.setDefaultHeaders(List.of(new BasicHeader(NAMESPACE_HEADER, settings.namespace())));
            }
            CloseableHttpClient client = builder.build();
            return new HttpComponentsClientHttpRequestFactory(client);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法建立连 OpenBao 的 TLS 上下文", e);
        }
    }
}
