package com.kellen.http.internal;

import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.resilience.FleetResilienceAutoConfiguration;
import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.traffic.CanaryAutoConfiguration;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryTestPolicies;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.cloud.client.discovery.composite.CompositeDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.composite.reactive.ReactiveCompositeDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.simple.SimpleDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.simple.reactive.SimpleReactiveDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.loadbalancer.reactive.ReactorLoadBalancerClientAutoConfiguration;
import org.springframework.cloud.loadbalancer.config.BlockingLoadBalancerClientAutoConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import java.net.InetAddress;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

/**
 * 内部 HTTP 客户端（设计第二期）：经服务发现加 LoadBalancer 选实例；灰度请求去有灰度实例的服务时只选 {@code <服务>-canary-<标签>}，
 * 选不到就失败、不回落，去没有灰度实例的服务时选正常实例、照样带凭据；按目标服务的稳定身份核对对端，不符时请求不发出并记
 * {@code server_mismatch}。用 SimpleDiscoveryClient 登记稳定与灰度实例，各为一个出示指定身份的 TLS MockWebServer。
 * 熔断（{@code enforce} 档的两条）：身份不符不计，稳定与灰度两个泳道各算各的。
 */
@Tag("tls")
class FleetInternalHttpTest {

    private static final TestPki PKI = TestPki.create("github-dev");

    private final FakeIdentitySource ai = new FakeIdentitySource(PKI, "ai");

    private final List<MockWebServer> servers = new ArrayList<>();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private MockWebServer stable;

    private MockWebServer canary;

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void stop() {
        servers.forEach(MockWebServer::close);
        CanaryContext.clear();
        SecurityStartupModes.resetForTests();
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void stableCallSelectsOnlyStableInstances() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().run(context -> {
            assertThat(webGet(context, "ai-agent")).isEqualTo(200);
            RecordedRequest request = stable.takeRequest(5, TimeUnit.SECONDS);
            assertThat(SpiffeId.fromCertificate((X509Certificate) request.getHandshake().peerCertificates().get(0)))
                    .as("出示本服务的证书").contains(SpiffeId.forService("github-dev", "ai"));
            assertThat(canary.getRequestCount()).isZero();
        });
    }

    @Test
    void canaryContextSelectsOnlyTheCanaryInstancesAndSignsTheGrantForTheTarget() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().run(context -> {
            assertThat(withCanary(() -> webGet(context, "ai-agent"))).isEqualTo(200);
            assertSignedForAiAgent(canary.takeRequest(5, TimeUnit.SECONDS));
            assertThat(stable.getRequestCount()).isZero();
        });
    }

    /** 目标没有灰度实例：由正常实例处理，凭据照样签给它，它再往下一跳还能回到灰度。两种客户端一样，都记一条去了正常实例。 */
    @Test
    void aTargetWithoutACanaryIsServedByTheNormalInstanceAndKeepsTheMark() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().withPropertyValues("traffic.governance.canary.services=rag").run(context -> {
            try (MockedStatic<TrafficRouteObservation> observation = mockStatic(TrafficRouteObservation.class)) {
                assertThat(withCanary(() -> restGet(context, "ai-agent"))).isEqualTo(200);
                observation.verify(() -> TrafficRouteObservation.record("http_consumer", "stable", "selected"));
                observation.verifyNoMoreInteractions();
            }
            assertThat(withCanary(() -> webGet(context, "ai-agent"))).isEqualTo(200);

            assertSignedForAiAgent(stable.takeRequest(5, TimeUnit.SECONDS));
            assertSignedForAiAgent(stable.takeRequest(5, TimeUnit.SECONDS));
            assertThat(canary.getRequestCount()).isZero();
        });
    }

    @Test
    void canaryGrantCarriedAsARequestAttributeSurvivesAThreadHop() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().run(context -> {
            Integer status = Mono.defer(() -> context.getBean(FleetInternalHttp.class).webClient("ai-agent").build()
                            .get().uri("/probe").attribute(FleetInternalHttp.CANARY_ATTRIBUTE, CanaryTestPolicies.MARKED)
                            .retrieve().toBodilessEntity().map(response -> response.getStatusCode().value()))
                    .subscribeOn(Schedulers.boundedElastic()).block(Duration.ofSeconds(10));
            assertThat(status).isEqualTo(200);
            assertThat(canary.getRequestCount()).isEqualTo(1);
            assertThat(stable.getRequestCount()).isZero();
        });
    }

    /**
     * 排在灰度过滤器前面的过滤器换了线程（取访问令牌在 boundedElastic 线程上，访问令牌过滤器排在最前）：建请求时记下的灰度授权
     * 照样把请求送到灰度实例，不会因为线程变量丢了而落到稳定实例。
     */
    @Test
    void theCanaryGrantSurvivesAFilterThatSwitchesThreadsFirst() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().run(context -> {
            ExchangeFilterFunction switchThreads = (request, next) -> Mono.just(request)
                    .publishOn(Schedulers.boundedElastic()).flatMap(next::exchange);
            WebClient client = context.getBean(FleetInternalHttp.class).webClient("ai-agent")
                    .filters(filters -> filters.add(0, switchThreads)).build();
            Integer status = withCanary(() -> client.get().uri("/probe").retrieve().toBodilessEntity()
                    .map(response -> response.getStatusCode().value()).block(Duration.ofSeconds(10)));
            assertThat(status).isEqualTo(200);
            assertThat(canary.getRequestCount()).isEqualTo(1);
            assertThat(stable.getRequestCount()).isZero();
        });
    }

    /** 清单里写着有灰度实例、实际没起来（这里换个标签，登记的灰度实例就对不上了）：报错，不悄悄去正常实例。 */
    @Test
    void aCanaryThatIsNotRunningFailsWithoutFallingBackToStable() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().withPropertyValues("traffic.governance.canary.tag=missing").run(context -> {
            assertThatThrownBy(() -> withCanary(() -> webGet(context, "ai-agent")))
                    .as("LoadBalancer 选不到灰度实例回 503，不查稳定服务名")
                    .isInstanceOf(org.springframework.web.reactive.function.client.WebClientResponseException.ServiceUnavailable.class);
            assertThat(stable.getRequestCount()).isZero();
            assertThat(canary.getRequestCount()).isZero();
        });
    }

    @Test
    void canaryInstanceIsVerifiedAgainstTheStableServiceIdentity() throws Exception {
        tlsInstances("ai-agent", "ai-agent-canary-gray");

        runner().run(context -> {
            assertThatThrownBy(() -> withCanary(() -> webGet(context, "ai-agent")))
                    .hasRootCauseInstanceOf(java.security.cert.CertificateException.class);
            assertThat(canary.getRequestCount()).as("灰度实例的身份写成灰度名就拒绝").isZero();
        });
    }

    @Test
    void serverWithTheWrongIdentityReceivesNoRequest() throws Exception {
        tlsInstances("rag", "ai-agent");

        runner().run(context -> {
            assertThatThrownBy(() -> webGet(context, "ai-agent")).hasRootCauseInstanceOf(java.security.cert.CertificateException.class);
            assertThat(stable.getRequestCount()).isZero();
            assertThat(serverMismatches("ai-agent")).isEqualTo(1.0);
        });
    }

    @Test
    void restClientBehavesTheSame() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().run(context -> {
            assertThat(restGet(context, "ai-agent")).isEqualTo(200);
            assertThat(stable.getRequestCount()).isEqualTo(1);
            assertThat(withCanary(() -> restGet(context, "ai-agent"))).isEqualTo(200);
            assertSignedForAiAgent(canary.takeRequest(5, TimeUnit.SECONDS));
            assertThat(stable.getRequestCount()).isEqualTo(1);
        });
    }

    @Test
    void restClientWithTheWrongServerIdentitySendsNothing() throws Exception {
        tlsInstances("rag", "ai-agent");

        runner().run(context -> {
            assertThatThrownBy(() -> restGet(context, "ai-agent")).hasRootCauseInstanceOf(java.security.cert.CertificateException.class);
            assertThat(stable.getRequestCount()).isZero();
            assertThat(serverMismatches("ai-agent")).isEqualTo(1.0);
        });
    }

    @Test
    void callerSuppliedGrantHeaderIsStripped() throws Exception {
        tlsInstances("ai-agent", "ai-agent");

        runner().run(context -> {
            Integer status = context.getBean(FleetInternalHttp.class).webClient("ai-agent").build().get().uri("/probe")
                    .header(CanaryGrant.HEADER, "forged").retrieve().toBodilessEntity()
                    .map(response -> response.getStatusCode().value()).block(Duration.ofSeconds(10));
            assertThat(status).isEqualTo(200);
            assertThat(stable.takeRequest(5, TimeUnit.SECONDS).getHeaders().get(CanaryGrant.HEADER)).isNull();
        });
    }

    /**
     * 终审 C1：Nacos 实例没声明 TLS（没有 secure 元数据）时 {@code getScheme()} 是 http，LoadBalancer 重建地址会把 https 基址改成
     * http。TLS 模式下必须拒绝：明文实例收不到请求，记 {@code insecure_instance}——走不走 TLS 不能由注册中心的自报信息决定。
     */
    @Test
    void insecureRegistryInstanceInTlsModeReceivesNoRequest() throws Exception {
        stable = plainServer();

        registryRunner(stable.getPort()).run(context -> {
            assertThatThrownBy(() -> webGet(context, "ai-agent")).isInstanceOf(InsecureInstanceException.class);
            assertThat(stable.getRequestCount()).as("明文实例不能收到请求").isZero();
            assertThat(decisions("ai-agent", "insecure_instance")).isEqualTo(1.0);
        });
    }

    @Test
    void restClientRefusesAnInsecureRegistryInstanceToo() throws Exception {
        stable = plainServer();

        registryRunner(stable.getPort()).run(context -> {
            assertThatThrownBy(() -> restGet(context, "ai-agent")).isInstanceOf(InsecureInstanceException.class);
            assertThat(stable.getRequestCount()).as("明文实例不能收到请求").isZero();
            assertThat(decisions("ai-agent", "insecure_instance")).isEqualTo(1.0);
        });
    }

    /** 声明了 TLS 的注册中心实例照常走 https 并核对身份（修 C1 不能误伤正常实例）。 */
    @Test
    void secureRegistryInstanceIsCalledOverTls() throws Exception {
        stable = tlsServer("ai-agent");

        registryRunner(stable.getPort(), true).run(context -> {
            assertThat(webGet(context, "ai-agent")).isEqualTo(200);
            assertThat(restGet(context, "ai-agent")).isEqualTo(200);
            assertThat(stable.getRequestCount()).isEqualTo(2);
        });
    }

    @Test
    void offModeUsesPlainHttpThroughTheLoadBalancer() throws Exception {
        SecurityStartupModes.record("http", SecurityMode.OFF);
        stable = plainServer();

        new ApplicationContextRunner().withConfiguration(configurations()).withPropertyValues(properties())
                .withPropertyValues("spring.cloud.discovery.client.simple.instances.ai-agent[0].uri=http://localhost:" + stable.getPort())
                .run(context -> assertThat(webGet(context, "ai-agent")).isEqualTo(200));
        assertThat(stable.getRequestCount()).isEqualTo(1);
    }

    /** 对端身份不符是我们这边拒绝握手，请求没有送到，不算目标的失败：10 次都照常报证书错误，熔断不打开。 */
    @Test
    void aWrongIdentityIsNotCounted() throws Exception {
        tlsInstances("rag", "ai-agent");

        runner().withPropertyValues("fleet.resilience.mode=enforce").run(context -> {
            for (int i = 0; i < 10; i++) {
                assertThatThrownBy(() -> webGet(context, "ai-agent")).as("第 %d 次", i + 1)
                        .hasRootCauseInstanceOf(java.security.cert.CertificateException.class);
            }
            assertThat(stable.getRequestCount()).isZero();
        });
    }

    /** 熔断按泳道分开：灰度实例连回 5 次 503 后灰度熔断打开，灰度调用被拒、不回落稳定实例；稳定调用照常。 */
    @Test
    void anOpenCanaryLeavesStableAlone() throws Exception {
        stable = tlsServer("ai-agent");
        canary = tlsServer("ai-agent", 503, 5);

        runner().withPropertyValues("fleet.resilience.mode=enforce").run(context -> {
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> withCanary(() -> webGet(context, "ai-agent")))
                        .isInstanceOf(org.springframework.web.reactive.function.client.WebClientResponseException.ServiceUnavailable.class);
            }
            assertThatThrownBy(() -> withCanary(() -> webGet(context, "ai-agent")))
                    .isInstanceOf(org.springframework.web.reactive.function.client.WebClientRequestException.class)
                    .hasCauseInstanceOf(CallRejectedIOException.class);
            assertThat(canary.getRequestCount()).isEqualTo(5);
            assertThat(stable.getRequestCount()).as("灰度被拒不回落稳定实例").isZero();

            assertThat(webGet(context, "ai-agent")).isEqualTo(200);
            assertThat(stable.getRequestCount()).isEqualTo(1);
        });
    }

    /** 调用方取消流式响应（例如用户关掉页面）时，到上游的连接要真正关掉，上游才会停下（ai 取消患者分析流的场景）。 */
    @Test
    void cancellingAStreamClosesTheUpstreamConnection() {
        SecurityStartupModes.record("http", SecurityMode.OFF);
        java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
        reactor.netty.DisposableServer upstream = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> {
                    request.withConnection(connection -> connection.onDispose(closed::countDown));
                    return response.header("Content-Type", "text/event-stream")
                            .sendString(reactor.core.publisher.Flux.just("data: first\n\n").concatWith(reactor.core.publisher.Flux.never()));
                }).bindNow(Duration.ofSeconds(5));
        try {
            new ApplicationContextRunner().withConfiguration(configurations()).withPropertyValues(properties())
                    .withPropertyValues("spring.cloud.discovery.client.simple.instances.ai-agent[0].uri=http://127.0.0.1:" + upstream.port())
                    .run(context -> {
                        List<String> first = context.getBean(FleetInternalHttp.class).webClient("ai-agent").build().get()
                                .uri("/stream").retrieve().bodyToFlux(String.class).take(1).collectList().block(Duration.ofSeconds(10));
                        assertThat(first).containsExactly("first");
                        assertThat(closed.await(5, TimeUnit.SECONDS)).as("取消后上游连接已关闭").isTrue();
                    });
        } finally {
            upstream.disposeNow();
        }
    }

    private ApplicationContextRunner runner() {
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);
        return new ApplicationContextRunner().withConfiguration(configurations())
                .withBean(WorkloadIdentitySource.class, () -> ai)
                .withPropertyValues(properties())
                .withPropertyValues(
                        "spring.cloud.discovery.client.simple.instances.ai-agent[0].uri=https://localhost:" + stable.getPort(),
                        "spring.cloud.discovery.client.simple.instances.ai-agent-canary-gray[0].uri=https://localhost:"
                                + canary.getPort());
    }

    private ApplicationContextRunner registryRunner(int port) {
        return registryRunner(port, false);
    }

    /** TLS 模式（permissive 启动），ai-agent 只有一个仿 Nacos 的实例，{@code secure} 为它是否声明了 TLS。 */
    private ApplicationContextRunner registryRunner(int port, boolean secure) {
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);
        ServiceInstance instance = new DefaultServiceInstance("ai-agent-registry", "ai-agent", "localhost", port, secure) {
            /** SCA NacosServiceInstance 的写法：scheme 取 getUri()，没声明 secure 时是 http。 */
            @Override
            public String getScheme() {
                return getUri().getScheme();
            }
        };
        return new ApplicationContextRunner().withConfiguration(configurations())
                .withBean(WorkloadIdentitySource.class, () -> ai)
                .withBean("registryDiscovery", DiscoveryClient.class, () -> new DiscoveryClient() {
                    @Override
                    public String description() {
                        return "registry-like";
                    }

                    @Override
                    public List<ServiceInstance> getInstances(String serviceId) {
                        return "ai-agent".equals(serviceId) ? List.of(instance) : List.of();
                    }

                    @Override
                    public List<String> getServices() {
                        return List.of("ai-agent");
                    }
                })
                .withBean("registryReactiveDiscovery", ReactiveDiscoveryClient.class, () -> new ReactiveDiscoveryClient() {
                    @Override
                    public String description() {
                        return "registry-like";
                    }

                    @Override
                    public Flux<ServiceInstance> getInstances(String serviceId) {
                        return "ai-agent".equals(serviceId) ? Flux.just(instance) : Flux.empty();
                    }

                    @Override
                    public Flux<String> getServices() {
                        return Flux.just("ai-agent");
                    }
                })
                .withPropertyValues(properties());
    }

    private static AutoConfigurations configurations() {
        return AutoConfigurations.of(org.springframework.cloud.commons.util.UtilAutoConfiguration.class,
                SimpleDiscoveryClientAutoConfiguration.class, CompositeDiscoveryClientAutoConfiguration.class,
                SimpleReactiveDiscoveryClientAutoConfiguration.class, ReactiveCompositeDiscoveryClientAutoConfiguration.class,
                org.springframework.cloud.client.loadbalancer.LoadBalancerAutoConfiguration.class,
                org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration.class,
                BlockingLoadBalancerClientAutoConfiguration.class, ReactorLoadBalancerClientAutoConfiguration.class,
                FleetHttpSecurityAutoConfiguration.class, FleetResilienceAutoConfiguration.class, CanaryAutoConfiguration.class,
                FleetInternalHttpAutoConfiguration.class);
    }

    /** 本服务是 ai 的正常实例，ai-agent 有灰度实例。 */
    private static String[] properties() {
        return new String[]{"spring.application.name=ai", "fleet.security.trust-domain=github-dev",
                "traffic.governance.canary.enabled=true", "traffic.governance.canary.tag=" + CanaryTestPolicies.TAG,
                "traffic.governance.canary.signing-key=" + CanaryTestPolicies.KEY, "traffic.governance.canary.services=ai-agent",
                "spring.cloud.loadbalancer.cache.enabled=false"};
    }

    /** 稳定实例与灰度实例各一个，分别出示 {@code stableIdentity}、{@code canaryIdentity} 的证书。 */
    private void tlsInstances(String stableIdentity, String canaryIdentity) throws Exception {
        stable = tlsServer(stableIdentity);
        canary = tlsServer(canaryIdentity);
    }

    private MockWebServer tlsServer(String identity) throws Exception {
        return tlsServer(identity, 200, 4);
    }

    /** 出示 {@code identity} 的证书，依次回 {@code count} 个状态码为 {@code status} 的应答。 */
    private MockWebServer tlsServer(String identity, int status, int count) throws Exception {
        FakeIdentitySource source = new FakeIdentitySource(PKI, identity);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{source.keyManager()}, new TrustManager[]{source.trustManager()}, null);
        MockWebServer server = new MockWebServer();
        server.useHttps(context.getSocketFactory());
        server.requestClientAuth();
        for (int i = 0; i < count; i++) {
            server.enqueue(new MockResponse.Builder().code(status).body(status == 200 ? "ok" : "").build());
        }
        server.start(InetAddress.getLoopbackAddress(), 0);
        servers.add(server);
        return server;
    }

    private MockWebServer plainServer() throws Exception {
        MockWebServer server = new MockWebServer();
        enqueue(server);
        server.start(InetAddress.getLoopbackAddress(), 0);
        servers.add(server);
        return server;
    }

    private static void enqueue(MockWebServer server) {
        for (int i = 0; i < 4; i++) {
            server.enqueue(new MockResponse.Builder().code(200).body("ok").build());
        }
    }

    private static int webGet(ApplicationContext context, String service) {
        Integer status = context.getBean(FleetInternalHttp.class).webClient(service).build().get().uri("/probe")
                .retrieve().toBodilessEntity().map(response -> response.getStatusCode().value()).block(Duration.ofSeconds(10));
        return status == null ? -1 : status;
    }

    private static int restGet(ApplicationContext context, String service) {
        return context.getBean(FleetInternalHttp.class).restClient(service).build().get().uri("/probe")
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    /** 以灰度请求的身份调用。 */
    private static <T> T withCanary(java.util.function.Supplier<T> action) {
        return CanaryContext.callWith(CanaryTestPolicies.MARKED, action);
    }

    private static void assertSignedForAiAgent(RecordedRequest request) {
        CanaryGrant grant = CanaryGrant.verify(request.getHeaders().get(CanaryGrant.HEADER), CanaryTestPolicies.KEY, Instant.now());
        assertThat(grant).as("凭据有效").isNotNull();
        assertThat(grant.service()).isEqualTo("ai-agent");
        assertThat(grant.tag()).isEqualTo(CanaryTestPolicies.TAG);
    }

    private double serverMismatches(String route) {
        return decisions(route, "server_mismatch");
    }

    private double decisions(String route, String reason) {
        Counter counter = registry.find("fleet.http.identity.decisions").tags("side", "client", "route", route,
                "result", "rejected", "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
