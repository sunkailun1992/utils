package com.kellen.traffic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * 灰度规则，总是注册：没配置时谁也不走灰度。
 *
 * <p>启动时读一次；不合法时正常实例按“没有灰度”启动并记 ERROR，灰度实例直接启动失败（按没有灰度启动会占着注册名把灰度请求全拒掉）。
 * 有 Spring Cloud 时，Nacos 推送了这一组里的键就整组重读：合法才换上，不合法保留旧的一组并记 ERROR。日志只写键名、人数和服务名，
 * 不写密钥与登录名。</p>
 */
@AutoConfiguration
public class CanaryAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CanaryAutoConfiguration.class);

    /**
     * 由 Spring Boot 按自动配置加载。
     */
    public CanaryAutoConfiguration() {
    }

    /**
     * 灰度规则，初值取启动时的配置。
     *
     * @param environment 环境
     * @return 灰度规则
     */
    @Bean
    @ConditionalOnMissingBean
    public CanaryPolicy canaryPolicy(Environment environment) {
        return new CanaryPolicy(startupRules(environment));
    }

    /**
     * Spring Cloud 发布配置变更事件时重读；没有 Spring Cloud 时不注册。条件写在方法上而不另起嵌套配置类：消费服务扫描整个
     * {@code com.kellen} 包，嵌套的 {@code @Configuration} 会被当成普通组件提前加载。
     *
     * @param policy      灰度规则
     * @param environment 环境
     * @return 监听器
     */
    @Bean
    @ConditionalOnClass(name = "org.springframework.cloud.context.environment.EnvironmentChangeEvent")
    CanaryRulesRefresher canaryRulesRefresher(CanaryPolicy policy, Environment environment) {
        return new CanaryRulesRefresher(policy, environment);
    }

    static CanaryRules startupRules(Environment environment) {
        warnUnknownKeys(environment);
        try {
            CanaryRules rules = CanaryRules.read(environment);
            log.info("灰度规则：{}", rules);
            return rules;
        } catch (InvalidCanaryRulesException e) {
            if (CanaryRules.canaryInstance(environment)) {
                throw e;
            }
            log.error("灰度规则不合法（{}），本实例按没有灰度启动", e.key());
            return CanaryRules.off(environment.getProperty("spring.application.name", ""));
        }
    }

    static void refresh(CanaryPolicy policy, Environment environment) {
        try {
            warnUnknownKeys(environment);
            CanaryRules next = CanaryRules.read(environment);
            if (next.equals(policy.rules())) {
                log.debug("灰度规则没有变化");
                return;
            }
            policy.apply(next);
            log.info("灰度规则换上新的一组：{}", next);
        } catch (InvalidCanaryRulesException e) {
            log.error("新的灰度规则不合法（{}），保留原来的一组", e.key());
        } catch (RuntimeException e) {
            log.error("重读灰度规则出错（{}），保留原来的一组", e.getClass().getName());
        }
    }

    private static void warnUnknownKeys(Environment environment) {
        List<String> unknown = CanaryRules.unknownKeys(environment);
        if (!unknown.isEmpty()) {
            log.warn("灰度规则里有认不得的键，已忽略：{}", String.join("、", unknown));
        }
    }

    /**
     * 变化的键里有 {@code traffic.governance.canary.} 开头的才重读。
     */
    static final class CanaryRulesRefresher implements ApplicationListener<EnvironmentChangeEvent> {

        private final CanaryPolicy policy;

        private final Environment environment;

        CanaryRulesRefresher(CanaryPolicy policy, Environment environment) {
            this.policy = policy;
            this.environment = environment;
        }

        @Override
        public void onApplicationEvent(EnvironmentChangeEvent event) {
            if (event.getKeys().stream().anyMatch(key -> key.startsWith(CanaryRules.PREFIX + "."))) {
                refresh(policy, environment);
            }
        }
    }
}
