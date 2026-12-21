package com.kellen.security.http.servlet;

import com.kellen.security.oauth2.FleetResourceServerAutoConfiguration;
import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 安全响应头在请求开头写好，接口方法运行时就已经在响应上。
 *
 * <p>Spring Security 默认等过滤器链返回后，在接口线程上补写安全头。流式接口这时已经开始异步推送，推送的线程同时在提交响应，
 * 两个线程一起改 Tomcat 不加锁的响应头，会出空指针、截断响应或丢掉安全头（spring-security 9175 号的修复只防重复写）。
 * 这里不复现竞争本身（取决于线程调度），只断言竞争的前提没了：接口方法运行时安全头已经写好。</p>
 */
@SpringBootTest(
        classes = FleetSecurityHeadersTest.TestApplication.class,
        properties = {
                "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://127.0.0.1:1/realms/github-dev",
                "fleet.security.oauth2.permit-paths=/probe/**"
        }
)
class FleetSecurityHeadersTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    @Qualifier("springSecurityFilterChain")
    private Filter springSecurityFilterChain;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
    }

    @Test
    void securityHeadersAreWrittenBeforeTheHandlerRuns() throws Exception {
        mockMvc.perform(get("/probe/headers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contentTypeOptions").value("nosniff"))
                .andExpect(jsonPath("$.frameOptions").value("DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
    }

    /**
     * 服务自己用注入的 {@link HttpSecurity} 建的链同样覆盖（utils 的 Actuator 链与资源服务器链也是这样建的）。
     */
    @Test
    void chainsTheServiceBuildsAreCoveredToo() throws Exception {
        mockMvc.perform(get("/service-chain/headers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contentTypeOptions").value("nosniff"));
    }

    /**
     * 接口自己设的 {@code Cache-Control} 替换安全头的值，不并存；安全头带的 {@code Pragma: no-cache}、{@code Expires: 0} 留着
     * （先写的代价：原来晚写时，接口设了缓存头，安全头就一个缓存头都不写）。
     */
    @Test
    void aHandlersOwnCacheControlStillWins() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/probe/cached"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(response.getHeaders("Cache-Control")).containsExactly("max-age=300");
        assertThat(response.getHeaders("Pragma")).containsExactly("no-cache");
        assertThat(response.getHeaders("Expires")).containsExactly("0");
    }

    /**
     * 要让浏览器缓存的接口，所在的链关掉缓存头（{@code headers.cacheControl(cache -> cache.disable())}）：缓存头全由接口自己写，
     * 其余安全头照样在请求开头写。
     */
    @Test
    void aChainWithoutCacheHeadersLeavesCachingToTheHandler() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/cacheable/logo"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(response.getHeaders("Cache-Control")).containsExactly("max-age=300");
        assertThat(response.getHeaderNames()).doesNotContain("Pragma", "Expires");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    /**
     * 测试应用：Web MVC、Spring Security、Boot 资源服务器、utils 的资源服务器与安全头自动配置，外加两条服务自己的链
     * （一条照常写安全头，一条关掉缓存头）。
     */
    @SpringBootConfiguration
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            ConfigurationPropertiesAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            FleetResourceServerAutoConfiguration.class,
            FleetSecurityHeadersAutoConfiguration.class,
            OAuth2ResourceServerAutoConfiguration.class, OAuth2ResourceServerWebSecurityAutoConfiguration.class,
            SecurityAutoConfiguration.class,
            ServletWebSecurityAutoConfiguration.class
    })
    @Import(HeaderProbeController.class)
    static class TestApplication {

        /**
         * 资源服务器要求有业务上下文提供方；这里的请求都不带令牌，用不到用户上下文。
         */
        @Bean
        StubSecurityContextRpcService securityContextRpcService() {
            return new StubSecurityContextRpcService();
        }

        @Bean
        @Order(1)
        SecurityFilterChain serviceChain(HttpSecurity http) throws Exception {
            http.securityMatcher("/service-chain/**");
            http.authorizeHttpRequests(registry -> registry.anyRequest().permitAll());
            return http.build();
        }

        @Bean
        @Order(2)
        SecurityFilterChain cacheableChain(HttpSecurity http) throws Exception {
            http.securityMatcher("/cacheable/**");
            http.authorizeHttpRequests(registry -> registry.anyRequest().permitAll());
            http.headers(headers -> headers.cacheControl(cache -> cache.disable()));
            return http.build();
        }
    }

    /**
     * 记下接口方法运行时响应上已有的安全头。
     */
    @RestController
    static class HeaderProbeController {

        @GetMapping({"/probe/headers", "/service-chain/headers"})
        Map<String, String> headers(HttpServletResponse response) {
            Map<String, String> seen = new HashMap<>();
            seen.put("contentTypeOptions", response.getHeader("X-Content-Type-Options"));
            seen.put("frameOptions", response.getHeader("X-Frame-Options"));
            return seen;
        }

        @GetMapping({"/probe/cached", "/cacheable/logo"})
        ResponseEntity<String> cached() {
            return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5))).body("cached");
        }
    }
}
