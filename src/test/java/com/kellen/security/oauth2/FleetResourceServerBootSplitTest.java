package com.kellen.security.oauth2;

import com.kellen.security.oauth2.test.StubSecurityContextRpcService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.JwkSetUriJwtDecoderBuilderCustomizer;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boot 4.1 把资源服务器的自动配置拆成两个类：解码器在 {@link OAuth2ResourceServerAutoConfiguration}，
 * 过滤器链在 {@link OAuth2ResourceServerWebSecurityAutoConfiguration}。Fleet 必须排在两者之前，过滤器链才与 4.0 一样只由 Fleet 声明；
 * 解码器由 Boot 按 issuer-uri 建，装上 Fleet 的校验器与算法定制器。
 * 排错了，Boot 会自建过滤器链，认证行为跟着变，按请求断言的用例却未必发现。
 */
class FleetResourceServerBootSplitTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    PropertyPlaceholderAutoConfiguration.class,
                    ConfigurationPropertiesAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    HttpMessageConvertersAutoConfiguration.class,
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    FleetResourceServerAutoConfiguration.class,
                    OAuth2ResourceServerAutoConfiguration.class,
                    OAuth2ResourceServerWebSecurityAutoConfiguration.class,
                    SecurityAutoConfiguration.class,
                    ServletWebSecurityAutoConfiguration.class))
            .withUserConfiguration(ContextProviderConfiguration.class)
            .withPropertyValues(
                    "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:1/realms/github-dev",
                    "spring.security.oauth2.resourceserver.jwt.jws-algorithms=RS256",
                    "spring.security.oauth2.resourceserver.jwt.audiences=github-api",
                    "fleet.security.oauth2.machine-clients=github-rag",
                    "fleet.security.oauth2.context-cache-ttl=0s");

    @Test
    void onlyFleetDeclaresSecurityFilterChains() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            String[] chains = context.getBeanNamesForType(SecurityFilterChain.class);
            assertThat(chains).contains("fleetApiSecurityFilterChain");
            ConfigurableListableBeanFactory beanFactory = context.getBeanFactory();
            List<String> declaringClasses = Arrays.stream(chains)
                    .map(name -> declaringClass(beanFactory.getBeanDefinition(name)))
                    .toList();
            assertThat(declaringClasses).as("每条过滤器链都由 Fleet 声明，Boot 没有自建")
                    .allSatisfy(className -> assertThat(className).startsWith("com.kellen."));
        });
    }

    /**
     * 只看装配：解码器唯一，定制器在场。定制器确实套到了解码器上（只收 RS256），由 {@link FleetResourceServerTest} 的
     * {@code rs512TokenIs401EvenWhenKeyDoesNotPinAlgorithm} 与 {@code hs256TokenIs401} 证明。
     */
    @Test
    void singleJwtDecoderAndFleetCustomizerAreRegistered() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(JwtDecoder.class);
            assertThat(context.getBeansOfType(JwkSetUriJwtDecoderBuilderCustomizer.class))
                    .containsKey("fleetJwsAlgorithmsCustomizer");
        });
    }

    /** {@code @Bean} 方法声明的 Bean 取声明它的配置类，其余取 Bean 自己的类。 */
    private static String declaringClass(BeanDefinition definition) {
        if (definition instanceof AnnotatedBeanDefinition annotated && annotated.getFactoryMethodMetadata() != null) {
            return annotated.getFactoryMethodMetadata().getDeclaringClassName();
        }
        return definition.getBeanClassName();
    }

    /** 资源服务器离不开业务上下文：给一个本地的假提供方。 */
    @Configuration(proxyBeanMethods = false)
    static class ContextProviderConfiguration {

        @Bean
        StubSecurityContextRpcService securityContextRpcService() {
            return new StubSecurityContextRpcService();
        }
    }
}
