package com.kellen.utils.exception;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.config.web.ReqConfig;
import com.kellen.observability.fleet.autoconfigure.FleetObservabilityAutoConfiguration;
import com.kellen.observability.fleet.autoconfigure.FleetServletAutoConfiguration;
import com.kellen.security.http.servlet.FleetSecurityHeadersAutoConfiguration;
import com.kellen.security.oauth2.FleetResourceServerAutoConfiguration;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import com.kellen.traffic.CanaryAutoConfiguration;
import com.kellen.utils.context.TenantContextHolder;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.error.ErrorPage;
import org.springframework.boot.web.error.ErrorPageRegistrar;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DeferredImportSelector;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientException;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 响应已经开始输出以后才出错：不能当成处理完了，调用方要看得出没收全；对方自己断开的，不记告警。
 * 真实 Tomcat、HTTP、MVC、资源服务器链与访问日志，连接也是真的断开。
 */
@SpringBootTest(classes = CommittedResponseHttpTest.Config.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // 只绑回环地址：通配地址在 macOS 上能与别的进程只在 127.0.0.1 上的监听共用端口号，请求会进那个进程（见 TESTING_SPEC）
        properties = {"server.address=127.0.0.1",
                "spring.config.name=committed-response-isolated", "tenant.enabled=true", "tenant.ignore-without-tenant=false",
                "fleet.observability.enabled=true", "server.compression.enabled=true",
                "spring.security.oauth2.resourceserver.jwt.audiences=github-api",
                "fleet.security.oauth2.context-cache-ttl=0s"})
class CommittedResponseHttpTest {

    private static final String LATE_FAILURE = "synthetic late failure";
    private static final String FAILURE = CommittedResponseHttpTest.class.getName();
    /** 比两头的缓冲区加起来大得多，对方不收就写不完。 */
    private static final int LARGE = 32 * 1024 * 1024;

    static final FakeIssuer KEYCLOAK = FakeIssuer.start();

    /** 每个请求在服务端怎么结束的：空是处理完了，有值是没人收拾、交给容器的异常。 */
    private static final BlockingQueue<Optional<Exception>> OUTCOMES = new LinkedBlockingQueue<>();
    private static volatile String tenantLeftBehind;
    private static volatile CompletableFuture<Void> clientLeft;

    @DynamicPropertySource
    static void issuer(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", KEYCLOAK::issuer);
    }

    @AfterAll
    static void stopKeycloak() throws Exception {
        KEYCLOAK.close();
    }

    private final ListAppender<ILoggingEvent> log = new ListAppender<>();

    @LocalServerPort
    private int port;

    @Autowired
    private StubSecurityContextRpcService provider;

    @BeforeEach
    void watchTheLog() {
        provider.reset();
        provider.linkedUser("user-1", "subject-1", List.of());
        OUTCOMES.clear();
        tenantLeftBehind = null;
        clientLeft = new CompletableFuture<>();
        log.start();
        rootLogger().addAppender(log);
    }

    @AfterEach
    void stopWatching() {
        rootLogger().detachAppender(log);
    }

    /** 各种业务异常、上游断开的（报错与对方断开一样，对方却还在等）、结果转成 JSON 转到一半失败的，都一样。 */
    @ParameterizedTest
    @ValueSource(strings = {"unknown", "argument", "user", "business", "rpc", "upstream", "serialization"})
    void aFailureAfterTheResponseStartedBreaksTheConnection(String kind) throws Exception {
        assertCutShort(receive("/fixture/started/" + kind));
        assertThat(outcome()).as("交给容器的异常").isPresent();
        assertThat(logged(Level.ERROR)).as("同一个错误只记一条，带上原来的异常").singleElement().asString()
                .contains("响应写到一半失败", LATE_FAILURE);
        assertThat(logged(Level.WARN)).isEmpty();
        assertThat(tenantLeftBehind).as("线程上留下的租户").isNull();
    }

    /** SQL 报错原文可能带表名与数据值，不进日志，包过一层的也一样；状态码与出错的位置要留着，不然没法查。 */
    @ParameterizedTest
    @ValueSource(strings = {"sql", "wrapped-sql"})
    void aSqlFailureLeavesOnlyItsStateInTheLog(String kind) throws Exception {
        assertCutShort(receive("/fixture/started/" + kind));
        assertThat(outcome()).isPresent();
        assertThat(logged(Level.ERROR)).singleElement().asString()
                .contains("响应写到一半失败", "23505", "FixtureController.started").doesNotContain(LATE_FAILURE);
    }

    /** 没有权限的仍由 Spring Security 认出来；它也改不了已经发出去的响应，同样要断开。 */
    @Test
    void aDenialAfterTheResponseStartedBreaksTheConnectionToo() throws Exception {
        assertCutShort(receive("/fixture/started/denied"));
        assertThat(outcome()).hasValueSatisfying(failure ->
                assertThat(failure).hasRootCauseInstanceOf(AccessDeniedException.class).hasMessageContaining("Spring Security"));
    }

    /** 流式的在别的线程上出错，容器再派发一次才走到异常处理；接进来的另一个接口写到一半失败，也隔着一次派发。结局一样，容器会多记一次。 */
    @ParameterizedTest
    @ValueSource(strings = {"stream", "include"})
    void aFailureInAnotherDispatchBreaksTheConnectionToo(String kind) throws Exception {
        assertCutShort(receive("/fixture/started/" + kind));
        assertThat(outcome()).isPresent();
        assertThat(logged(Level.ERROR)).isNotEmpty().allSatisfy(line -> assertThat(line).contains(LATE_FAILURE));
    }

    /** 错误页自己写到一半又失败的，容器还没有记过，不能不声不响地照常收尾。 */
    @Test
    void anErrorPageThatFailsMidwayIsReportedToo() throws Exception {
        assertThat(receive("/fixture/locked")).startsWith("HTTP/1.1 423").doesNotEndWith("\r\n0\r\n\r\n");
        assertThat(logged(Level.ERROR)).isNotEmpty().allSatisfy(line -> assertThat(line).contains(LATE_FAILURE));
    }

    /** 真正的调用方都要报错，不能把少了几项、却合法的 JSON 当成结果；访问日志也要记成失败。 */
    @Test
    void clientsReportTheFailure() throws Exception {
        var request = HttpRequest.newBuilder(uri("/fixture/started/serialization")).header("Authorization", bearer()).build();
        assertThatThrownBy(() -> HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);
        assertThat(outcome()).isPresent();

        var webClient = WebClient.builder().clientConnector(new ReactorClientHttpConnector()).build();
        assertThatThrownBy(() -> webClient.get().uri(uri("/fixture/started/serialization")).header("Authorization", bearer())
                .retrieve().bodyToMono(String.class).block())
                .isInstanceOf(WebClientException.class).hasRootCauseInstanceOf(IOException.class);
        assertThat(outcome()).isPresent();

        assertThat(accessLog("outcome")).containsExactly("failure", "failure");
    }

    /** 压缩时最后还有校验尾，同样不能补上。 */
    @Test
    void aCompressedResponseIsCutShortToo() throws Exception {
        String received = receive("/fixture/started/serialization", "Accept-Encoding: gzip");
        assertThat(received).startsWith("HTTP/1.1 200").containsIgnoringCase("\r\nContent-Encoding: gzip\r\n").doesNotEndWith("\r\n0\r\n\r\n");
        assertThat(outcome()).isPresent();
    }

    /** 还没开始输出时照旧回统一报文。上游断开的报错与对方断开一样，这时对方还在等。 */
    @Test
    void aFailureBeforeTheResponseStartedIsStillAnswered() throws Exception {
        var request = HttpRequest.newBuilder(uri("/fixture/upstream")).header("Authorization", bearer()).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).contains("\"success\":false", "\"code\":\"B0001\"");
        assertThat(outcome()).isEmpty();
    }

    /** 整段字节、大 JSON、静态文件、流式输出，对方都可能收到一半就断开（抓指标超时、关掉页面），这不是错误。 */
    @ParameterizedTest
    @ValueSource(strings = {"bytes", "json", "again", "file", "stream"})
    void aClientThatLeftLeavesNoWarning(String kind) throws Exception {
        try (var socket = request("/fixture/large/" + kind)) {
            assertThat(new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII)).isEqualTo("HTTP/1.1 200");
            socket.setSoLinger(true, 0); // 关闭时直接发 RST，服务端正在等的那次写会失败
        }
        clientLeft.complete(null);
        assertThat(outcome()).isEmpty();
        assertThat(logged(Level.WARN)).isEmpty();
        assertThat(logged(Level.ERROR)).isEmpty();
    }

    /** 前一段已经发出去，没有结尾那个长度为 0 的分块，也没有接上第二份报文。Tomcat 断开之前会接上它的错误页，里面不带异常原文。 */
    private static void assertCutShort(String received) {
        assertThat(received).startsWith("HTTP/1.1 200").containsPattern("\r\n\r\n[0-9a-f]+\r\n(\\{|data:first)")
                .doesNotEndWith("\r\n0\r\n\r\n").doesNotContain(LATE_FAILURE, "\"success\"");
    }

    private String receive(String path, String... headers) throws IOException {
        try (var socket = request(path, headers)) {
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private Socket request(String path, String... headers) throws IOException {
        var socket = new Socket();
        socket.setReceiveBufferSize(4096); // 收得少，服务端那一大段写不完
        socket.setSoTimeout(20_000);
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        var lines = new StringBuilder("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nAuthorization: " + bearer() + "\r\n");
        for (String header : headers) {
            lines.append(header).append("\r\n");
        }
        socket.getOutputStream().write(lines.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String bearer() {
        return "Bearer " + KEYCLOAK.token(claims -> claims.subject("subject-1").claim("user_id", "user-1"));
    }

    /** 等服务端处理完，返回交给容器的异常。有总时限的等待，不靠睡眠。 */
    private static Optional<Exception> outcome() throws InterruptedException {
        var outcome = OUTCOMES.poll(20, TimeUnit.SECONDS);
        assertThat(outcome).as("20 秒内服务端没有处理完").isNotNull();
        return outcome;
    }

    /** 这一级的日志，带上堆栈。 */
    private List<String> logged(Level level) {
        return events().stream().filter(event -> event.getLevel() == level)
                .map(event -> event.getLoggerName() + "：" + event.getFormattedMessage() + "\n"
                        + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy())))
                .toList();
    }

    private List<Object> accessLog(String field) {
        return events().stream().filter(event -> event.getLoggerName().equals("com.kellen.observability.fleet.events"))
                .flatMap(event -> event.getKeyValuePairs().stream()).filter(pair -> pair.key.equals(field)).map(pair -> pair.value).toList();
    }

    private List<ILoggingEvent> events() {
        synchronized (log) { // 与 doAppend 用同一把锁
            return List.copyOf(log.list);
        }
    }

    private static Logger rootLogger() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }

    @RestController
    static class FixtureController {

        /** 先发一段，再出错。 */
        @GetMapping("/fixture/started/{kind}")
        void started(@PathVariable("kind") String kind, HttpServletResponse response) throws Exception {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getOutputStream().write('{');
            response.flushBuffer();
            throw switch (kind) {
                case "argument" -> new IllegalArgumentException(LATE_FAILURE);
                case "user" -> new UserException(LATE_FAILURE);
                case "business" -> new BusinessException(LATE_FAILURE);
                case "rpc" -> new RpcException(LATE_FAILURE);
                case "sql" -> new SQLException(LATE_FAILURE, "23505");
                case "wrapped-sql" -> new DuplicateKeyException(LATE_FAILURE, new SQLException(LATE_FAILURE, "23505"));
                case "denied" -> new AccessDeniedException(LATE_FAILURE);
                case "upstream" -> new IOException(LATE_FAILURE + ": Connection reset by peer");
                default -> new IllegalStateException(LATE_FAILURE);
            };
        }

        /** 前一项比缓冲区大，已经发出去；后一项取值时才失败。 */
        @GetMapping("/fixture/started/serialization")
        HalfWritten serialization() {
            return new HalfWritten();
        }

        @GetMapping(path = "/fixture/started/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        Flux<String> failingStream() {
            return Flux.just("first").concatWith(Flux.error(new IllegalStateException(LATE_FAILURE)));
        }

        /** 把另一个接口的结果接进来，那一个写到一半失败。 */
        @GetMapping("/fixture/started/include")
        void include(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
            request.getRequestDispatcher("/fixture/started/unknown").include(request, response);
        }

        @GetMapping("/fixture/locked")
        void locked(HttpServletResponse response) throws IOException {
            response.sendError(HttpStatus.LOCKED.value());
        }

        @GetMapping("/fixture/upstream")
        String upstream() throws IOException {
            throw new IOException("Connection reset by peer");
        }

        /** 与抓指标的接口一样，把整段字节交给消息转换器写。 */
        @GetMapping("/fixture/large/bytes")
        ResponseEntity<byte[]> largeBytes() {
            return ResponseEntity.ok().header("Content-Type", "application/openmetrics-text").body(new byte[LARGE]);
        }

        @GetMapping("/fixture/large/json")
        Map<String, String> largeJson() {
            return Map.of("text", "x".repeat(LARGE));
        }

        /** 第一次写失败没人理会，接着写：这时 Spring 只说响应不能再用了，里面没有 Tomcat 的异常。 */
        @GetMapping("/fixture/large/again")
        void again(HttpServletResponse response) throws IOException {
            try {
                response.getOutputStream().write(new byte[LARGE]);
            } catch (IOException ignored) {
                response.getOutputStream().write('x');
            }
        }

        /** 先发一段，接口线程就返回了；对方断开以后才在别的线程上接着发，没有尽头，写失败了才停。 */
        @GetMapping(path = "/fixture/large/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        Flux<String> endlessStream() {
            return Flux.just("first").concatWith(Mono.fromFuture(clientLeft)
                    .thenMany(Flux.generate(sink -> sink.next("x".repeat(1024 * 1024)))));
        }
    }

    public static class HalfWritten {
        public String getFirst() {
            return "x".repeat(64 * 1024);
        }

        public String getSecond() {
            throw new IllegalStateException(LATE_FAILURE);
        }
    }

    @RestControllerAdvice
    static class GlobalExceptionHandler extends ApiExceptionHandler {
    }

    /** 从登记清单里取，不点名类：清单里少一行，服务里就不会自动装上，这里也要能发现。 */
    static class RegisteredAutoConfigurations implements DeferredImportSelector {
        @Override
        public String[] selectImports(AnnotationMetadata metadata) {
            return ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates().stream()
                    .filter(name -> name.startsWith("com.kellen.utils.exception.")).toArray(String[]::new);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import({ReqConfig.class, FixtureController.class, GlobalExceptionHandler.class, RegisteredAutoConfigurations.class})
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, PropertyPlaceholderAutoConfiguration.class,
            ConfigurationPropertiesAutoConfiguration.class, JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
            SecurityFilterAutoConfiguration.class, DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class, TaskExecutionAutoConfiguration.class, CanaryAutoConfiguration.class,
            FleetResourceServerAutoConfiguration.class, OAuth2ResourceServerAutoConfiguration.class,
            OAuth2ResourceServerWebSecurityAutoConfiguration.class, SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
            FleetSecurityHeadersAutoConfiguration.class, FleetObservabilityAutoConfiguration.class, FleetServletAutoConfiguration.class})
    static class Config {

        @Bean
        StubSecurityContextRpcService securityContextRpcService() {
            return new StubSecurityContextRpcService();
        }

        /** 静态文件不经控制器方法，写失败时抛的是 Tomcat 自己的异常。 */
        @Bean("/fixture/large/file")
        ResourceHttpRequestHandler file() {
            var handler = new ResourceHttpRequestHandler() {
                @Override
                protected Resource getResource(HttpServletRequest request) {
                    return new ByteArrayResource(new byte[LARGE]);
                }
            };
            handler.setUseLastModified(false);
            return handler;
        }

        /** 423 的错误页自己也会写到一半失败。 */
        @Bean
        ErrorPageRegistrar brokenErrorPage() {
            return registry -> registry.addErrorPages(new ErrorPage(HttpStatus.LOCKED, "/fixture/started/unknown"));
        }

        /** 排在最外面看请求怎么结束，这时 Spring 该记的日志都已经记完。 */
        @Bean
        FilterRegistrationBean<Filter> outcomes() {
            var registration = new FilterRegistrationBean<Filter>(CommittedResponseHttpTest::watch);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC);
            registration.setAsyncSupported(true);
            return registration;
        }
    }

    /** 流式的要等容器说处理完了才算，中间再派发一次时抛出来的也算在里面。 */
    private static void watch(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        Exception failure = null;
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException exception) {
            failure = exception;
            throw exception;
        } finally {
            request.setAttribute(FAILURE, failure);
            if (TenantContextHolder.getTenantId() != null) {
                tenantLeftBehind = TenantContextHolder.getTenantId();
            }
            if (request.getDispatcherType() == DispatcherType.REQUEST) {
                if (request.isAsyncStarted()) {
                    request.getAsyncContext().addListener(new AsyncListener() {
                        @Override public void onComplete(AsyncEvent event) { OUTCOMES.add(Optional.ofNullable((Exception) request.getAttribute(FAILURE))); }
                        @Override public void onTimeout(AsyncEvent event) { }
                        @Override public void onError(AsyncEvent event) { }
                        @Override public void onStartAsync(AsyncEvent event) { }
                    });
                } else {
                    OUTCOMES.add(Optional.ofNullable(failure));
                }
            }
        }
    }
}
