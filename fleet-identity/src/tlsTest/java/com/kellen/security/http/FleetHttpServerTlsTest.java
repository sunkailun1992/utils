package com.kellen.security.http;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.PortInUseException;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.channels.ServerSocketChannel;
import java.security.cert.X509Certificate;

import static com.kellen.security.http.TlsProbe.PKI;
import static com.kellen.security.http.TlsProbe.causeOf;
import static com.kellen.security.http.TlsProbe.clientCert;
import static com.kellen.security.http.TlsProbe.client;
import static com.kellen.security.http.TlsProbe.freePort;
import static com.kellen.security.http.TlsProbe.get;
import static com.kellen.security.http.TlsProbe.listenOnLoopbackLikeAnotherProcess;
import static com.kellen.security.http.TlsProbe.noClientCert;
import static com.kellen.security.http.TlsProbe.port;
import static com.kellen.security.http.TlsProbe.start;
import static com.kellen.security.http.TlsProbe.startKeepingRecordedModes;
import static com.kellen.security.http.TlsProbe.url;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tomcat：HTTP 启动模式不是 off 时主端口与独立管理端口都用身份证书走 TLS、要客户端证书但不强制（{@code client-auth: want}，
 * 由应用层按实时模式拒绝）；换证后已建立的连接照常、新连接见新证书，不重启；启动时 off 的 JVM 一直明文。
 */
@Tag("tls")
class FleetHttpServerTlsTest {

    private ConfigurableApplicationContext context;

    @AfterEach
    void stop() {
        if (context != null) {
            context.close();
        }
        SecurityStartupModes.resetForTests();
    }

    @Test
    void startupModePermissiveServesHttpsWithWantClientAuth() throws Exception {
        FakeIdentitySource identity = new FakeIdentitySource(PKI, "user");
        context = start(ServletProbe.class, WebApplicationType.SERVLET, identity, "fleet.security.http.mode=permissive");
        String url = url("https", port(context), "/probe");

        TlsProbe.Response anonymous = get(noClientCert(), url);
        assertThat(anonymous.status()).isEqualTo(200);
        assertThat(anonymous.body()).as("没出示证书也完成握手").isEqualTo("none");
        assertThat(anonymous.serverSerial()).isEqualTo(identity.current().leaf().getSerialNumber());
        assertThat(get(clientCert("gateway"), url).body()).isEqualTo("spiffe://github-dev/gateway");
    }

    @Test
    void doesNotStartBesideAnotherProcessListeningOnItsLoopbackPort() throws Exception {
        // 2026-12-15 本机构建偶发 PKIX 失败的局面：别的进程只在 127.0.0.1 上监听同一端口号。通配地址（IPv6 双栈）在 macOS 上
        // 照样绑得上，客户端连 127.0.0.1 进了那个进程；绑回环地址时内核拒绝，启动直接报端口占用。
        try (ServerSocketChannel other = listenOnLoopbackLikeAnotherProcess()) {
            int taken = ((InetSocketAddress) other.getLocalAddress()).getPort();

            assertThatThrownBy(() -> context = start(ServletProbe.class, WebApplicationType.SERVLET,
                    new FakeIdentitySource(PKI, "user"), "fleet.security.http.mode=permissive", "server.port=" + taken))
                    .satisfies(thrown -> assertThat(causeOf(thrown, PortInUseException.class))
                            .hasValueSatisfying(clash -> assertThat(clash.getPort()).isEqualTo(taken)));
        }
    }

    @Test
    void aJvmThatStartedOffServesPlainHttp() throws Exception {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("http", SecurityMode.OFF);
        context = startKeepingRecordedModes(ServletProbe.class, WebApplicationType.SERVLET, new FakeIdentitySource(PKI, "user"),
                "fleet.security.http.mode=strict");

        assertThat(get(noClientCert(), url("http", port(context), "/probe")).status()).isEqualTo(200);
        assertThatThrownBy(() -> get(noClientCert(), url("https", port(context), "/probe")))
                .isInstanceOf(java.io.IOException.class);
        assertThat(context.getEnvironment().getProperty("server.ssl.bundle")).isNull();
    }

    @Test
    void connectionsOpenedBeforeRotationKeepWorkingAndNewOnesSeeTheNewCertificate() throws Exception {
        FakeIdentitySource identity = new FakeIdentitySource(PKI, "user");
        context = start(ServletProbe.class, WebApplicationType.SERVLET, identity, "fleet.security.http.mode=permissive");
        String url = url("https", port(context), "/probe");

        try (HttpClient kept = client(clientCert("gateway"))) {
            BigInteger before = get(kept, url).serverSerial();
            identity.rotate("user");

            TlsProbe.Response again = get(kept, url);
            assertThat(again.status()).isEqualTo(200);
            assertThat(again.serverSerial()).as("保持的连接沿用握手时的 TLS 会话").isEqualTo(before);
        }
        assertThat(get(clientCert("gateway"), url).serverSerial()).as("新连接见新证书")
                .isEqualTo(identity.current().leaf().getSerialNumber());
    }

    @Test
    void separateManagementPortUsesTheIdentityBundleWithWantClientAuth() throws Exception {
        FakeIdentitySource identity = new FakeIdentitySource(PKI, "user");
        int managementPort = freePort();
        context = start(ServletProbe.class, WebApplicationType.SERVLET, identity, "fleet.security.http.mode=permissive",
                "management.server.port=" + managementPort);

        TlsProbe.Response health = get(noClientCert(), url("https", managementPort, "/actuator/health"));
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.serverSerial()).isEqualTo(identity.current().leaf().getSerialNumber());
        assertThat(get(clientCert("prometheus"), url("https", managementPort, "/actuator/health")).status())
                .isEqualTo(200);
    }

    @Test
    void nacosDiscoveryRegistersSecureInstances() {
        context = start(ServletProbe.class, WebApplicationType.SERVLET, new FakeIdentitySource(PKI, "user"),
                "fleet.security.http.mode=permissive");

        assertThat(context.getEnvironment().getProperty("spring.cloud.nacos.discovery.secure")).isEqualTo("true");
    }

    @Test
    void explicitlyDisabledServerSslFailsStartup() {
        assertThatThrownBy(() -> start(ServletProbe.class, WebApplicationType.SERVLET, new FakeIdentitySource(PKI, "user"),
                "fleet.security.http.mode=permissive", "server.ssl.enabled=false"))
                .hasStackTraceContaining("server.ssl.enabled");
    }

    /** 只有探测接口的 Servlet 应用：返回服务端从 TLS 握手拿到的对端身份。 */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration")
    @Import(ServletProbe.ProbeController.class)
    static class ServletProbe {

        @RestController
        static class ProbeController {

            @GetMapping("/probe")
            String probe(HttpServletRequest request) {
                if (request.getAttribute("jakarta.servlet.request.X509Certificate") instanceof X509Certificate[] chain
                        && chain.length > 0) {
                    return SpiffeId.fromCertificate(chain[0]).map(String::valueOf).orElse("unknown");
                }
                return "none";
            }
        }
    }
}
