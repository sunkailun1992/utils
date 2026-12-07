package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.http.internal.FleetInternalHttpAutoConfiguration;
import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.utils.json.JsonUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.QueueDispatcher;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterEach;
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
import tools.jackson.databind.JsonNode;

import java.net.InetAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * 令牌服务客户端（设计第三期“令牌服务”；草案第 11 版第 11.1、11.4 节，RFC 8693 第 2 节）：表单 POST 到 user 的令牌端点，经内部 HTTP
 * 客户端按原请求的灰度选 user（选不到不回落）；范围由策略表推出，推不出就不发请求；400、401 是令牌服务的明确拒绝，其余失败是暂不可用；
 * 结果按 {@code fleet.txn.token.acquisitions{result}} 计数。用 SimpleDiscoveryClient 登记稳定与灰度两个 user（HTTP 模式 off，明文）。
 */
class HttpTxnTokenServiceClientTest {

    private static final String CANARY_KEY = randomKey();

    private final List<MockWebServer> servers = new ArrayList<>();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private MockWebServer stable;

    private MockWebServer canary;

    @BeforeEach
    void start() throws Exception {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("http", SecurityMode.OFF);
        Metrics.globalRegistry.add(registry);
        stable = server();
        canary = server();
    }

    @AfterEach
    void stop() {
        servers.forEach(MockWebServer::close);
        CanaryContext.clear();
        SecurityStartupModes.resetForTests();
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void sendsTheTokenExchangeFormOfDraft11() throws Exception {
        stable.enqueue(issued("txn-token-value"));

        runner().run(context -> {
            String token = client(context.getBean(FleetInternalHttp.class), "ai")
                    .request(new TxnTokenRequest("subject-access-token", "t1", "2001:db8::7", "https", null));

            assertThat(token).isEqualTo("txn-token-value");
            RecordedRequest recorded = stable.takeRequest(5, TimeUnit.SECONDS);
            assertThat(recorded.getMethod()).isEqualTo("POST");
            assertThat(recorded.getUrl().encodedPath()).isEqualTo(TxnTokens.TOKEN_PATH);
            assertThat(recorded.getHeaders().get("Content-Type")).startsWith("application/x-www-form-urlencoded");
            assertThat(recorded.getHeaders().get("Authorization")).as("访问令牌只在表单里").isNull();
            Map<String, String> form = form(recorded);
            assertThat(form).containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                    .containsEntry("requested_token_type", "urn:ietf:params:oauth:token-type:txn_token")
                    .containsEntry("audience", "github-dev")
                    .containsEntry("scope", "fleet.rpc")
                    .containsEntry("subject_token", "subject-access-token")
                    .containsEntry("subject_token_type", "urn:ietf:params:oauth:token-type:access_token")
                    .containsEntry("client_id", "ai");
            JsonNode details = JsonUtil.getJsonMapper().readTree(form.get("request_details"));
            assertThat(details.size()).isEqualTo(1);
            assertThat(details.get("tenant_id").asString()).isEqualTo("t1");
            JsonNode requestContext = JsonUtil.getJsonMapper().readTree(form.get("request_context"));
            assertThat(requestContext.get("req_ip").asString()).isEqualTo("2001:db8::7");
            assertThat(requestContext.get("authn").asString()).isEqualTo("keycloak");
            assertThat(requestContext.get("transport").asString()).isEqualTo("https");
            assertThat(acquisitions("issued")).isEqualTo(1.0);
        });
    }

    @Test
    void omitsRequestDetailsWhenThereIsNoTenant() throws Exception {
        stable.enqueue(issued("txn-token-value"));

        runner().run(context -> {
            client(context.getBean(FleetInternalHttp.class), "ai")
                    .request(new TxnTokenRequest("subject-access-token", null, null, "https", null));

            Map<String, String> form = form(stable.takeRequest(5, TimeUnit.SECONDS));
            assertThat(form).doesNotContainKey("request_details");
            assertThat(JsonUtil.getJsonMapper().readTree(form.get("request_context")).has("req_ip")).as("没有来源地址就不带").isFalse();
        });
    }

    /** 只调业务上下文接口的服务要 {@code fleet.context}。 */
    @Test
    void theScopeComesFromThePolicy() throws Exception {
        stable.enqueue(issued("txn-token-value"));

        runner().run(context -> {
            client(context.getBean(FleetInternalHttp.class), "mcp").request(request());

            assertThat(form(stable.takeRequest(5, TimeUnit.SECONDS))).containsEntry("scope", "fleet.context")
                    .containsEntry("client_id", "mcp");
        });
    }

    @Test
    void mapsDenialReasonsToContextStatuses() {
        Map<String, Optional<SecurityContextResult.Status>> expected = new LinkedHashMap<>();
        expected.put("user_not_found", Optional.of(SecurityContextResult.Status.USER_NOT_FOUND));
        expected.put("user_disabled", Optional.of(SecurityContextResult.Status.DISABLED));
        expected.put("tenant_denied", Optional.of(SecurityContextResult.Status.TENANT_DENIED));
        expected.put("subject_mismatch", Optional.of(SecurityContextResult.Status.SUBJECT_MISMATCH));
        expected.put("bad_subject_token", Optional.empty());
        expected.forEach((reason, status) -> stable.enqueue(error(400, "invalid_request", reason)));

        runner().run(context -> {
            TxnTokenServiceClient client = client(context.getBean(FleetInternalHttp.class), "ai");
            expected.forEach((reason, status) -> assertThatThrownBy(() -> client.request(request()))
                    .isInstanceOfSatisfying(TxnTokenDeniedException.class, denied -> {
                        assertThat(denied.error()).isEqualTo("invalid_request");
                        assertThat(denied.reason()).isEqualTo(reason);
                        assertThat(denied.status()).isEqualTo(status);
                    }));
            assertThat(acquisitions("denied")).isEqualTo(5.0);
        });
    }

    @Test
    void invalidClientIsAConfigurationError() {
        stable.enqueue(error(401, "invalid_client", null));

        runner().run(context -> assertThatThrownBy(() -> client(context.getBean(FleetInternalHttp.class), "ai").request(request()))
                .isInstanceOfSatisfying(TxnTokenDeniedException.class, denied -> {
                    assertThat(denied.error()).isEqualTo("invalid_client");
                    assertThat(denied.status()).as("配置不一致，不是用户的状态").isEmpty();
                }));
    }

    /** 错误字段不是原因码的样子（可能带了用户数据）：不收进异常，不会进日志。 */
    @Test
    void errorFieldsThatAreNotCodesAreDropped() {
        stable.enqueue(error(400, "invalid request", "user u1 <b>disabled</b>"));

        runner().run(context -> assertThatThrownBy(() -> client(context.getBean(FleetInternalHttp.class), "ai").request(request()))
                .isInstanceOfSatisfying(TxnTokenDeniedException.class, denied -> {
                    assertThat(denied.error()).isNull();
                    assertThat(denied.reason()).isNull();
                    assertThat(denied.getMessage()).doesNotContain("u1").doesNotContain("<b>");
                }));
    }

    @Test
    void serverErrorsAreUnavailable() {
        stable.enqueue(new MockResponse.Builder().code(503).body("{}").build());
        stable.enqueue(new MockResponse.Builder().code(500).body("{}").build());
        stable.enqueue(new MockResponse.Builder().code(403).body("{}").build());

        runner().run(context -> {
            TxnTokenServiceClient client = client(context.getBean(FleetInternalHttp.class), "ai");
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> client.request(request())).isInstanceOf(TxnTokenUnavailableException.class);
            }
            assertThat(acquisitions("unavailable")).isEqualTo(3.0);
            assertThat(acquisitions("denied")).isZero();
        });
    }

    @Test
    void aResponseThatIsNotATxnTokenIsUnavailable() {
        stable.enqueue(response(200, Map.of("access_token", "x", "issued_token_type", TxnTokens.ACCESS_TOKEN_TYPE,
                "token_type", "N_A")));
        stable.enqueue(response(200, Map.of("access_token", "x", "issued_token_type", TxnTokens.TOKEN_TYPE,
                "token_type", "Bearer")));
        stable.enqueue(response(200, Map.of("issued_token_type", TxnTokens.TOKEN_TYPE, "token_type", "N_A")));
        stable.enqueue(new MockResponse.Builder().code(200).body("not json").build());

        runner().run(context -> {
            TxnTokenServiceClient client = client(context.getBean(FleetInternalHttp.class), "ai");
            for (int i = 0; i < 4; i++) {
                assertThatThrownBy(() -> client.request(request())).isInstanceOf(TxnTokenUnavailableException.class);
            }
            assertThat(acquisitions("unavailable")).isEqualTo(4.0);
        });
    }

    /** RFC 6749 第 5.1 节：{@code token_type} 不分大小写。 */
    @Test
    void tokenTypeIsCaseInsensitive() {
        stable.enqueue(response(200, Map.of("access_token", "txn-token-value", "issued_token_type", TxnTokens.TOKEN_TYPE,
                "token_type", "n_a", "expires_in", 300)));

        runner().run(context -> assertThat(client(context.getBean(FleetInternalHttp.class), "ai").request(request()))
                .isEqualTo("txn-token-value"));
    }

    /** user 收下请求却一直不应答（比如签名卡在 OpenBao）：到时限按暂不可用失败，不让请求线程一直等。 */
    @Test
    void aStalledTokenServiceIsUnavailableWithinTheTimeout() {
        stable.enqueue(new MockResponse.Builder().onResponseStart(SocketEffect.Stall.INSTANCE).build());

        runner().run(context -> {
            TxnTokenServiceClient client = client(context.getBean(FleetInternalHttp.class), "ai");

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThatThrownBy(() -> client.request(request()))
                    .isInstanceOf(TxnTokenUnavailableException.class));
            assertThat(acquisitions("unavailable")).isEqualTo(1.0);
        });
    }

    @Test
    void serviceWithoutARequesterScopeNeverCalls() {
        runner().run(context -> {
            assertThatThrownBy(() -> client(context.getBean(FleetInternalHttp.class), "gateway").request(request()))
                    .isInstanceOf(TxnTokenUnavailableException.class);

            assertThat(stable.getRequestCount()).isZero();
            assertThat(canary.getRequestCount()).isZero();
            assertThat(acquisitions("unavailable")).isEqualTo(1.0);
        });
    }

    /** Review Focus 2：按原请求的灰度选 user；那个灰度没有实例时失败，不回落稳定实例。 */
    @Test
    void acquisitionFollowsTheRequestCanaryWithoutFallback() {
        canary.enqueue(issued("canary-txn-token"));

        runner().run(context -> {
            TxnTokenServiceClient client = client(context.getBean(FleetInternalHttp.class), "ai");

            assertThat(client.request(new TxnTokenRequest("subject-access-token", "t1", null, "https",
                    canary("kellen-local")))).isEqualTo("canary-txn-token");
            assertThatThrownBy(() -> client.request(new TxnTokenRequest("subject-access-token", "t1", null, "https",
                    canary("absent")))).isInstanceOf(TxnTokenUnavailableException.class);

            assertThat(canary.getRequestCount()).isEqualTo(1);
            assertThat(stable.getRequestCount()).as("不回落稳定实例").isZero();
            assertThat(CanaryContext.get()).as("不改动调用方线程上的灰度授权").isNull();
        });
    }

    @Test
    void anUnreachableUserIsUnavailable() {
        ApplicationContextRunner runner = runner();
        servers.remove(stable);
        stable.close();

        runner.run(context -> {
            assertThatThrownBy(() -> client(context.getBean(FleetInternalHttp.class), "ai").request(request()))
                    .isInstanceOf(TxnTokenUnavailableException.class);
            assertThat(acquisitions("unavailable")).isEqualTo(1.0);
        });
    }

    /** 自动配置按本服务名（{@code spring.application.name}）与信任域注册客户端；服务自己提供客户端、或没有策略表时不注册。 */
    @Test
    void autoConfigurationRegistersTheClientForThisService() throws Exception {
        stable.enqueue(issued("txn-token-value"));
        TxnTokenServiceClient own = request -> "own";

        runner().withConfiguration(AutoConfigurations.of(FleetTxnTokenAutoConfiguration.class))
                .withBean(RpcAccessPolicy.class, HttpTxnTokenServiceClientTest::policy).run(context -> {
                    assertThat(context.getBean(TxnTokenServiceClient.class).request(request())).isEqualTo("txn-token-value");
                    assertThat(form(stable.takeRequest(5, TimeUnit.SECONDS))).containsEntry("client_id", "ai")
                            .containsEntry("audience", "github-dev");
                });
        runner().withConfiguration(AutoConfigurations.of(FleetTxnTokenAutoConfiguration.class))
                .withBean(RpcAccessPolicy.class, HttpTxnTokenServiceClientTest::policy)
                .withBean(TxnTokenServiceClient.class, () -> own)
                .run(context -> assertThat(context.getBean(TxnTokenServiceClient.class)).isSameAs(own));
        runner().withConfiguration(AutoConfigurations.of(FleetTxnTokenAutoConfiguration.class))
                .run(context -> assertThat(context).doesNotHaveBean(TxnTokenServiceClient.class));
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(org.springframework.cloud.commons.util.UtilAutoConfiguration.class,
                        SimpleDiscoveryClientAutoConfiguration.class, CompositeDiscoveryClientAutoConfiguration.class,
                        SimpleReactiveDiscoveryClientAutoConfiguration.class, ReactiveCompositeDiscoveryClientAutoConfiguration.class,
                        org.springframework.cloud.client.loadbalancer.LoadBalancerAutoConfiguration.class,
                        org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration.class,
                        BlockingLoadBalancerClientAutoConfiguration.class, ReactorLoadBalancerClientAutoConfiguration.class,
                        FleetHttpSecurityAutoConfiguration.class, FleetInternalHttpAutoConfiguration.class))
                .withPropertyValues("spring.application.name=ai", "fleet.security.trust-domain=github-dev",
                        "traffic.governance.canary.signing-key=" + CANARY_KEY, "spring.cloud.loadbalancer.cache.enabled=false",
                        "spring.cloud.discovery.client.simple.instances.user[0].uri=http://localhost:" + stable.getPort(),
                        "spring.cloud.discovery.client.simple.instances.user-canary-kellen-local[0].uri=http://localhost:"
                                + canary.getPort());
    }

    private static HttpTxnTokenServiceClient client(FleetInternalHttp http, String clientId) {
        return new HttpTxnTokenServiceClient(http, clientId, "github-dev", policy());
    }

    /** ai 调 rag 的检索（{@code fleet.rpc}）；mcp 只调业务上下文接口（{@code fleet.context}）；gateway 不调要求用户上下文的接口。 */
    private static RpcAccessPolicy policy() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain("github-dev");
        Map<String, RpcSecurityProperties.ServiceRule> services = new LinkedHashMap<>();
        services.put("com.kellen.rpc.rag.RagRetrievalRpcService", rule("rag", null, "ai"));
        services.put("com.kellen.security.oauth2.UserContextRpcService", rule("user", TxnTokens.SCOPE_CONTEXT, "ai", "mcp"));
        RpcSecurityProperties.ServiceRule plain = new RpcSecurityProperties.ServiceRule();
        plain.setProvider("user");
        plain.setCallers(List.of("gateway"));
        services.put("com.kellen.security.oauth2.SecurityContextRpcService", plain);
        properties.setServices(services);
        return new RpcAccessPolicy(() -> properties);
    }

    private static RpcSecurityProperties.ServiceRule rule(String provider, String scope, String... callers) {
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider(provider);
        rule.setCallers(List.of(callers));
        rule.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        rule.setScope(scope);
        return rule;
    }

    private static TxnTokenRequest request() {
        return new TxnTokenRequest("subject-access-token", "t1", null, "https", null);
    }

    private static MockResponse issued(String token) {
        return response(200, Map.of("access_token", token, "issued_token_type", TxnTokens.TOKEN_TYPE, "token_type", "N_A",
                "expires_in", 300));
    }

    private static MockResponse error(int code, String error, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        if (description != null) {
            body.put("error_description", description);
        }
        return response(code, body);
    }

    private static MockResponse response(int code, Map<String, ?> body) {
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json")
                .addHeader("Cache-Control", "no-store").body(JsonUtil.getJsonMapper().writeValueAsString(body)).build();
    }

    /** 没排应答的请求立刻得到 404：本不该发出的请求让测试当场失败，而不是挂住。 */
    private MockWebServer server() throws Exception {
        MockWebServer server = new MockWebServer();
        QueueDispatcher dispatcher = new QueueDispatcher();
        dispatcher.setFailFast(true);
        server.setDispatcher(dispatcher);
        server.start(InetAddress.getLoopbackAddress(), 0);
        servers.add(server);
        return server;
    }

    private static Map<String, String> form(RecordedRequest request) {
        Map<String, String> values = new LinkedHashMap<>();
        String body = request.getBody() == null ? "" : request.getBody().utf8();
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            String[] parts = pair.split("=", 2);
            values.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return values;
    }

    private static CanaryContext.Snapshot canary(String tag) {
        String token = CanaryGrant.issue("ai", tag, Instant.now().plusSeconds(30), CANARY_KEY);
        return new CanaryContext.Snapshot(CanaryGrant.verify(token, CANARY_KEY, Instant.now()), token);
    }

    private double acquisitions(String result) {
        Counter counter = registry.find("fleet.txn.token.acquisitions").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static String randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
