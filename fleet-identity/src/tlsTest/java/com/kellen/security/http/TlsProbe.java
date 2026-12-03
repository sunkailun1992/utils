package com.kellen.security.http;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.TestPki;
import com.kellen.security.mtls.FleetTlsContexts;
import com.kellen.security.mtls.SpiffeTrustManager;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import java.io.IOException;
import java.math.BigInteger;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 服务端 TLS 测试的共用部分：按指定 HTTP 启动模式起一个只有探测接口的应用（身份来源换成 {@link FakeIdentitySource}），
 * 以及出示或不出示客户端证书的 JDK 客户端（每次新建，必是新连接）。
 */
final class TlsProbe {

    static final TestPki PKI = TestPki.create("github-dev");

    private TlsProbe() {
    }

    /**
     * 清掉本 JVM 记下的启动模式后起应用（每个应用都从自己的配置锁定启动模式）。
     */
    static ConfigurableApplicationContext start(Class<?> application, WebApplicationType type, FakeIdentitySource identity,
                                                String... properties) {
        SecurityStartupModes.resetForTests();
        return startKeepingRecordedModes(application, type, identity, properties);
    }

    /**
     * 不清记下的启动模式就起应用（模拟同一 JVM 里启动时已锁定的模式）。
     */
    static ConfigurableApplicationContext startKeepingRecordedModes(Class<?> application, WebApplicationType type,
                                                                    FakeIdentitySource identity, String... properties) {
        SpringApplication app = new SpringApplication(application);
        app.setWebApplicationType(type);
        app.addInitializers(context -> context.getBeanFactory().registerSingleton("workloadIdentitySource", identity));
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("server.port", "0");
        defaults.put("spring.application.name", "user");
        defaults.put("fleet.security.trust-domain", "github-dev");
        defaults.put("management.endpoints.web.exposure.include", "health");
        app.setDefaultProperties(defaults);
        List<String> args = new ArrayList<>();
        for (String property : properties) {
            args.add("--" + property);
        }
        return app.run(args.toArray(String[]::new));
    }

    static int port(ConfigurableApplicationContext context) {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** 出示 {@code service} 的证书、只接受信任域内服务端的客户端上下文。 */
    static SSLContext clientCert(String service) {
        return FleetTlsContexts.jdkClient(new FakeIdentitySource(PKI, service), FleetTlsContexts.inTrustDomain("github-dev"));
    }

    /** 不出示客户端证书、只接受信任域内服务端的客户端上下文。 */
    static SSLContext noClientCert() throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new SpiffeTrustManager(() -> List.of(PKI.root()),
                FleetTlsContexts.inTrustDomain("github-dev"))}, null);
        return context;
    }

    /** 一个新的 JDK 客户端（各自的连接池）；调用方负责关闭，用来测保持连接。 */
    static HttpClient client(SSLContext context) {
        return HttpClient.newBuilder().sslContext(context).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    static Response get(SSLContext context, String url) throws Exception {
        try (HttpClient client = client(context)) {
            return get(client, url);
        }
    }

    static Response get(HttpClient client, String url) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(), response.sslSession());
    }

    /**
     * @param status  状态码
     * @param body    响应体（探测接口返回服务端看到的对端身份，没有为 {@code none}）
     * @param session TLS 会话（明文为空）
     */
    record Response(int status, String body, Optional<SSLSession> session) {

        BigInteger serverSerial() throws Exception {
            return ((X509Certificate) session.orElseThrow().getPeerCertificates()[0]).getSerialNumber();
        }
    }
}
