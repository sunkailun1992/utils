package com.kellen.resilience;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * 熔断与并发上限，总是注册：没配置时档位是 {@code off}，什么也不做。
 *
 * <p>启动时读一次 {@code fleet.resilience.*}：合法就记 INFO 写明生效的数值；不合法按 {@code off} 启动并记 ERROR，只写键名不写取值；
 * 认不得的键记 WARN 点名，其余照常生效。有 Spring Cloud 时，Nacos 推送了这一组里的键就整组重读，做法同
 * {@code FleetUserContextAutoConfiguration}：合法且有变化才换上，不合法保留旧的一组并记 ERROR，不抛出，不影响其余监听。</p>
 */
@AutoConfiguration
public class FleetResilienceAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(FleetResilienceAutoConfiguration.class);

    /**
     * 由 Spring Boot 按自动配置加载。
     */
    public FleetResilienceAutoConfiguration() {
    }

    /**
     * 熔断与并发上限，初值取启动时的配置。
     *
     * @param environment 环境
     * @param meters      指标注册表；没有唯一（或主）注册表时用 {@link Metrics#globalRegistry}
     * @return 熔断与并发上限
     */
    @Bean
    @ConditionalOnMissingBean
    public FleetResilience fleetResilience(Environment environment, ObjectProvider<MeterRegistry> meters) {
        return new FleetResilience(startupSettings(environment), meters.getIfUnique(() -> Metrics.globalRegistry));
    }

    /**
     * 启动时的配置；读不出来按 {@code off}。
     */
    static ResilienceSettings startupSettings(Environment environment) {
        try {
            warnUnknownKeys(environment);
            ResilienceSettings settings = ResilienceSettings.read(environment);
            log.info("熔断与并发上限：{}", ResilienceText.describe(settings));
            return settings;
        } catch (InvalidResilienceSettingsException e) {
            log.error("熔断与并发上限的配置不合法（{}），按 off 启动", e.key());
        } catch (RuntimeException e) {
            log.error("熔断与并发上限读配置出错（{}），按 off 启动", e.getClass().getName());
        }
        return ResilienceSettings.DISABLED;
    }

    /**
     * 推送后整组重读；不合法或出错都保留原来的一组。
     */
    static void refresh(FleetResilience resilience, Environment environment) {
        try {
            warnUnknownKeys(environment);
            ResilienceSettings next = ResilienceSettings.read(environment);
            if (next.equals(resilience.settings())) {
                log.debug("熔断与并发上限的配置没有变化");
                return;
            }
            resilience.apply(next);
            log.info("熔断与并发上限换上新配置：{}", ResilienceText.describe(next));
        } catch (InvalidResilienceSettingsException e) {
            log.error("熔断与并发上限的新配置不合法（{}），保留原来的一组", e.key());
        } catch (RuntimeException e) {
            log.error("熔断与并发上限重读配置出错（{}），保留原来的一组", e.getClass().getName());
        }
    }

    private static void warnUnknownKeys(Environment environment) {
        List<String> unknown = ResilienceSettings.unknownKeys(environment);
        if (!unknown.isEmpty()) {
            log.warn("熔断与并发上限的配置里有认不得的键，已忽略：{}", String.join("、", unknown));
        }
    }

    /**
     * 有 Spring Cloud 时才注册重读配置的监听。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.cloud.context.environment.EnvironmentChangeEvent")
    static class RefreshConfiguration {

        /**
         * Spring Cloud 发布配置变更事件时重读。
         *
         * @param resilience  熔断与并发上限
         * @param environment 环境
         * @return 监听器
         */
        @Bean
        ResilienceRefresher fleetResilienceRefresher(FleetResilience resilience, Environment environment) {
            return new ResilienceRefresher(resilience, environment);
        }
    }

    /**
     * 变化的键里有 {@code fleet.resilience.} 开头的才重读。
     */
    static final class ResilienceRefresher implements ApplicationListener<EnvironmentChangeEvent> {

        private static final String PREFIX = ResilienceSettings.PREFIX + ".";

        private final FleetResilience resilience;

        private final Environment environment;

        ResilienceRefresher(FleetResilience resilience, Environment environment) {
            this.resilience = resilience;
            this.environment = environment;
        }

        @Override
        public void onApplicationEvent(EnvironmentChangeEvent event) {
            if (event.getKeys().stream().anyMatch(key -> key.startsWith(PREFIX))) {
                refresh(resilience, environment);
            }
        }
    }
}
