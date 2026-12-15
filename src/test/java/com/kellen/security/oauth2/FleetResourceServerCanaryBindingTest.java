package com.kellen.security.oauth2;

import com.kellen.config.web.CanaryGrantBindingFilter;
import com.kellen.config.web.ReqConfig;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.TrafficGovernanceHeaders;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.DelegatingFilterProxyRegistrationBean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 灰度授权要在认证之前写入：资源服务器认证时（缓存未命中）经 Dubbo 调 user 的 {@code resolve} 取业务上下文，
 * 这次调用按 {@code CanaryContext} 选灰度实例，所以 {@code resolve} 被调用那一刻授权必须已经在上下文里。
 *
 * <p>过滤器按真实的注册顺序执行：{@code @AutoConfigureMockMvc} 把全部注册 Bean（含安全链的
 * {@code DelegatingFilterProxyRegistrationBean}）按顺序与派发类型挂上。业务上下文提供方换成记录型桩，记下
 * {@code resolve} 时的灰度与流量治理上下文；本地缓存时长为 0，每个请求都重新加载。</p>
 */
@SpringBootTest(
        classes = FleetResourceServerCanaryBindingTest.TestApplication.class,
        properties = {
                "spring.security.oauth2.resourceserver.jwt.jws-algorithms=RS256",
                "spring.security.oauth2.resourceserver.jwt.audiences=github-api",
                "fleet.security.oauth2.context-cache-ttl=0s",
                "traffic.governance.canary.enabled=true",
                "traffic.governance.canary.require-grant=true",
                "traffic.governance.canary.service=probe",
                "traffic.governance.canary.http-tag=gray"
        }
)
@AutoConfigureMockMvc
class FleetResourceServerCanaryBindingTest {

    static final FakeIssuer KEYCLOAK = FakeIssuer.start();

    /**
     * 测试用签名密钥：32 字节全零，只在本测试里使用。
     */
    static final String KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", KEYCLOAK::issuer);
        registry.add("traffic.governance.canary.signing-key", () -> KEY);
    }

    @AfterAll
    static void stopKeycloak() throws Exception {
        KEYCLOAK.close();
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RecordingSecurityContextRpcService provider;

    @BeforeEach
    void setUp() {
        provider.reset();
    }

    @Test
    void validGrantIsBoundBeforeResolve() throws Exception {
        mockMvc.perform(get("/api/probe")
                        .header("Authorization", "Bearer " + KEYCLOAK.userToken("u1"))
                        .header(CanaryGrant.HEADER, grant())
                        .header(TrafficGovernanceHeaders.TRAFFIC_LANE, "blue"))
                .andExpect(status().isOk());

        assertThat(provider.canaries).hasSize(1);
        assertThat(provider.canaries.get(0)).as("resolve 时的灰度上下文").isNotNull();
        assertThat(provider.canaries.get(0).grant().tag()).isEqualTo("gray");
        assertThat(provider.traffic.get(0)).as("resolve 时的流量治理上下文").isNotNull();
        assertThat(provider.traffic.get(0).lane()).isEqualTo("blue");
    }

    /**
     * 签名不对或已过期的授权不写入上下文，认证之后仍由 ReqInterceptor 拒绝（与改动前相同）。
     */
    @Test
    void invalidGrantIsNotBoundAndStillForbidden() throws Exception {
        String otherKey = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[] {
                1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1});
        for (String grant : List.of(CanaryGrant.issue("probe", "gray", Instant.now().plusSeconds(30), otherKey),
                CanaryGrant.issue("probe", "gray", Instant.now().minusSeconds(1), KEY))) {
            provider.reset();

            mockMvc.perform(get("/api/probe")
                            .header("Authorization", "Bearer " + KEYCLOAK.userToken("u1"))
                            .header(CanaryGrant.HEADER, grant))
                    .andExpect(status().isForbidden());

            assertThat(provider.canaries).hasSize(1);
            assertThat(provider.canaries.get(0)).as("resolve 时不应有灰度上下文").isNull();
        }
    }

    @Test
    void missingRequiredGrantIsStillForbidden() throws Exception {
        mockMvc.perform(get("/api/probe").header("Authorization", "Bearer " + KEYCLOAK.userToken("u1")))
                .andExpect(status().isForbidden());

        assertThat(provider.canaries).hasSize(1);
        assertThat(provider.canaries.get(0)).isNull();
    }

    /**
     * 不带令牌直连仍由资源服务器先回 401：过滤器只写入授权、不拒绝，不改变状态码的先后。
     */
    @Test
    void noTokenNoGrantIsStillUnauthorized() throws Exception {
        mockMvc.perform(get("/api/probe")).andExpect(status().isUnauthorized());

        assertThat(provider.canaries).isEmpty();
    }

    @Test
    void contextsAreEmptyAfterTheRequest() throws Exception {
        mockMvc.perform(get("/api/probe")
                        .header("Authorization", "Bearer " + KEYCLOAK.userToken("u1"))
                        .header(CanaryGrant.HEADER, grant())
                        .header(TrafficGovernanceHeaders.TRAFFIC_LANE, "blue"))
                .andExpect(status().isOk());

        assertThat(CanaryContext.get()).isNull();
        assertThat(TrafficGovernanceContext.get()).isNull();
    }

    /**
     * 排在 Spring Security 过滤器链之前（安全链默认 -100），在 Spring Boot 观测过滤器（HIGHEST_PRECEDENCE + 1）之后，
     * 只处理 REQUEST 派发，只注册一次。
     */
    @Test
    void canaryBindingRunsBeforeSecurityAndAfterObservation() {
        List<FilterRegistrationBean<?>> registrations = context.getBeansOfType(FilterRegistrationBean.class).values().stream()
                .<FilterRegistrationBean<?>>map(registration -> registration)
                .filter(registration -> registration.getFilter() instanceof CanaryGrantBindingFilter)
                .toList();

        assertThat(registrations).hasSize(1);
        FilterRegistrationBean<?> registration = registrations.get(0);
        assertThat(registration.getOrder()).isEqualTo(CanaryGrantBindingFilter.ORDER)
                .isLessThan(SecurityFilterProperties.DEFAULT_FILTER_ORDER)
                .isLessThan(context.getBean(DelegatingFilterProxyRegistrationBean.class).getOrder())
                .isGreaterThan(Ordered.HIGHEST_PRECEDENCE + 1);
        assertThat(registration.determineDispatcherTypes()).containsExactly(DispatcherType.REQUEST);
        assertThat(context.getBeansOfType(CanaryGrantBindingFilter.class)).as("过滤器本身不另外声明为 Bean").isEmpty();
    }

    /**
     * 复查重点 1：异步请求再派发一次（ASYNC），不再认证、不再取业务上下文，结束后线程上没有残留。
     */
    @Test
    void asyncDispatchDoesNotResolveAgainAndLeavesNoContext() throws Exception {
        MvcResult started = mockMvc.perform(get("/api/async")
                        .header("Authorization", "Bearer " + KEYCLOAK.userToken("u1"))
                        .header(CanaryGrant.HEADER, grant()))
                .andExpect(request().asyncStarted())
                .andReturn();
        // 第一次派发返回时异步已开始：拦截器此时只清灰度上下文，流量治理上下文只靠过滤器返回时恢复。
        assertThat(CanaryContext.get()).as("异步开始后").isNull();
        assertThat(TrafficGovernanceContext.get()).as("异步开始后").isNull();
        mockMvc.perform(asyncDispatch(started)).andExpect(status().isOk());

        assertThat(provider.canaries).hasSize(1);
        assertThat(CanaryContext.get()).isNull();
        assertThat(TrafficGovernanceContext.get()).isNull();
    }

    /**
     * 带有效授权、不带令牌的请求在安全链就以 401 结束，到不了 ReqInterceptor：线程上的灰度与流量治理上下文只能靠过滤器返回时恢复。
     */
    @Test
    void grantWithoutTokenLeavesNoContextAfter401() throws Exception {
        mockMvc.perform(get("/api/probe")
                        .header(CanaryGrant.HEADER, grant())
                        .header(TrafficGovernanceHeaders.TRAFFIC_LANE, "blue"))
                .andExpect(status().isUnauthorized());

        assertThat(provider.canaries).isEmpty();
        assertThat(CanaryContext.get()).isNull();
        assertThat(TrafficGovernanceContext.get()).isNull();
    }

    /**
     * 复查重点 2：控制器抛异常后，容器会转到错误页（ERROR 派发，请求带 {@code jakarta.servlet.error.request_uri}）；
     * 这一次不再认证、不再取业务上下文，结束后线程上没有残留。MockMvc 按各过滤器登记的派发类型挂载，与 Tomcat 一致。
     */
    @Test
    void errorDispatchDoesNotResolveAgainAndLeavesNoContext() throws Exception {
        String token = KEYCLOAK.userToken("u1");
        String grant = grant();
        assertThatThrownBy(() -> mockMvc.perform(get("/api/boom")
                .header("Authorization", "Bearer " + token)
                .header(CanaryGrant.HEADER, grant)))
                .hasRootCauseInstanceOf(IllegalStateException.class);

        mockMvc.perform(get("/error")
                .header("Authorization", "Bearer " + token)
                .header(CanaryGrant.HEADER, grant)
                .with(request -> {
                    request.setDispatcherType(DispatcherType.ERROR);
                    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
                    request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/boom");
                    return request;
                }))
                // /error 在放行路径里：这次派发不再认证，以匿名身份过安全链进到 MVC；测试上下文没有错误页控制器，按找不到资源回 404。
                .andExpect(status().isNotFound());

        assertThat(provider.canaries).as("只有第一次请求取过业务上下文").hasSize(1);
        assertThat(CanaryContext.get()).isNull();
        assertThat(TrafficGovernanceContext.get()).isNull();
    }

    /**
     * @return 本服务、本标签、30 秒内有效的灰度授权
     */
    private static String grant() {
        return CanaryGrant.issue("probe", "gray", Instant.now().plusSeconds(30), KEY);
    }

    /**
     * 业务上下文提供方的记录型桩：结果来自 {@link StubSecurityContextRpcService}，另外记下每次 {@code resolve} 时的上下文。
     */
    static final class RecordingSecurityContextRpcService implements SecurityContextRpcService {

        private final StubSecurityContextRpcService delegate = new StubSecurityContextRpcService();

        final List<CanaryContext.Snapshot> canaries = new CopyOnWriteArrayList<>();

        final List<TrafficGovernanceContext.Snapshot> traffic = new CopyOnWriteArrayList<>();

        void reset() {
            delegate.reset();
            delegate.enabledUser("u1", "t1", "d1", List.of("a:b"));
            canaries.clear();
            traffic.clear();
        }

        @Override
        public SecurityContextResult resolve(String userId, String requestedTenantId) {
            canaries.add(CanaryContext.get());
            traffic.add(TrafficGovernanceContext.get());
            return delegate.resolve(userId, requestedTenantId);
        }
    }

    @SpringBootConfiguration
    @ImportAutoConfiguration({
            ConfigurationPropertiesAutoConfiguration.class,
            PropertyPlaceholderAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            FleetResourceServerAutoConfiguration.class,
            OAuth2ResourceServerAutoConfiguration.class, OAuth2ResourceServerWebSecurityAutoConfiguration.class,
            SecurityAutoConfiguration.class,
            ServletWebSecurityAutoConfiguration.class,
            SecurityFilterAutoConfiguration.class
    })
    @Import({ReqConfig.class, ProbeController.class})
    static class TestApplication {

        @Bean
        RecordingSecurityContextRpcService securityContextRpcService() {
            return new RecordingSecurityContextRpcService();
        }
    }

    @RestController
    static class ProbeController {

        @GetMapping("/api/probe")
        String probe() {
            return "ok";
        }

        @GetMapping("/api/async")
        Callable<String> async() {
            return () -> "async-ok";
        }

        @GetMapping("/api/boom")
        String boom() {
            throw new IllegalStateException("boom");
        }
    }
}
