package com.kellen.security.oauth2;

import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import com.nimbusds.jose.util.JSONObjectUtils;
import jakarta.servlet.Filter;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 取 Keycloak 元数据和公钥的超时（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）：连接 2 秒、读 5 秒，读超时是整次请求的时限。
 * Keycloak 卡住时，带令牌的请求按现有的“取不到”处理回 401，不再等库缺省的 30 秒；Keycloak 恢复后不用重启。
 *
 * <p>MockWebServer 扮 Keycloak，读超时调成 300 毫秒；令牌由 {@link FakeIssuer} 签（它给出的公钥集原样由 MockWebServer 返回）。解码器第一次
 * 成功以后会记住元数据和公钥，所以每条用例一个新上下文。</p>
 */
@SpringBootTest(
        classes = FleetResourceServerTest.TestApplication.class,
        properties = {
                "spring.security.oauth2.resourceserver.jwt.jws-algorithms=RS256",
                "spring.security.oauth2.resourceserver.jwt.audiences=github-api",
                "fleet.security.oauth2.context-cache-ttl=0s",
                "fleet.security.oauth2.jwk-set.read-timeout=300ms"
        }
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class FleetResourceServerKeyTimeoutTest {

    private static final String METADATA_PATH = FakeIssuer.REALM_PATH + "/.well-known/openid-configuration";

    private static final String KEYS_PATH = FakeIssuer.REALM_PATH + "/protocol/openid-connect/certs";

    private static final FakeIssuer SIGNER = FakeIssuer.start();

    private static final String KEY_SET = keySetOf(SIGNER);

    private static final AtomicReference<Keycloak> KEYCLOAK_STATE = new AtomicReference<>(Keycloak.ANSWERS);

    private static final List<String> REQUESTED = new CopyOnWriteArrayList<>();

    private static final MockWebServer KEYCLOAK = keycloak();

    private static final String ISSUER = "http://127.0.0.1:" + KEYCLOAK.getPort() + FakeIssuer.REALM_PATH;

    @DynamicPropertySource
    static void issuer(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
    }

    @AfterAll
    static void stopKeycloak() {
        KEYCLOAK.close();
        SIGNER.close();
    }

    @Autowired
    private WebApplicationContext context;

    @Autowired
    @Qualifier("springSecurityFilterChain")
    private Filter springSecurityFilterChain;

    @Autowired
    private StubSecurityContextRpcService provider;

    private MockMvc mockMvc;

    private String token;

    /**
     * 先走一遍放行的健康检查，再用 JDK HTTP 客户端访问一次扮 Keycloak 的服务（不碰元数据和公钥），免得第一次加载类的时间算进用例的 1 秒里。
     */
    @BeforeEach
    void setUp() throws Exception {
        KEYCLOAK_STATE.set(Keycloak.ANSWERS);
        REQUESTED.clear();
        provider.reset();
        provider.enabledUser("u1", "t1", "d1", List.of("a:b"));
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        try (HttpClient warmUp = HttpClient.newHttpClient()) {
            warmUp.send(HttpRequest.newBuilder(URI.create(ISSUER + "/warm-up")).build(), HttpResponse.BodyHandlers.discarding());
        }
        REQUESTED.clear();
        token = SIGNER.token(claims -> claims.issuer(ISSUER).claim("user_id", "u1"));
    }

    @Test
    void stuckKeysAnswer401Quickly() throws Exception {
        KEYCLOAK_STATE.set(Keycloak.KEYS_STUCK);
        assertRejectedAfterTheReadTimeout();
        assertThat(REQUESTED).containsExactly(METADATA_PATH, KEYS_PATH);
    }

    @Test
    void stuckMetadataAnswers401Quickly() throws Exception {
        KEYCLOAK_STATE.set(Keycloak.METADATA_STUCK);
        assertRejectedAfterTheReadTimeout();
        assertThat(REQUESTED).containsExactly(METADATA_PATH);
    }

    /**
     * 公钥接口每 50 毫秒只给 1 个字节：每次读都不超时，但整次请求到 300 毫秒就断开，不会被拖上几十秒。
     */
    @Test
    void aTricklingKeySetIsCutAtTheReadTimeout() throws Exception {
        KEYCLOAK_STATE.set(Keycloak.KEYS_TRICKLE);
        assertRejectedAfterTheReadTimeout();
        assertThat(REQUESTED).containsExactly(METADATA_PATH, KEYS_PATH);
    }

    @Test
    void itRecoversByItself() throws Exception {
        KEYCLOAK_STATE.set(Keycloak.METADATA_STUCK);
        assertRejectedAfterTheReadTimeout();
        KEYCLOAK_STATE.set(Keycloak.KEYS_STUCK);
        assertRejectedAfterTheReadTimeout();

        KEYCLOAK_STATE.set(Keycloak.ANSWERS);
        mockMvc.perform(get("/api/probe").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value("u1"));
        assertThat(provider.calls()).hasSize(1);
    }

    private void assertRejectedAfterTheReadTimeout() throws Exception {
        long started = System.nanoTime();
        mockMvc.perform(get("/api/probe").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("A0220"));
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        assertThat(took).as("等满读超时（300 毫秒）就回 401").isBetween(Duration.ofMillis(250), Duration.ofSeconds(1));
        assertThat(provider.calls()).isEmpty();
    }

    /** Keycloak 的几种状态：都正常、元数据接口不回响应头、公钥接口只发响应头就停住、公钥接口细水长流。 */
    private enum Keycloak {
        ANSWERS, METADATA_STUCK, KEYS_STUCK, KEYS_TRICKLE
    }

    private static MockWebServer keycloak() {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getUrl().encodedPath();
                REQUESTED.add(path);
                Keycloak state = KEYCLOAK_STATE.get();
                if (path.equals(METADATA_PATH)) {
                    MockResponse.Builder metadata = json(metadata());
                    return state == Keycloak.METADATA_STUCK ? metadata.onResponseStart(SocketEffect.Stall.INSTANCE).build()
                            : metadata.build();
                }
                if (path.equals(KEYS_PATH)) {
                    MockResponse.Builder keys = json(KEY_SET);
                    return switch (state) {
                        case KEYS_STUCK -> keys.onResponseBody(SocketEffect.Stall.INSTANCE).build();
                        case KEYS_TRICKLE -> keys.throttleBody(1, 50, TimeUnit.MILLISECONDS).build();
                        default -> keys.build();
                    };
                }
                return new MockResponse.Builder().code(404).build();
            }
        });
        try {
            server.start(InetAddress.getByName("127.0.0.1"), 0);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return server;
    }

    private static MockResponse.Builder json(String body) {
        return new MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(body);
    }

    private static String metadata() {
        return JSONObjectUtils.toJSONString(Map.of("issuer", ISSUER, "jwks_uri", "http://127.0.0.1:" + KEYCLOAK.getPort() + KEYS_PATH));
    }

    private static String keySetOf(FakeIssuer issuer) {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(issuer.issuer() + "/protocol/openid-connect/certs")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
