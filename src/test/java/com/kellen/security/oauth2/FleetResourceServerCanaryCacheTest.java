package com.kellen.security.oauth2;

import com.kellen.config.web.ReqConfig;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import com.kellen.traffic.CanaryGrant;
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
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 灰度实例上，业务上下文缓存只记能归到某一路的结果。
 *
 * <p>本服务就是业务上下文的提供方时（user 的灰度实例），结果由本实例的灰度代码算出。没带或带了无效授权的请求随后会被
 * {@code ReqInterceptor} 拒绝，它们没有灰度上下文，若照常按 {@code stable} 取缓存，灰度算出的结果就会记进稳定一路、被稳定实例
 * 拿去用。所以这类请求不读也不写缓存；带有效授权的请求记在 {@code canary-<标签>} 一路。Redis 用内存表模拟，本地缓存时长为 0。</p>
 */
@SpringBootTest(
        classes = FleetResourceServerCanaryCacheTest.TestApplication.class,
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
class FleetResourceServerCanaryCacheTest {

    static final FakeIssuer KEYCLOAK = FakeIssuer.start();

    /**
     * 测试用签名密钥：32 字节全零，只在本测试里使用。
     */
    static final String KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    /**
     * 另一把测试密钥，用来签出签名对不上的授权。
     */
    static final String OTHER_KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(filled(32, (byte) 1));

    static final Map<String, String> REDIS = new ConcurrentHashMap<>();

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
    private StubSecurityContextRpcService provider;

    @BeforeEach
    void setUp() {
        REDIS.clear();
        resetProvider();
    }

    /**
     * 稳定实例写下的副本在场：没带授权、授权签名不对的请求都不读它，也不写任何键，每次都由本实例重新算。
     */
    @Test
    void requestsRejectedByCanaryRulesNeitherReadNorWriteTheCache() throws Exception {
        String stableKey = "fleet:security:ctx:stable:u1:0:_";
        String stableCopy = "{\"status\":\"OK\",\"user\":{\"userId\":\"u1\",\"username\":\"stable-copy\",\"tenantId\":\"t1\","
                + "\"authorities\":[\"a:b\"],\"enabled\":true,\"tenantIds\":[\"t1\"]}}";
        String forged = CanaryGrant.issue("probe", "gray", Instant.now().plusSeconds(30), OTHER_KEY);
        for (String grant : Arrays.asList(null, forged)) {
            REDIS.clear();
            REDIS.put(stableKey, stableCopy);
            resetProvider();
            MockHttpServletRequestBuilder request = get("/api/probe").header("Authorization", "Bearer " + KEYCLOAK.userToken("u1"));
            if (grant != null) {
                request.header(CanaryGrant.HEADER, grant);
            }

            mockMvc.perform(request).andExpect(status().isForbidden());

            assertThat(provider.calls()).as("不读缓存，由本实例重新算").hasSize(1);
            assertThat(REDIS).as("不写缓存").containsOnlyKeys(stableKey).containsEntry(stableKey, stableCopy);
        }
    }

    @Test
    void grantedRequestIsCachedUnderItsCanaryRoute() throws Exception {
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/api/probe")
                            .header("Authorization", "Bearer " + KEYCLOAK.userToken("u1"))
                            .header(CanaryGrant.HEADER, CanaryGrant.issue("probe", "gray", Instant.now().plusSeconds(30), KEY)))
                    .andExpect(status().isOk());
        }

        assertThat(provider.calls()).as("第二次命中缓存").hasSize(1);
        assertThat(REDIS).containsOnlyKeys("fleet:security:ctx:canary-gray:u1:0:_");
    }

    private void resetProvider() {
        provider.reset();
        provider.enabledUser("u1", "t1", "d1", List.of("a:b"));
    }

    private static byte[] filled(int length, byte value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, value);
        return bytes;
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

        /**
         * 本地提供方，同 user 服务自己实现业务上下文接口。
         */
        @Bean
        StubSecurityContextRpcService securityContextRpcService() {
            return new StubSecurityContextRpcService();
        }

        /**
         * Redis 用内存表模拟，只支持缓存用到的读、写与版本号读取。
         */
        @Bean
        @SuppressWarnings("unchecked")
        StringRedisTemplate stringRedisTemplate() {
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            ValueOperations<String, String> values = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(values);
            when(values.get(anyString())).thenAnswer(call -> REDIS.get(call.<String>getArgument(0)));
            doAnswer(call -> REDIS.put(call.getArgument(0), call.getArgument(1)))
                    .when(values).set(anyString(), anyString(), any(Duration.class));
            return redis;
        }
    }

    @RestController
    static class ProbeController {

        @GetMapping("/api/probe")
        String probe() {
            return "ok";
        }
    }
}
