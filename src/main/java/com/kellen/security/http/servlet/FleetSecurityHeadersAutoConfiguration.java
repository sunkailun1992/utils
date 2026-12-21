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
 * <p>先写的代价在缓存头。原来晚写时，接口设了缓存头，安全头就一个缓存头都不写；现在安全头先写，接口用 {@code ResponseEntity}
 * 或 {@code setHeader} 设的 {@code Cache-Control} 仍替换安全头的值（Spring 7 都是替换），但安全头带的 {@code Pragma: no-cache}、
 * {@code Expires: 0} 留着。有 {@code max-age} 时 {@code Expires} 不起作用（RFC 9111 §5.3），{@code Pragma: no-cache} 却会让 Chromium
 * 把响应当作 {@code Cache-Control: no-cache}，不能直接复用。要让浏览器缓存的接口，所在的链关掉缓存头
 * （{@code headers.cacheControl(cache -> cache.disable())}），缓存头全由接口自己写。304 响应也会带上缓存头。</p>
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
