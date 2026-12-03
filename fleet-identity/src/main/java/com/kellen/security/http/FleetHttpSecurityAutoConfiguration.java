package com.kellen.security.http;

import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.WorkloadIdentitySource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 内部 HTTP 的安全策略（{@code fleet.security.http}，信任域取共用的 {@code fleet.security.trust-domain}），总是注册：判定读不可变快照，
 * Nacos 推送后整份重绑（见 {@link HttpSecurityPolicySource}）。服务端的身份过滤器与出站客户端按 HTTP 启动模式决定是否启用。
 */
@AutoConfiguration(after = FleetWorkloadIdentityAutoConfiguration.class)
public class FleetHttpSecurityAutoConfiguration {

    /**
     * 策略快照，初值取启动时从环境绑定的策略。
     *
     * @param environment 环境
     * @return 快照
     */
    @Bean
    @ConditionalOnMissingBean
    public HttpSecurityPolicySource httpSecurityPolicySource(Environment environment) {
        return HttpSecurityPolicySource.fromEnvironment(environment,
                SecurityStartupModes.of(HttpAccessPolicy.LINK).orElse(SecurityMode.OFF));
    }

    /**
     * 判定用的策略。
     *
     * @param source 策略快照
     * @return 策略
     */
    @Bean
    @ConditionalOnMissingBean
    public HttpAccessPolicy httpAccessPolicy(HttpSecurityPolicySource source) {
        return new HttpAccessPolicy(source);
    }

    /**
     * HTTP 启动模式不是 off 时把服务身份登记成证书包 {@code fleet-identity}，主端口与独立管理端口的 TLS 都用它（属性由
     * {@link FleetHttpSecurityEnvironmentPostProcessor} 设）。依赖身份来源：证书包在 Web 服务器创建时登记，身份文件那时已就位。
     *
     * @param source 身份来源
     * @return 证书包登记器
     */
    @Bean
    @Conditional(OnHttpStartupModeNotOff.class)
    public FleetIdentitySslBundleRegistrar fleetIdentitySslBundleRegistrar(WorkloadIdentitySource source) {
        return new FleetIdentitySslBundleRegistrar(source);
    }

    /**
     * 有 Spring Cloud 时，配置变更事件里有 {@code fleet.security.http.*} 或共用的信任域就整份重绑。不用嵌套的 {@code @Configuration}：
     * 服务从 {@code com.kellen} 包做组件扫描，嵌套配置会被扫到、绕过自动配置的条件与顺序（utils 的 AutoConfigurationScanBoundaryTest）。
     *
     * @param source      策略快照
     * @param environment 环境
     * @return 监听器
     */
    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.context.environment.EnvironmentChangeEvent")
    HttpPolicyRefresher httpSecurityPolicyRefresher(HttpSecurityPolicySource source, ConfigurableEnvironment environment) {
        return new HttpPolicyRefresher(source, environment);
    }

    /**
     * 本 JVM 的 HTTP 启动模式不是 off（只看记下的，同身份来源的条件）。utils 的 servlet 身份过滤器也用它。
     */
    public static final class OnHttpStartupModeNotOff extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            SecurityMode mode = SecurityStartupModes.of(HttpAccessPolicy.LINK).orElse(SecurityMode.OFF);
            return mode == SecurityMode.OFF ? ConditionOutcome.noMatch("HTTP 启动模式是 off")
                    : ConditionOutcome.match("HTTP 启动模式是 " + mode);
        }
    }

    /**
     * 坏推送由快照拒收并计数，不抛出，不影响其余监听。
     */
    static final class HttpPolicyRefresher implements ApplicationListener<EnvironmentChangeEvent>, Ordered {

        private final HttpSecurityPolicySource source;

        private final ConfigurableEnvironment environment;

        HttpPolicyRefresher(HttpSecurityPolicySource source, ConfigurableEnvironment environment) {
            this.source = source;
            this.environment = environment;
        }

        @Override
        public void onApplicationEvent(EnvironmentChangeEvent event) {
            if (event.getKeys().stream().anyMatch(key -> key.startsWith(HttpSecurityPolicy.PREFIX)
                    || key.equals(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN))) {
                source.update(() -> HttpSecurityPolicy.bind(environment));
            }
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }
}
