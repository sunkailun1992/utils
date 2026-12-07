package com.kellen.security.txn;

import com.kellen.config.dubbo.tls.DubboIdentityBridge;
import com.kellen.config.dubbo.tls.TxnTokenConsumerFilter;
import com.kellen.config.dubbo.tls.TxnTokenProviderFilter;
import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.oauth2.FleetAuthenticationToken;
import com.kellen.security.oauth2.FleetJwtAuthenticationConverter;
import com.kellen.security.oauth2.FleetOAuth2Properties;
import com.kellen.security.oauth2.FleetSecurityContextFilter;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.oauth2.FleetSecurityErrorHandler;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.oauth2.StubUserContextRpcService;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 令牌不外泄（设计测试 10，计划任务 8）：strict 下走完整的请求（签发、取业务上下文、Dubbo 调用），再走几次拒绝与暂不可用，
 * 全部日志、Redis 的每次调用参数与错误响应体里都没有事务令牌或访问令牌的任何一段；认证结果序列化与打印都不带会话。
 */
@ExtendWith(OutputCaptureExtension.class)
class TxnTokenNoLeakTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    /** 策略表里要求用户上下文的接口，ai 调用、rag 提供。 */
    private static final String REQUIRED = "com.kellen.rpc.rag.RagRetrievalRpcService";

    private static final SpiffeId AI = SpiffeId.parse("spiffe://" + TestTxnTokens.TRUST_DOMAIN + "/ai");

    /** 像真的一样分三段的访问令牌（解码器已经验过，这里只当原文用）。 */
    private static final String ACCESS_TOKEN = String.join(".", base64("{\"alg\":\"RS256\",\"kid\":\"no-leak\"}"),
            base64("{\"sub\":\"kc-1\",\"user_id\":\"u1\",\"aud\":\"github-api\"}"), base64("signature-of-the-access-token"));

    private final MutableClock clock = new MutableClock(NOW);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final TxnTokenVerifier verifier = new TxnTokenVerifier(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);

    private final SignedContextCodec codec = new SignedContextCodec(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private final StubUserContextRpcService userContext = new StubUserContextRpcService();

    /** 令牌服务签出的每一张（按顺序）。 */
    private final List<String> issued = new CopyOnWriteArrayList<>();

    private final TestPki pki = TestPki.create(TestTxnTokens.TRUST_DOMAIN);

    private final RpcAccessPolicy policy = policy();

    private FrameworkModel framework;

    private ApplicationModel application;

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        when(redis.opsForValue()).thenReturn(values);
        framework = new FrameworkModel();
        application = framework.newApplication();
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "ai"), policy,
                RpcSecurityMode.STRICT));
        userContext.answer(signed("t1"));
    }

    @AfterEach
    void stop() {
        DubboIdentityBridge.clear();
        SecurityStartupModes.resetForTests();
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
        RpcContext.removeServerAttachment();
        RpcContext.removeClientAttachment();
        UserContextHolder.clear();
        TenantContextHolder.clear();
        framework.destroy();
    }

    @Test
    void tokensNeverReachLogsOrRedis(CapturedOutput output) throws Exception {
        UserContextModes modes = modes();
        SecurityContextSource source = new TxnSecurityContextSource(modes, new SecurityUserCache(redis, Duration.ofDays(1), codec),
                provider(userContext), (userId, tenantId, session) -> {
            throw new AssertionError("strict 不退回 resolve");
        });
        FleetJwtAuthenticationConverter converter = new FleetJwtAuthenticationConverter(new FleetOAuth2Properties(), source,
                new TxnTokenSessions(modes, verifier, this::issue, policy, "ai"), modes);
        List<String> responses = new ArrayList<>();

        // 1. 正常请求：签发、取业务上下文（写进 Redis）、Dubbo 调用（消费方带上令牌，提供方验证后建业务上下文）；
        //    同一请求里再调一次，附件里的租户对不上令牌，提供方拒绝
        FleetAuthenticationToken caller = authenticate(converter, request("t1", null));
        List<String> handled = new ArrayList<>();
        filter(caller, () -> {
            handled.add(dubboCall(source, modes));
            TenantContextHolder.setTenantId("t9");
            assertThatThrownBy(() -> dubboCall(source, modes)).isInstanceOf(RpcException.class);
        });
        assertThat(handled).containsExactly("u1@t1");

        // 2. 入站头属于别的用户：拒绝，回 403
        String foreign = tokens.mint(claims -> claims.subject("u2"));
        FleetAuthenticationToken rejected = authenticate(converter, request("t1", foreign));
        assertThat(rejected.getStatus()).isEqualTo(SecurityContextResult.Status.TXN_TOKEN_REJECTED);
        responses.add(denied(rejected));

        // 3. 申请到令牌之后调 user 失败：回 503
        userContext.failWith(new RpcException(RpcException.TIMEOUT_EXCEPTION, "调 user 超时"));
        Throwable unavailable = catchThrowable(() -> authenticate(converter, request("t2", null)));
        assertThat(unavailable).isInstanceOf(FleetSecurityContextUnavailableException.class);
        responses.add(unavailableBody((FleetSecurityContextUnavailableException) unavailable));

        assertThat(issued).as("第 1、3 次请求各申请一张").hasSize(2);
        verify(values, atLeastOnce()).set(anyString(), anyString(), any(Duration.class));
        List<String> secrets = new ArrayList<>(issued);
        secrets.add(foreign);
        secrets.add(ACCESS_TOKEN);
        List<String> seen = new ArrayList<>(responses);
        seen.add(output.getAll());
        seen.addAll(redisArguments());
        for (String secret : secrets) {
            for (String segment : secret.split("\\.")) {
                for (String text : seen) {
                    assertThat(text).doesNotContain(segment);
                }
            }
        }
    }

    /**
     * 认证结果按 Java 序列化写出时不带会话（字段不参与序列化，读回后为空）；{@code toString} 也不带令牌。
     */
    @Test
    void authenticationTokenNeitherSerializesNorPrintsTheSession() throws Exception {
        TxnTokenSession session = TxnTokenSession.acquiring(new TxnTokenRequest(ACCESS_TOKEN, "t1", null, "https", null), this::issue);
        String txnToken = session.token();
        FleetAuthenticationToken token = new FleetAuthenticationToken(jwt(), SecurityContextResult.ok(user("t1")),
                List.of(new SimpleGrantedAuthority("a:b")), "u1", session);

        byte[] bytes = serialize(token);
        FleetAuthenticationToken copy = (FleetAuthenticationToken) deserialize(bytes);

        assertThat(token.txnSession()).containsSame(session);
        assertThat(copy.txnSession()).isEmpty();
        assertThat(copy.getName()).isEqualTo("u1");
        assertThat(copy.getUser().getUserId()).isEqualTo("u1");
        String serialized = new String(bytes, StandardCharsets.ISO_8859_1);
        for (String segment : txnToken.split("\\.")) {
            assertThat(serialized).doesNotContain(segment);
            assertThat(token.toString()).doesNotContain(segment);
        }
    }

    /**
     * 一次 Dubbo 调用：消费方过滤器（按线程上的会话带上令牌）→ 提供方过滤器（直接调用方为 ai，验证令牌、建业务上下文）→ 业务方法
     * （返回提供方线程上的“用户@租户”）。
     */
    private String dubboCall(SecurityContextSource source, UserContextModes modes) {
        TxnTokenConsumerFilter consumer = new TxnTokenConsumerFilter();
        consumer.setUserContextModes(modes);
        TxnTokenProviderFilter provider = new TxnTokenProviderFilter();
        provider.setUserContextModes(modes);
        provider.setTxnTokenVerifier(verifier);
        provider.setSecurityContextSource(source);
        Invoker<Object> business = invoker(invocation -> new AppResponse(
                UserContextHolder.get().getUserId() + "@" + TenantContextHolder.getTenantId()));
        Invoker<Object> remote = invoker(invocation -> {
            try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(AI)) {
                return provider.invoke(business, invocation);
            }
        });
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("read");
        invocation.setParameterTypes(new Class<?>[]{String.class});
        invocation.setArguments(new Object[]{"k"});
        Result result = consumer.invoke(remote, invocation);
        return (String) result.getValue();
    }

    private static FleetAuthenticationToken authenticate(FleetJwtAuthenticationConverter converter, MockHttpServletRequest request) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return (FleetAuthenticationToken) converter.convert(jwt());
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static void filter(FleetAuthenticationToken token, Runnable handler) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(token);
        try {
            new FleetSecurityContextFilter().doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(),
                    (request, response) -> handler.run());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static String denied(FleetAuthenticationToken token) throws IOException {
        SecurityContextHolder.getContext().setAuthentication(token);
        try {
            MockHttpServletResponse response = new MockHttpServletResponse();
            new FleetSecurityErrorHandler().handle(new MockHttpServletRequest(), response, new AccessDeniedException("denied"));
            assertThat(response.getStatus()).isEqualTo(403);
            return response.getContentAsString(StandardCharsets.UTF_8) + response.getHeader("WWW-Authenticate");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static String unavailableBody(FleetSecurityContextUnavailableException failure) throws IOException {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new FleetSecurityErrorHandler().commence(new MockHttpServletRequest("GET", "/api/probe"), response, failure);
        assertThat(response.getStatus()).isEqualTo(503);
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static MockHttpServletRequest request(String tenantId, String txnToken) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (tenantId != null) {
            request.addHeader(FleetJwtAuthenticationConverter.TENANT_HEADER, tenantId);
        }
        if (txnToken != null) {
            request.addHeader(TxnTokens.HTTP_HEADER, txnToken);
        }
        return request;
    }

    /**
     * 两个 Redis 替身收到的每次调用的每个参数。
     */
    private List<String> redisArguments() {
        List<String> arguments = new ArrayList<>();
        for (Object target : List.of(redis, values)) {
            for (org.mockito.invocation.Invocation invocation : Mockito.mockingDetails(target).getInvocations()) {
                for (Object argument : invocation.getArguments()) {
                    arguments.add(String.valueOf(argument));
                }
            }
        }
        return arguments;
    }

    private String issue(TxnTokenRequest request) {
        String token = tokens.mint(claims -> claims.claim(TxnTokens.TXN, "txn-" + (issued.size() + 1)));
        issued.add(token);
        return token;
    }

    private Invoker<Object> invoker(Function<Invocation, Result> body) {
        URL url = URL.valueOf("tri://localhost:50051/" + REQUIRED + "?interface=" + REQUIRED).setScopeModel(application);
        return new Invoker<>() {
            @Override
            public Class<Object> getInterface() {
                return Object.class;
            }

            @Override
            public Result invoke(Invocation invocation) {
                return body.apply(invocation);
            }

            @Override
            public URL getUrl() {
                return url;
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void destroy() {
            }
        };
    }

    private static byte[] serialize(Object value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        return bytes.toByteArray();
    }

    private static Object deserialize(byte[] bytes) throws IOException, ClassNotFoundException {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            in.setObjectInputFilter(ObjectInputFilter.Config.createFilter("com.kellen.**;org.springframework.**;java.**;!*"));
            return in.readObject();
        }
    }

    private SignedSecurityContext signed(String tenantId) {
        return SignedSecurityContext.ok(codec.encode(user(tenantId), clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v1",
                tokens.signer()));
    }

    private static SecurityUser user(String tenantId) {
        return SecurityUser.builder().userId("u1").username("name-u1").tenantId(tenantId).authorities(List.of("a:b"))
                .enabled(true).tenantIds(List.of(tenantId)).idpSubject("kc-1").build();
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue(ACCESS_TOKEN).header("alg", "RS256").subject("kc-1").claim("user_id", "u1").build();
    }

    private static UserContextModes modes() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("modes", Map.of(UserContextModes.KEY, "strict",
                "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
        return new UserContextModes(environment);
    }

    private static RpcAccessPolicy policy() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain(TestTxnTokens.TRUST_DOMAIN);
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider("rag");
        rule.setCallers(List.of("ai"));
        rule.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        properties.setServices(Map.of(REQUIRED, rule));
        return new RpcAccessPolicy(() -> properties);
    }

    private static ObjectProvider<UserContextRpcService> provider(UserContextRpcService service) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("userContextRpcService", service);
        return factory.getBeanProvider(UserContextRpcService.class);
    }

    private static String base64(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
