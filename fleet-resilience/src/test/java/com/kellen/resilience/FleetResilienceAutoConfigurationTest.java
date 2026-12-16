package com.kellen.resilience;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动配置与热刷新：Nacos 推送后不用重启就换上新的一组配置；不合法的推送保留旧值，只记键名。
 */
class FleetResilienceAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FleetResilienceAutoConfiguration.class))
            .withBean(SimpleMeterRegistry.class);

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(FleetResilienceAutoConfiguration.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void aPushTakesEffectWithoutRestart() {
        runner.withPropertyValues("fleet.resilience.mode=observe").run(context -> {
            FleetResilience resilience = context.getBean("fleetResilience", FleetResilience.class);
            assertThat(resilience.settings().mode()).isEqualTo(ResilienceMode.OBSERVE);

            push(context, "fleet.resilience.mode=enforce");

            assertThat(resilience.settings().mode()).isEqualTo(ResilienceMode.ENFORCE);
            assertThat(lines(Level.INFO)).filteredOn(line -> line.contains("enforce")).singleElement().asString()
                    .contains("最近 10 次", "至少 5 次", "失败率 50%", "打开 10s", "并发 50", "并发 32");
        });
    }

    @Test
    void aBadPushKeepsTheOldSettings() {
        runner.withPropertyValues("fleet.resilience.mode=observe").run(context -> {
            FleetResilience resilience = context.getBean(FleetResilience.class);
            ResilienceSettings before = resilience.settings();

            push(context, "fleet.resilience.breaker.failure-rate=500");

            assertThat(resilience.settings()).isSameAs(before);
            assertThat(lines(Level.ERROR)).singleElement().asString()
                    .contains("fleet.resilience.breaker.failure-rate")
                    .doesNotContain("500");
        });
    }

    @Test
    void badSettingsAtStartupMeanOff() {
        runner.withPropertyValues("fleet.resilience.mode=enforce", "fleet.resilience.max-concurrent-calls=0").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(FleetResilience.class).settings()).isEqualTo(ResilienceSettings.DISABLED);
            assertThat(lines(Level.ERROR)).singleElement().asString().contains("fleet.resilience.max-concurrent-calls");
        });
    }

    @Test
    void misspelledKeysAreWarnedAbout() {
        runner.withPropertyValues("fleet.resilience.mode=enforce", "fleet.resilience.breaker.open-durration=30s").run(context -> {
            assertThat(context.getBean(FleetResilience.class).settings().mode()).isEqualTo(ResilienceMode.ENFORCE);
            assertThat(lines(Level.WARN)).singleElement().asString().contains("fleet.resilience.breaker.open-durration");

            push(context, "fleet.resilience.max-concurrent-cals=10");

            assertThat(lines(Level.WARN)).last().asString().contains("fleet.resilience.max-concurrent-cals");
        });
    }

    @Test
    void unrelatedPushesAreIgnored() {
        runner.withPropertyValues("fleet.resilience.mode=observe").run(context -> {
            FleetResilience resilience = context.getBean(FleetResilience.class);
            TestPropertyValues.of("fleet.resilience.mode=enforce").applyTo((ConfigurableEnvironment) context.getEnvironment());

            context.publishEvent(new EnvironmentChangeEvent(context, Set.of("spring.application.name", "fleet.resiliences")));

            assertThat(resilience.settings().mode()).isEqualTo(ResilienceMode.OBSERVE);
        });
    }

    @Test
    void worksWithoutARegistryOrSpringCloud() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FleetResilienceAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader(EnvironmentChangeEvent.class))
                .withPropertyValues("fleet.resilience.mode=enforce")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(FleetResilience.class)
                            .doesNotHaveBean("fleetResilienceRefresher");
                    assertThat(context.getBean(FleetResilience.class).settings().mode()).isEqualTo(ResilienceMode.ENFORCE);
                    assertThat(Metrics.globalRegistry.find("fleet.resilience.requests.active").gauge()).isNotNull();
                });
    }

    /** 像 Nacos 推送那样：先改环境，再发布变化的键。 */
    private static void push(AssertableApplicationContext context, String... pairs) {
        TestPropertyValues.of(pairs).applyTo((ConfigurableEnvironment) context.getEnvironment());
        Set<String> keys = Arrays.stream(pairs).map(pair -> pair.substring(0, pair.indexOf('='))).collect(Collectors.toSet());
        context.publishEvent(new EnvironmentChangeEvent(context, keys));
    }

    private List<String> lines(Level level) {
        return logs.list.stream().filter(event -> event.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }
}
