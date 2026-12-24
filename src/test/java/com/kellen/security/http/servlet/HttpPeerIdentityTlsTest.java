package com.kellen.security.http.servlet;

import com.kellen.security.config.ActuatorSecurityConfig;
import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.TestPki;
import com.kellen.security.mtls.FleetTlsContexts;
import com.kellen.security.mtls.SpiffeTrustManager;
import com.kellen.security.oauth2.FleetResourceServerAutoConfiguration;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.jackson.JacksonEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.env.EnvironmentEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.AvailabilityProbesAutoConfiguration;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration;
import org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.actuate.web.ServletManagementContextAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.actuate.web.server.TomcatServletManagementContextAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.server.PortInUseException;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.actuate.endpoint.web.WebMvcHealthEndpointExtensionAutoConfiguration;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * servlet 服务按策略表核对 HTTP 调用方身份（真实 Tomcat TLS 加 JDK 客户端，{@link FakeIssuer} 签访问令牌）：身份过滤器在 Actuator
 * 链与资源服务器链里各一个；permissive 只记“本该拒绝”，strict 握手完成后回 403；原有的访问令牌与运维令牌照旧；独立管理端口只认
 * 管理调用方；运行中经 Nacos 从 permissive 切到 strict 不用重启。
 */
@Tag("tls")
class HttpPeerIdentityTlsTest {

    private static final TestPki PKI = TestPki.create("github-dev");

    private static final FakeIssuer KEYCLOAK = FakeIssuer.start();

    private static final String ACTUATOR_TOKEN = "unit-test-actuator-token";

    /**
     * 服务端（主端口与独立管理端口）只绑这个地址，客户端也连它。不绑通配地址：macOS 上通配地址（IPv6 双栈）能与别的进程只在
     * 127.0.0.1 上的监听共用同一端口号，端口 0 也会被分到这样的端口，连 127.0.0.1 的请求进了那个进程。
     */
    private static final String HOST = "127.0.0.1";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private ConfigurableApplicationContext context;

    @BeforeEach
    void addRegistry() {
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void stop() {
        if (context != null) {
            context.close();
        }
        Metrics.globalRegistry.remove(registry);
        SecurityStartupModes.resetForTests();
    }

    @AfterAll
    static void stopIssuer() {
        KEYCLOAK.close();
    }

    @Test
    void permissiveWithoutClientCertificateIsAllowedAndRecordedAsWouldReject() throws Exception {
        start("permissive");

        assertThat(get(noClientCert(), "/actuator/health").status()).isEqualTo(200);
        assertThat(decisions("would_reject", "no_identity")).isEqualTo(1.0);
    }

    @Test
    void strictWithoutClientCertificateIs403AfterTheHandshake() throws Exception {
        start("strict");

        Response response = get(noClientCert(), "/api/probe", bearer());
        assertThat(response.session()).as("握手照常完成，由应用层拒绝").isPresent();
        assertThat(response.status()).isEqualTo(403);
        assertThat(decisions("rejected", "no_identity")).isEqualTo(1.0);
    }

    @Test
    void strictCallerNotInTheRouteIs403() throws Exception {
        start("strict");

        assertThat(get(clientCert("rag"), "/api/probe", bearer()).status()).isEqualTo(403);
        assertThat(decisions("rejected", "caller_not_allowed")).isEqualTo(1.0);
    }

    @Test
    void gatewayIdentityStillNeedsAnAccessToken() throws Exception {
        start("strict");

        assertThat(get(clientCert("gateway"), "/api/probe").status()).isEqualTo(401);
        assertThat(get(clientCert("gateway"), "/api/probe", bearer()).status()).isEqualTo(200);
    }

    @Test
    void prometheusCanScrapeManagementButNotBusinessRoutes() throws Exception {
        start("strict");

        assertThat(get(clientCert("prometheus"), "/actuator/env", "actuatorReq", ACTUATOR_TOKEN).status()).isEqualTo(200);
        assertThat(get(clientCert("prometheus"), "/actuator/env").status()).as("运维令牌照旧").isEqualTo(401);
        assertThat(get(clientCert("prometheus"), "/api/probe", bearer()).status()).isEqualTo(403);
    }

    @Test
    void managementRouteOnASeparatePortOnlyAcceptsManagementCallers() throws Exception {
        int managementPort = freePort();
        start("strict", "management.server.port=" + managementPort);
        String health = "https://" + HOST + ":" + managementPort + "/actuator/health";

        assertThat(get(clientCert("gateway"), URI.create(health)).status()).isEqualTo(403);
        assertThat(get(clientCert("prometheus"), URI.create(health)).status()).isEqualTo(200);
        assertThat(get(clientCert("prometheus"), URI.create("https://" + HOST + ":" + managementPort + "/not-an-endpoint")).status())
                .as("独立管理端口上的非端点路径也按管理路由核对：prometheus 过了身份这一层，落到资源服务器链再要访问令牌").isEqualTo(401);
        assertThat(get(clientCert("gateway"), URI.create("https://" + HOST + ":" + managementPort + "/not-an-endpoint")).status())
                .isEqualTo(403);
    }

    /**
     * Kubernetes 的 kubelet 探针不带客户端证书：策略开了 anonymous-probes 时只放行 GET 的存活与就绪两个路径，记 anonymous_probe；
     * 其余没有证书的请求照旧 403。
     */
    @Test
    void strictLetsAnonymousProbesThroughWhenThePolicyTurnsThemOn() throws Exception {
        start("strict", "fleet.security.http.anonymous-probes=true", "management.endpoint.health.probes.enabled=true");

        assertThat(get(noClientCert(), "/actuator/health/liveness").status()).isEqualTo(200);
        assertThat(get(noClientCert(), "/actuator/health/readiness").status()).isEqualTo(200);
        assertThat(decisions("allowed", "anonymous_probe")).isEqualTo(2.0);
        assertThat(get(noClientCert(), "/actuator/health").status()).as("不是探针路径").isEqualTo(403);
        assertThat(get(noClientCert(), "/actuator/env", "actuatorReq", ACTUATOR_TOKEN).status()).isEqualTo(403);
        assertThat(get(noClientCert(), "/api/probe", bearer()).status()).isEqualTo(403);
        assertThat(decisions("rejected", "no_identity")).isEqualTo(3.0);
    }

    @Test
    void strictRejectsAnonymousProbesByDefault() throws Exception {
        start("strict", "management.endpoint.health.probes.enabled=true");

        assertThat(get(noClientCert(), "/actuator/health/liveness").status()).isEqualTo(403);
        assertThat(get(noClientCert(), "/actuator/health/readiness").status()).isEqualTo(403);
        assertThat(get(clientCert("prometheus"), "/actuator/health/liveness").status()).as("探针端点本身开着，拦下的是没有证书").isEqualTo(200);
        assertThat(decisions("allowed", "anonymous_probe")).isZero();
    }

    /** 出示了证书就按调用方身份核对，不因为路径是探针而放宽：不在管理路由名单里的调用方照旧 403。 */
    @Test
    void aCallerWithACertificateIsStillCheckedOnTheProbePaths() throws Exception {
        start("strict", "fleet.security.http.anonymous-probes=true", "management.endpoint.health.probes.enabled=true");

        assertThat(get(clientCert("gateway"), "/actuator/health/liveness").status()).isEqualTo(403);
        assertThat(get(clientCert("prometheus"), "/actuator/health/liveness").status()).isEqualTo(200);
        assertThat(decisions("allowed", "anonymous_probe")).isZero();
    }

    /** gateway、ai-agent 的管理端口是独立的：探针打在那个端口上，同样只放行两个探针路径。 */
    @Test
    void anonymousProbesAlsoWorkOnASeparateManagementPort() throws Exception {
        int managementPort = freePort();
        start("strict", "management.server.port=" + managementPort, "fleet.security.http.anonymous-probes=true",
                "management.endpoint.health.probes.enabled=true");
        String management = "https://" + HOST + ":" + managementPort;

        assertThat(get(noClientCert(), URI.create(management + "/actuator/health/readiness")).status()).isEqualTo(200);
        assertThat(get(noClientCert(), URI.create(management + "/actuator/health")).status()).isEqualTo(403);
        assertThat(get(noClientCert(), URI.create(management + "/not-an-endpoint")).status()).isEqualTo(403);
    }

    @Test
    void callerIdentityIsAvailableToTheApplication() throws Exception {
        start("strict");

        assertThat(get(clientCert("gateway"), "/api/probe", bearer()).body()).isEqualTo("spiffe://github-dev/gateway");
    }

    @Test
    void liveSwitchFromPermissiveToStrictTakesEffectWithoutRestart() throws Exception {
        start("permissive");
        assertThat(get(noClientCert(), "/actuator/health").status()).isEqualTo(200);

        Map<String, Object> pushed = Map.of("fleet.security.http.mode", "strict");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("pushed", pushed));
        context.publishEvent(new EnvironmentChangeEvent(context, Set.of("fleet.security.http.mode")));

        assertThat(get(noClientCert(), "/actuator/health").status()).isEqualTo(403);
    }

    /** 终审 I1：服务自己加的专用链（排在最前、全部放行）也要核对调用方，不能只靠 Actuator 链与资源服务器链。 */
    @Test
    void aServiceDefinedChainAlsoChecksTheCaller() throws Exception {
        start(new Class<?>[]{ServiceDefinedChain.class}, "strict");

        assertThat(get(noClientCert(), "/auth/probe").status()).isEqualTo(403);
        assertThat(get(clientCert("gateway"), "/auth/probe").status()).isEqualTo(200);
    }

    /** 终审 I1：有链上没有身份过滤器（例如 web.ignoring() 绕开 Spring Security 的路径）就启动失败，不能静默漏核。 */
    @Test
    void aChainWithoutTheIdentityFilterFailsStartup() {
        assertThatThrownBy(() -> start(new Class<?>[]{IgnoringCustomizer.class}, "permissive"))
                .hasStackTraceContaining("身份过滤器");
    }

    /** HTTP 启动模式 off 时端口是明文、不核对调用方，也就不查各条链。 */
    @Test
    void offModeDoesNotGuardTheChains() {
        start(new Class<?>[]{IgnoringCustomizer.class}, "off");

        assertThat(context.isActive()).isTrue();
    }

    @Test
    void doesNotStartBesideAnotherProcessListeningOnItsLoopbackPort() throws Exception {
        // 2026-12-15 本机构建偶发 PKIX 失败的局面：别的进程只在 127.0.0.1 上监听同一端口号。通配地址（IPv6 双栈）在 macOS 上
        // 照样绑得上，客户端连 127.0.0.1 进了那个进程；绑回环地址时内核拒绝，启动直接报端口占用。
        try (ServerSocketChannel other = listenOnLoopbackLikeAnotherProcess()) {
            int taken = ((InetSocketAddress) other.getLocalAddress()).getPort();

            assertThatThrownBy(() -> start("permissive", "server.port=" + taken))
                    .satisfies(thrown -> assertThat(causeOf(thrown, PortInUseException.class))
                            .hasValueSatisfying(clash -> assertThat(clash.getPort()).isEqualTo(taken)));
        }
    }

    private void start(String mode, String... extra) {
        start(new Class<?>[0], mode, extra);
    }

    private void start(Class<?>[] sources, String mode, String... extra) {
        SecurityStartupModes.resetForTests();
        Class<?>[] primary = new Class<?>[sources.length + 1];
        primary[0] = TestApplication.class;
        System.arraycopy(sources, 0, primary, 1, sources.length);
        SpringApplication application = new SpringApplication(primary);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        application.addInitializers(initialized -> initialized.getBeanFactory()
                .registerSingleton("workloadIdentitySource", new FakeIdentitySource(PKI, "user")));
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("server.port", "0");
        defaults.put("server.address", HOST);
        defaults.put("spring.application.name", "user");
        defaults.put("management.endpoints.web.exposure.include", "health,env");
        defaults.put("security.actuator.token", ACTUATOR_TOKEN);
        defaults.put("spring.security.oauth2.resourceserver.jwt.issuer-uri", KEYCLOAK.issuer());
        defaults.put("spring.security.oauth2.resourceserver.jwt.jws-algorithms", "RS256");
        defaults.put("spring.security.oauth2.resourceserver.jwt.audiences", "github-api");
        defaults.put("fleet.security.oauth2.machine-clients", "github-rag");
        defaults.put("fleet.security.trust-domain", "github-dev");
        defaults.put("fleet.security.http.management-callers[0]", "prometheus");
        defaults.put("fleet.security.http.management-callers[1]", "dev-tools");
        defaults.put("fleet.security.http.default-callers[0]", "gateway");
        defaults.put("fleet.security.http.default-callers[1]", "dev-tools");
        List<String> args = new ArrayList<>();
        args.add("--fleet.security.http.mode=" + mode);
        for (String property : extra) {
            args.add("--" + property);
            if (property.startsWith("management.server.port=")) {
                // 独立管理端口也只绑回环地址。只在给了独立管理端口时设：管理端口与主端口相同时 Spring Boot 不许设管理地址。
                defaults.put("management.server.address", HOST);
            }
        }
        application.setDefaultProperties(defaults);
        context = application.run(args.toArray(String[]::new));
    }

    private Response get(SSLContext tls, String path, String... headers) throws Exception {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        return get(tls, URI.create("https://" + HOST + ":" + port + path), headers);
    }

    private static Response get(SSLContext tls, URI uri, String... headers) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET();
            for (int i = 0; i + 1 < headers.length; i += 2) {
                request.header(headers[i], headers[i + 1]);
            }
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body(), response.sslSession());
        }
    }

    private static String[] bearer() {
        return new String[]{"Authorization", "Bearer " + KEYCLOAK.machineToken("github-rag")};
    }

    private static SSLContext clientCert(String service) {
        return FleetTlsContexts.jdkClient(new FakeIdentitySource(PKI, service), FleetTlsContexts.inTrustDomain("github-dev"));
    }

    private static SSLContext noClientCert() throws Exception {
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{new SpiffeTrustManager(() -> List.of(PKI.root()),
                FleetTlsContexts.inTrustDomain("github-dev"))}, null);
        return tls;
    }

    /** 像本机别的进程那样只在 IPv4 回环地址上监听（IPv4 套接字，不是 JDK 缺省的 IPv6 双栈），端口由内核分配；调用方负责关闭。 */
    private static ServerSocketChannel listenOnLoopbackLikeAnotherProcess() throws IOException {
        ServerSocketChannel channel = ServerSocketChannel.open(StandardProtocolFamily.INET);
        try {
            return channel.bind(new InetSocketAddress(HOST, 0));
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** {@code thrown} 自己或它的某一层原因里第一个 {@code type} 类型的异常。 */
    private static <T extends Throwable> Optional<T> causeOf(Throwable thrown, Class<T> type) {
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return Optional.of(type.cast(cause));
            }
        }
        return Optional.empty();
    }

    /** 先取一个空闲端口给独立管理端口：在 {@link #HOST} 上取，与管理端口绑定的地址一致。 */
    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            return socket.getLocalPort();
        }
    }

    /**
     * 本用例里某个结果与原因的判定次数，各条路由合计。不能只取第一个计数器：全局注册表里别的用例建过的计数器（同一结果与原因、
     * 另一条路由）也会挂到本用例的注册表上，计数是 0，取到它就读成了没发生。
     */
    private double decisions(String result, String reason) {
        return registry.find("fleet.http.identity.decisions").tags("side", "server", "result", result, "reason", reason)
                .counters().stream().mapToDouble(Counter::count).sum();
    }

    private record Response(int status, String body, Optional<SSLSession> session) {
    }

    /** 服务自己加的专用链（例如短信登录路径）：排在最前、全部放行（终审 I1）。 */
    @Configuration(proxyBeanMethods = false)
    @Import(ServiceDefinedChain.LoginController.class)
    static class ServiceDefinedChain {

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain loginChain(HttpSecurity http) throws Exception {
            return http.securityMatcher("/auth/**").authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                    .csrf(csrf -> csrf.disable()).build();
        }

        @RestController
        static class LoginController {

            @GetMapping("/auth/probe")
            String probe() {
                return "login";
            }
        }
    }

    /** 绕开 Spring Security 的路径：web.ignoring() 生成的链上没有任何过滤器（终审 I1）。 */
    @Configuration(proxyBeanMethods = false)
    static class IgnoringCustomizer {

        @Bean
        WebSecurityCustomizer ignorePublic() {
            return web -> web.ignoring().requestMatchers("/public/**");
        }
    }

    /** 与服务相同的两条安全链（Actuator 链、资源服务器链）、真实 Tomcat 与独立管理端口，加一个探测接口。 */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            ConfigurationPropertiesAutoConfiguration.class,
            ApplicationAvailabilityAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            EndpointAutoConfiguration.class,
            JacksonEndpointAutoConfiguration.class,
            WebEndpointAutoConfiguration.class,
            ManagementContextAutoConfiguration.class,
            ServletManagementContextAutoConfiguration.class,
            EnvironmentEndpointAutoConfiguration.class,
            HealthContributorAutoConfiguration.class,
            HealthContributorRegistryAutoConfiguration.class,
            HealthEndpointAutoConfiguration.class,
            AvailabilityProbesAutoConfiguration.class,
            WebMvcHealthEndpointExtensionAutoConfiguration.class,
            SecurityAutoConfiguration.class,
            ServletWebSecurityAutoConfiguration.class,
            SecurityFilterAutoConfiguration.class,
            TomcatServletWebServerAutoConfiguration.class,
            TomcatServletManagementContextAutoConfiguration.class,
            SslAutoConfiguration.class,
            OAuth2ResourceServerAutoConfiguration.class, OAuth2ResourceServerWebSecurityAutoConfiguration.class,
            FleetResourceServerAutoConfiguration.class,
            FleetHttpSecurityAutoConfiguration.class,
            FleetHttpPeerIdentityAutoConfiguration.class
    })
    @Import({ActuatorSecurityConfig.class, TestApplication.ProbeController.class})
    static class TestApplication {

        @Bean
        StubSecurityContextRpcService securityContextRpcService() {
            return new StubSecurityContextRpcService();
        }

        @RestController
        static class ProbeController {

            @GetMapping("/api/probe")
            String probe(HttpServletRequest request) {
                return HttpCallerIdentity.of(request).map(String::valueOf).orElse("none");
            }
        }
    }
}
