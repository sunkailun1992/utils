package com.kellen.security.http;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.PortInUseException;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.SslInfo;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.channels.ServerSocketChannel;
import java.security.cert.X509Certificate;

import static com.kellen.security.http.TlsProbe.PKI;
import static com.kellen.security.http.TlsProbe.causeOf;
import static com.kellen.security.http.TlsProbe.client;
import static com.kellen.security.http.TlsProbe.clientCert;
import static com.kellen.security.http.TlsProbe.freePort;
import static com.kellen.security.http.TlsProbe.get;
import static com.kellen.security.http.TlsProbe.listenOnLoopbackLikeAnotherProcess;
import static com.kellen.security.http.TlsProbe.noClientCert;
import static com.kellen.security.http.TlsProbe.port;
import static com.kellen.security.http.TlsProbe.start;
import static com.kellen.security.http.TlsProbe.url;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Netty（WebFlux）：同样按身份证书走 TLS、换证后新连接见新证书；网关的形态（{@code fleet.security.http.server-tls=false}）主端口
 * 保持明文，只有独立管理端口走 TLS。
 */
@Tag("tls")
class FleetHttpReactiveServerTlsTest {

    private ConfigurableApplicationContext context;

    @AfterEach
    void stop() {
        if (context != null) {
            context.close();
        }
        SecurityStartupModes.resetForTests();
    }

    @Test
    void nettyServerAlsoPicksUpTheRotatedBundle() throws Exception {
        FakeIdentitySource identity = new FakeIdentitySource(PKI, "user");
        context = start(ReactiveProbe.class, WebApplicationType.REACTIVE, identity, "fleet.security.http.mode=permissive");
        String url = url("https", port(context), "/probe");
        assertThat(get(clientCert("gateway"), url).body()).isEqualTo("spiffe://github-dev/gateway");

        try (HttpClient kept = client(clientCert("gateway"))) {
            BigInteger before = get(kept, url).serverSerial();
            identity.rotate("user");
            assertThat(get(kept, url).serverSerial()).as("保持的连接沿用握手时的 TLS 会话").isEqualTo(before);
        }
        assertThat(get(noClientCert(), url).serverSerial()).as("新连接见新证书")
                .isEqualTo(identity.current().leaf().getSerialNumber());
    }

    @Test
    void doesNotStartBesideAnotherProcessListeningOnItsLoopbackPort() throws Exception {
        // 2026-12-15 本机构建偶发 PKIX 失败的局面：别的进程只在 127.0.0.1 上监听同一端口号。通配地址（IPv6 双栈）在 macOS 上
        // 照样绑得上，客户端连 127.0.0.1 进了那个进程；绑回环地址时内核拒绝，启动直接报端口占用。
        try (ServerSocketChannel other = listenOnLoopbackLikeAnotherProcess()) {
            int taken = ((InetSocketAddress) other.getLocalAddress()).getPort();

            assertThatThrownBy(() -> context = start(ReactiveProbe.class, WebApplicationType.REACTIVE,
                    new FakeIdentitySource(PKI, "user"), "fleet.security.http.mode=permissive", "server.port=" + taken))
                    .satisfies(thrown -> assertThat(causeOf(thrown, PortInUseException.class))
                            .hasValueSatisfying(clash -> assertThat(clash.getPort()).isEqualTo(taken)));
        }
    }

    @Test
    void mainPortStaysPlainWhenServerTlsIsDisabledButManagementPortIsTls() throws Exception {
        FakeIdentitySource identity = new FakeIdentitySource(PKI, "gateway");
        int managementPort = freePort();
        context = start(ReactiveProbe.class, WebApplicationType.REACTIVE, identity, "fleet.security.http.mode=permissive",
                "fleet.security.http.server-tls=false", "management.server.port=" + managementPort);

        assertThat(get(noClientCert(), url("http", port(context), "/probe")).status()).isEqualTo(200);
        assertThatThrownBy(() -> get(noClientCert(), url("https", port(context), "/probe")))
                .isInstanceOf(java.io.IOException.class);
        TlsProbe.Response health = get(noClientCert(), url("https", managementPort, "/actuator/health"));
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.serverSerial()).isEqualTo(identity.current().leaf().getSerialNumber());
        assertThat(context.getEnvironment().getProperty("spring.cloud.nacos.discovery.secure")).as("主端口明文，不登记 secure").isNull();
    }

    /**
     * 只有探测接口的 WebFlux 应用：返回服务端从 TLS 握手拿到的对端身份。测试类路径上同时有 Tomcat（Servlet 用例）与 Netty，
     * 排除 Tomcat 的响应式管理端口配置（网关只有 Netty），否则两套各定义一次管理端口的子上下文工厂。
     */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {"com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration",
            "org.springframework.boot.tomcat.autoconfigure.actuate.web.server.TomcatReactiveManagementContextAutoConfiguration"})
    @Import(ReactiveProbe.ProbeController.class)
    static class ReactiveProbe {

        @RestController
        static class ProbeController {

            @GetMapping("/probe")
            String probe(ServerHttpRequest request) {
                SslInfo ssl = request.getSslInfo();
                X509Certificate[] chain = ssl == null ? null : ssl.getPeerCertificates();
                if (chain != null && chain.length > 0) {
                    return SpiffeId.fromCertificate(chain[0]).map(String::valueOf).orElse("unknown");
                }
                return "none";
            }
        }
    }
}
