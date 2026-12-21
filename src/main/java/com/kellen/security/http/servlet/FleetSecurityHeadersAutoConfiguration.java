package com.kellen.security.http.servlet;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.header.HeaderWriterFilter;

/**
 * servlet 服务的安全响应头：在请求开头写好，不等过滤器链返回再补写。
 *
 * <p>Spring Security 默认等过滤器链返回后，在接口线程上补写安全头（{@code X-Content-Type-Options}、{@code X-Frame-Options}、
 * 缓存头等）。流式接口（SSE、{@code StreamingResponseBody}）这时已经开始异步推送：推送的线程在提交响应，接口线程在补写安全头，
 * 两个线程一起改 Tomcat 不加锁的响应头，会出空指针、截断响应，Tomcat 回收这次响应时还会再报一次空指针。
 * spring-security 9175 号的修复只保证安全头不写两遍，管不到这种情况。</p>
 *
 * <p>这里打开 Spring Security 自带的 {@link HeaderWriterFilter#setShouldWriteHeadersEagerly(boolean)}：
 * 安全头在请求开头、接口方法运行之前写好，之后只有推送的线程碰响应头。发布成 {@code Customizer<HttpSecurity>}，
 * Spring Security 7 把它应用到每个注入的 {@link HttpSecurity}，utils 的 Actuator 链、资源服务器链与服务自己加的链都覆盖到。</p>
 *
 * <p>先写的影响：接口自己设的缓存头照样生效（Spring 7 的 {@code ResponseEntity} 与 {@code setHeader} 都是替换），
 * 但安全头带的 {@code Pragma: no-cache}、{@code Expires: 0} 会留下，对带 {@code max-age} 的响应无效
 * （RFC 9111 §5.3：有 max-age 时忽略 Expires）；304 响应也会带上缓存头。</p>
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({HttpSecurity.class, HeaderWriterFilter.class})
public class FleetSecurityHeadersAutoConfiguration {

    /**
     * @return 应用到每个 HttpSecurity 的定制：安全头在请求开头写
     */
    @Bean
    public Customizer<HttpSecurity> fleetEagerSecurityHeadersCustomizer() {
        return http -> http.headers(headers -> headers.withObjectPostProcessor(new ObjectPostProcessor<HeaderWriterFilter>() {
            @Override
            public <O extends HeaderWriterFilter> O postProcess(O filter) {
                filter.setShouldWriteHeadersEagerly(true);
                return filter;
            }
        }));
    }
}
