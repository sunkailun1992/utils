package com.kellen.http.internal;

import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.discovery.composite.CompositeDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.composite.reactive.ReactiveCompositeDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.simple.SimpleDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.discovery.simple.reactive.SimpleReactiveDiscoveryClientAutoConfiguration;
import org.springframework.cloud.client.loadbalancer.reactive.ReactorLoadBalancerClientAutoConfiguration;
import org.springframework.cloud.loadbalancer.config.BlockingLoadBalancerClientAutoConfiguration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内部 HTTP 的熔断、并发上限和各段超时（服务间熔断设计稿“内部 HTTP”）：只看到响应头为止，没按时收到响应头、429/502/503/504 算目标的失败，
 * 500 等其余状态码算对方答了；选不到实例、连接池排队超时、取令牌慢、调用方取消都不计。自己这边拒绝时按 I/O 失败抛出。
 *
 * <p>明文 MockWebServer 按路径回应（{@code /stuck} 不回响应头，{@code /status/<码>} 回该状态码，其余回 200）；流式用例用 reactor-netty 的
 * HttpServer：发两段后停住。超时都调短：等响应头 200 毫秒、正文间隔 300 毫秒、读 300 毫秒、连接池 2 条、排队 100 毫秒；熔断打开 1 秒。
 * 个别用例为了不和别的超时抢先后，另把某一段调长，写在用例里。熔断用本类自己的 {@link FleetResilience}，指标记在本类的注册表里。</p>
 */
class FleetInternalHttpResilienceTest {

    private static final String SERVICE = "ai-agent";

    private static final String STABLE = "stable";

    private static final String REGISTRATION = "github-ai-agent";

    private static final Duration OPEN_FOR = Duration.ofSeconds(1);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(enforce(50), meters);

    private final List<MockWebServer> servers = new ArrayList<>();

    private final List<Disposable> disposables = new ArrayList<>();

    /**
     * JVM 里第一个 Netty 与 JDK HttpClient 请求要几百毫秒（加载类、起 io_uring 等），会吃掉用例里调短的超时：先用默认超时的客户端
     * 各发一次（没有熔断 Bean，也顺带走一遍不熔断的路径）。
     */
    @BeforeAll
    static void warmUpTheClients() throws IOException {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("http", SecurityMode.OFF);
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200).body("ok").build());
            server.enqueue(new MockResponse.Builder().code(200).body("ok").build());
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            new ApplicationContextRunner().withConfiguration(configurations())
                    .withPropertyValues("spring.application.name=ai", "spring.cloud.loadbalancer.cache.enabled=false",
                            "spring.cloud.discovery.client.simple.instances." + SERVICE + "[0].uri=http://127.0.0.1:" + server.getPort())
                    .run(context -> {
                        FleetInternalHttp http = context.getBean(FleetInternalHttp.class);
                        assertThat(webStatus(http.webClient(SERVICE).build(), "/")).isEqualTo(200);
                        assertThat(restStatus(http.restClient(SERVICE).build(), "/")).isEqualTo(200);
                    });
        } finally {
            SecurityStartupModes.resetForTests();
        }
    }

    @BeforeEach
    void plainHttp() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("http", SecurityMode.OFF);
    }

    @AfterEach
    void stop() {
        // 换成 off 会停用全部熔断器，打开状态的定时转换不会拖到后面的用例里。
        resilience.apply(ResilienceSettings.DISABLED);
        disposables.forEach(Disposable::dispose);
        servers.forEach(MockWebServer::close);
        SecurityStartupModes.resetForTests();
    }

    @Test
    void theDefaultsAreTheDesignValues() {
        new ApplicationContextRunner().withConfiguration(configurations()).withBean(FleetResilience.class, () -> resilience)
                .withPropertyValues("spring.application.name=ai", "spring.cloud.loadbalancer.cache.enabled=false")
                .run(context -> assertThat(context.getBean(FleetInternalHttpProperties.class)).isEqualTo(
                        new FleetInternalHttpProperties(Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(8),
                                Duration.ofSeconds(45), 50, Duration.ofSeconds(1))));
    }

    /**
     * 目标卡住（连接还在、不回响应头）：5 次各等满超时后打开，第 6 次 50 毫秒内就被拒，没有再发出去。两种客户端各来一遍。
     */
    @Test
    void aStuckServerOpensTheBreaker() throws Exception {
        MockWebServer server = server();

        runner(server.getPort()).run(context -> {
            FleetInternalHttp http = context.getBean(FleetInternalHttp.class);
            WebClient web = http.webClient(SERVICE).build();
            for (int i = 0; i < 5; i++) {
                long started = System.nanoTime();
                assertThatThrownBy(() -> webStatus(web, "/stuck")).isInstanceOf(WebClientRequestException.class)
                        .hasCauseInstanceOf(HttpTimeoutException.class);
                assertThat(millisSince(started)).as("WebClient 第 %d 次应等满响应头超时", i + 1).isGreaterThanOrEqualTo(150);
            }
            long started = System.nanoTime();
            assertThatThrownBy(() -> webStatus(web, "/stuck")).hasCauseInstanceOf(CallRejectedIOException.class);
            assertThat(millisSince(started)).isLessThan(50);
            assertThat(server.getRequestCount()).isEqualTo(5);

            startOver();
            RestClient rest = http.restClient(SERVICE).build();
            for (int i = 0; i < 5; i++) {
                long attempt = System.nanoTime();
                assertThatThrownBy(() -> restStatus(rest, "/stuck")).isInstanceOf(ResourceAccessException.class)
                        .hasCauseInstanceOf(HttpTimeoutException.class);
                assertThat(millisSince(attempt)).as("RestClient 第 %d 次应等满读超时", i + 1).isGreaterThanOrEqualTo(250);
            }
            started = System.nanoTime();
            assertThatThrownBy(() -> restStatus(rest, "/stuck")).hasCauseInstanceOf(CallRejectedIOException.class);
            assertThat(millisSince(started)).isLessThan(50);
            assertThat(server.getRequestCount()).isEqualTo(10);
        });
    }

    @Test
    void unavailableCountsButInternalErrorDoesNot() throws Exception {
        MockWebServer server = server();

        runner(server.getPort()).run(context -> {
            FleetInternalHttp http = context.getBean(FleetInternalHttp.class);
            WebClient web = http.webClient(SERVICE).build();
            RestClient rest = http.restClient(SERVICE).build();
            List<Map.Entry<String, Function<String, Integer>>> clients = List.of(
                    Map.entry("WebClient", path -> webStatus(web, path)), Map.entry("RestClient", path -> restStatus(rest, path)));
            for (int status : new int[]{429, 502, 503, 504}) {
                clients.forEach(client -> {
                    startOver();
                    double opened = transitions("open");
                    for (int i = 0; i < 5; i++) {
                        assertThat(client.getValue().apply("/status/" + status)).isEqualTo(status);
                    }
                    assertThat(transitions("open")).as("%s 收到 5 次 %d 应打开", client.getKey(), status).isEqualTo(opened + 1);
                });
            }
            for (int status : new int[]{500, 501, 404}) {
                clients.forEach(client -> {
                    startOver();
                    double opened = transitions("open");
                    for (int i = 0; i < 20; i++) {
                        assertThat(client.getValue().apply("/status/" + status)).isEqualTo(status);
                    }
                    assertThat(transitions("open")).as("%s 收到 20 次 %d 不该打开", client.getKey(), status).isEqualTo(opened);
                    assertThat(calls("successful")).isEqualTo(20);
                });
            }
        });
    }

    @Test
    void rejectionsLookLikeIoFailures() throws Exception {
        MockWebServer server = server();

        runner(server.getPort()).run(context -> {
            FleetInternalHttp http = context.getBean(FleetInternalHttp.class);
            WebClient web = http.webClient(SERVICE).build();
            for (int i = 0; i < 5; i++) {
                assertThat(webStatus(web, "/status/503")).isEqualTo(503);
            }

            assertThatThrownBy(() -> webStatus(web, "/ok")).isInstanceOf(WebClientRequestException.class)
                    .hasCauseInstanceOf(CallRejectedIOException.class)
                    .rootCause().isInstanceOfSatisfying(CallRejectedException.class,
                            rejected -> assertThat(rejected.reason()).isEqualTo(CallRejectedException.Reason.BREAKER));
            assertThatThrownBy(() -> restStatus(http.restClient(SERVICE).build(), "/ok"))
                    .isInstanceOf(ResourceAccessException.class).hasCauseInstanceOf(CallRejectedIOException.class);
            assertThat(server.getRequestCount()).as("被拒的请求没有发出去").isEqualTo(5);
        });
    }

    @Test
    void aMissingInstanceIsNotCounted() {
        runner().run(context -> {
            FleetInternalHttp http = context.getBean(FleetInternalHttp.class);
            WebClient web = http.webClient(SERVICE).build();
            RestClient rest = http.restClient(SERVICE).build();
            for (int i = 0; i < 10; i++) {
                assertThat(webStatus(web, "/ok")).as("负载均衡选不到实例回 503，不经过熔断").isEqualTo(503);
                assertThatThrownBy(() -> restStatus(rest, "/ok")).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("No instances available");
            }
            assertThat(meters.find("resilience4j.circuitbreaker.calls").tag("target", SERVICE).meters()).isEmpty();
            assertThat(transitions("open")).isZero();
        });
    }

    /**
     * Review Focus 2：试探请求还没等到响应头，调用方就取消了（用户关掉页面）。名额要还回去，下一个请求接着试探，熔断不会卡在试探状态。
     * 等响应头调成 5 秒：取消一定在超时之前。
     */
    @Test
    void aCancelledProbeIsGivenBack() throws Exception {
        MockWebServer server = server();

        runner(server.getPort()).withPropertyValues("fleet.http.internal.response-header-timeout=5s").run(context -> {
            WebClient web = context.getBean(FleetInternalHttp.class).webClient(SERVICE).build();
            for (int i = 0; i < 5; i++) {
                assertThat(webStatus(web, "/status/503")).isEqualTo(503);
            }
            assertThat(transitions("open")).isEqualTo(1);
            awaitUntil(() -> transitions("half_open") == 1, OPEN_FOR.plusSeconds(4));

            int sent = server.getRequestCount();
            Disposable probe = web.get().uri("/stuck").retrieve().toBodilessEntity().subscribe(ignored -> {
            }, ignored -> {
            });
            awaitUntil(() -> server.getRequestCount() == sent + 1, Duration.ofSeconds(5));
            probe.dispose();

            assertThat(webStatus(web, "/ok")).as("取消的试探把名额还回来，下一个请求接着试探").isEqualTo(200);
            assertThat(transitions("closed")).isEqualTo(1);
        });
    }

    /**
     * 流式应答发了两段后停住：正文间隔一到，流以超时结束。熔断只看到响应头为止，记的是一次成功。
     */
    @Test
    void aStreamThatGoesQuietEnds() {
        DisposableServer upstream = streamingUpstream();

        runner(upstream.port()).run(context -> {
            WebClient web = context.getBean(FleetInternalHttp.class).webClient(SERVICE).build();
            List<String> received = new CopyOnWriteArrayList<>();
            AtomicLong lastChunk = new AtomicLong();
            AtomicLong ended = new AtomicLong();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            web.get().uri("/stream").retrieve().bodyToFlux(String.class)
                    .doOnNext(chunk -> {
                        received.add(chunk);
                        lastChunk.set(System.nanoTime());
                    })
                    .onErrorResume(error -> {
                        ended.set(System.nanoTime());
                        failure.set(error);
                        return Flux.empty();
                    })
                    .blockLast(Duration.ofSeconds(10));

            assertThat(received).containsExactly("a", "b");
            assertThat(failure.get()).isInstanceOf(WebClientRequestException.class).hasCauseInstanceOf(HttpTimeoutException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(ended.get() - lastChunk.get())).isBetween(250L, 5000L);
            assertThat(calls("successful")).isEqualTo(1);
            assertThat(calls("failed")).isZero();
        });
    }

    /**
     * 连接池 2 条都被流占着：第 3 个请求排队 100 毫秒左右就被拒，不计入熔断。等响应头调成 2 秒、正文间隔调成 10 秒：排队超时一定先到，
     * 占着的两条流也不会先结束。
     */
    @Test
    void aBusyPoolRejectsAfterTheAcquireTimeout() {
        DisposableServer upstream = streamingUpstream();

        runner(upstream.port()).withPropertyValues("fleet.http.internal.response-header-timeout=2s",
                "fleet.http.internal.body-gap-timeout=10s").run(context -> {
            WebClient web = context.getBean(FleetInternalHttp.class).webClient(SERVICE).build();
            CountDownLatch streaming = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                disposables.add(web.get().uri("/stream").retrieve().bodyToFlux(String.class).filter("a"::equals)
                        .subscribe(chunk -> streaming.countDown(), ignored -> {
                        }));
            }
            assertThat(streaming.await(5, TimeUnit.SECONDS)).as("两条流都已收到第一段").isTrue();

            long started = System.nanoTime();
            assertThatThrownBy(() -> webStatus(web, "/ok")).isInstanceOf(WebClientRequestException.class)
                    .satisfies(rejected -> assertThat(rootCause(rejected).getClass().getName())
                            .endsWith(".PoolAcquireTimeoutException"));
            assertThat(millisSince(started)).isBetween(90L, 1000L);
            assertThat(calls("failed")).isZero();
            assertThat(calls("successful")).as("两条流在收到响应头时各记一次成功").isEqualTo(2);
        });
    }

    /**
     * 阻塞式客户端的并发名额从过熔断前一直占到应答关掉：上限 1 时，第一个应答没关，第二个被拒；关掉后成功。
     */
    @Test
    void blockingCallsHoldTheirSlotUntilTheBodyIsClosed() throws Exception {
        resilience.apply(enforce(1));
        MockWebServer server = server();

        runner(server.getPort()).run(context -> {
            RestClient rest = context.getBean(FleetInternalHttp.class).restClient(SERVICE).build();
            ClientHttpResponse held = rest.get().uri("/ok").exchange((request, response) -> response, false);

            assertThatThrownBy(() -> restStatus(rest, "/ok")).isInstanceOf(ResourceAccessException.class)
                    .hasCauseInstanceOf(CallRejectedIOException.class)
                    .rootCause().isInstanceOfSatisfying(CallRejectedException.class,
                            rejected -> assertThat(rejected.reason()).isEqualTo(CallRejectedException.Reason.CALLER_LIMIT));
            held.close();

            assertThat(restStatus(rest, "/ok")).isEqualTo(200);
            assertThat(server.getRequestCount()).isEqualTo(2);
        });
    }

    /**
     * 取访问令牌卡住（比等响应头的超时还久）5 次：令牌过滤器在熔断外面，目标服务的熔断一次也没经过，不记；令牌恢复后照常调用。
     */
    @Test
    void aSlowTokenEndpointIsNotHeldAgainstTheTarget() throws Exception {
        MockWebServer server = server();
        ClientRegistration registration = ClientRegistration.withRegistrationId(REGISTRATION).clientId("github-ai")
                .clientSecret("unused").authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri("http://127.0.0.1:9/token").build();
        AtomicBoolean tokenEndpointStuck = new AtomicBoolean(true);
        OAuth2AuthorizedClientManager manager = request -> {
            if (tokenEndpointStuck.get()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                throw new ClientAuthorizationException(new OAuth2Error("server_error", "取令牌超时", null), REGISTRATION,
                        new ResourceAccessException("取令牌超时", new SocketTimeoutException("Read timed out")));
            }
            Instant now = Instant.now();
            return new OAuth2AuthorizedClient(registration, request.getPrincipal().getName(),
                    new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "token-value", now, now.plusSeconds(300)));
        };
        FleetOAuth2Clients clients = new FleetOAuth2Clients(manager, new InMemoryClientRegistrationRepository(registration));

        runner(server.getPort()).run(context -> {
            WebClient web = context.getBean(FleetInternalHttp.class).webClient(SERVICE)
                    .apply(clients.webClientConfiguration(REGISTRATION)).build();
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> webStatus(web, "/ok")).isInstanceOf(ClientAuthorizationException.class);
            }
            assertThat(server.getRequestCount()).isZero();
            assertThat(meters.find("resilience4j.circuitbreaker.calls").tag("target", SERVICE).meters()).isEmpty();

            tokenEndpointStuck.set(false);
            assertThat(webStatus(web, "/ok")).isEqualTo(200);
            assertThat(server.takeRequest().getHeaders().get(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer token-value");
        });
    }

    private ApplicationContextRunner runner(int port) {
        return runner().withPropertyValues(
                "spring.cloud.discovery.client.simple.instances." + SERVICE + "[0].uri=http://127.0.0.1:" + port);
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withConfiguration(configurations())
                .withBean(FleetResilience.class, () -> resilience)
                .withPropertyValues("spring.application.name=ai", "spring.cloud.loadbalancer.cache.enabled=false",
                        "fleet.http.internal.response-header-timeout=200ms", "fleet.http.internal.body-gap-timeout=300ms",
                        "fleet.http.internal.read-timeout=300ms", "fleet.http.internal.max-connections=2",
                        "fleet.http.internal.acquire-timeout=100ms");
    }

    private static AutoConfigurations configurations() {
        return AutoConfigurations.of(org.springframework.cloud.commons.util.UtilAutoConfiguration.class,
                SimpleDiscoveryClientAutoConfiguration.class, CompositeDiscoveryClientAutoConfiguration.class,
                SimpleReactiveDiscoveryClientAutoConfiguration.class, ReactiveCompositeDiscoveryClientAutoConfiguration.class,
                org.springframework.cloud.client.loadbalancer.LoadBalancerAutoConfiguration.class,
                org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration.class,
                BlockingLoadBalancerClientAutoConfiguration.class, ReactorLoadBalancerClientAutoConfiguration.class,
                FleetInternalHttpAutoConfiguration.class);
    }

    /** 换下全部熔断器，从关闭重新统计。 */
    private void startOver() {
        resilience.apply(ResilienceSettings.DISABLED);
        resilience.apply(enforce(50));
    }

    private static ResilienceSettings enforce(int maxConcurrentCalls) {
        return new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 50f, OPEN_FOR, maxConcurrentCalls), 32, Map.of());
    }

    private MockWebServer server() throws IOException {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getUrl().encodedPath();
                if (path.equals("/stuck")) {
                    return new MockResponse.Builder().onResponseStart(SocketEffect.Stall.INSTANCE).build();
                }
                if (path.startsWith("/status/")) {
                    return new MockResponse.Builder().code(Integer.parseInt(path.substring("/status/".length()))).build();
                }
                return new MockResponse.Builder().code(200).body("ok").build();
            }
        });
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        servers.add(server);
        return server;
    }

    /** {@code /stream} 发两段（{@code a}、{@code b}）后停住，连接一直开着。 */
    private DisposableServer streamingUpstream() {
        DisposableServer upstream = HttpServer.create().host("127.0.0.1").port(0)
                .route(routes -> routes.get("/stream", (request, response) -> response
                        .header("Content-Type", "text/event-stream")
                        .sendString(Flux.just("data: a\n\n", "data: b\n\n").concatWith(Flux.never()))))
                .bindNow(Duration.ofSeconds(5));
        disposables.add(upstream);
        return upstream;
    }

    private static int webStatus(WebClient client, String path) {
        Integer status = client.get().uri(path)
                .exchangeToMono(response -> response.releaseBody().thenReturn(response.statusCode().value()))
                .block(Duration.ofSeconds(10));
        return status == null ? -1 : status;
    }

    private static int restStatus(RestClient client, String path) {
        return client.get().uri(path).exchange((request, response) -> response.getStatusCode().value());
    }

    private double calls(String kind) {
        Timer timer = meters.find("resilience4j.circuitbreaker.calls").tags("target", SERVICE, "lane", STABLE, "kind", kind).timer();
        return timer == null ? 0 : timer.count();
    }

    private double transitions(String state) {
        Counter counter = meters.find("fleet.resilience.transitions").tags("target", SERVICE, "lane", STABLE, "state", state).counter();
        return counter == null ? 0 : counter.count();
    }

    private static long millisSince(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static void awaitUntil(BooleanSupplier condition, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("等待条件成立超时").isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }
}
