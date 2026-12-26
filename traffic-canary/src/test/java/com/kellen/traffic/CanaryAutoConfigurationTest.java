package com.kellen.traffic;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动配置与热刷新：改 Nacos 不用重启就生效；不合法的推送保留旧规则；日志里没有密钥和登录名。
 */
class CanaryAutoConfigurationTest {

    private static final String PREFIX = "traffic.governance.canary.";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CanaryAutoConfiguration.class))
            .withPropertyValues("spring.application.name=message");

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(CanaryAutoConfiguration.class);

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
        withRules(rules()).run(context -> {
            CanaryPolicy policy = context.getBean("canaryPolicy", CanaryPolicy.class);
            assertThat(policy.selects("alice", "id-1")).isFalse();

            Map<String, Object> next = rules();
            next.put(PREFIX + "services[0]", "message");
            next.put(PREFIX + "users[0]", "alice");
            push(context, next);

            assertThat(policy.selects("alice", "id-1")).isTrue();
        });
    }

    /** 运维把名单整行删掉（不是写成空列表）时，也要立刻全部回到正常：旧名单不能留在内存里。 */
    @Test
    void removingTheWholeListTurnsEveryoneBackToNormal() {
        Map<String, Object> before = rules();
        before.put(PREFIX + "services[0]", "message");
        before.put(PREFIX + "users[0]", "alice");
        before.put(PREFIX + "users[1]", "bob");
        withRules(before).run(context -> {
            CanaryPolicy policy = context.getBean(CanaryPolicy.class);
            assertThat(policy.selects("alice", "id-1")).isTrue();

            Map<String, Object> after = rules();
            after.put(PREFIX + "services[0]", "message");
            push(context, after);

            assertThat(policy.selects("alice", "id-1")).isFalse();
            assertThat(policy.selects("bob", "id-2")).isFalse();
            assertThat(policy.rules().services()).containsExactly("message");
        });
    }

    @Test
    void aBadPushKeepsTheOldRules() {
        Map<String, Object> before = rules();
        before.put(PREFIX + "services[0]", "message");
        before.put(PREFIX + "users[0]", "alice");
        withRules(before).run(context -> {
            CanaryPolicy policy = context.getBean(CanaryPolicy.class);
            CanaryRules old = policy.rules();

            Map<String, Object> broken = rules();
            broken.put(PREFIX + "percent", "730");
            push(context, broken);

            assertThat(policy.rules()).isSameAs(old);
            assertThat(lines(Level.ERROR)).singleElement().asString().contains(PREFIX + "percent").doesNotContain("730");
        });
    }

    @Test
    void aNormalInstanceStartsWithoutCanaryWhenTheRulesAreBroken() {
        Map<String, Object> broken = rules();
        broken.put(PREFIX + "signing-key", "not-a-key");
        withRules(broken).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(CanaryPolicy.class).rules()).isEqualTo(CanaryRules.off("message"));
            assertThat(lines(Level.ERROR)).singleElement().asString().contains(PREFIX + "signing-key")
                    .doesNotContain("not-a-key");
        });
    }

    /** 灰度实例按关闭启动会把灰度请求全拒掉，还占着注册名；不如直接起不来，让人马上看到。 */
    @Test
    void aCanaryInstanceRefusesToStartWithBrokenRules() {
        Map<String, Object> broken = rules();
        broken.put(PREFIX + "signing-key", "not-a-key");
        withRules(broken).withPropertyValues("spring.cloud.nacos.discovery.metadata.[traffic.lane]=canary").run(context ->
                assertThat(context).getFailure().rootCause().isInstanceOf(InvalidCanaryRulesException.class)
                        .hasMessageContaining(PREFIX + "signing-key"));
    }

    @Test
    void misspelledKeysAreWarnedAbout() {
        Map<String, Object> misspelled = rules();
        misspelled.put(PREFIX + "user[0]", "alice");
        withRules(misspelled).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(lines(Level.WARN)).singleElement().asString().contains(PREFIX + "user").doesNotContain("alice");
        });
    }

    @Test
    void unrelatedPushesAreIgnored() {
        withRules(rules()).run(context -> {
            CanaryRules before = context.getBean(CanaryPolicy.class).rules();
            Map<String, Object> next = rules();
            next.put(PREFIX + "percent", "50");
            source(context).putAll(next);

            context.publishEvent(new EnvironmentChangeEvent(context, Set.of("traffic.governance.enabled")));

            assertThat(context.getBean(CanaryPolicy.class).rules()).isSameAs(before);
        });
    }

    @Test
    void neitherTheKeyNorTheLoginNamesReachTheLog() {
        withRules(rules()).run(context -> {
            Map<String, Object> next = rules();
            next.put(PREFIX + "services[0]", "message");
            next.put(PREFIX + "users[0]", "alice");
            push(context, next);

            assertThat(lines(Level.INFO)).hasSize(2).noneMatch(line -> line.contains("alice"))
                    .noneMatch(line -> line.contains(CanaryRulesTest.KEY));
            assertThat(lines(Level.INFO)).last().asString().contains("名单 1 人", "message");
        });
    }

    @Test
    void worksWithoutSpringCloud() {
        withRules(rules()).withClassLoader(new FilteredClassLoader(EnvironmentChangeEvent.class)).run(context ->
                assertThat(context).hasNotFailed().hasSingleBean(CanaryPolicy.class).doesNotHaveBean("canaryRulesRefresher"));
    }

    private ApplicationContextRunner withRules(Map<String, Object> values) {
        return runner.withInitializer(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("nacos:canary.yaml", new HashMap<>(values))));
    }

    /** 像 Nacos 推送那样：整份换掉那一个配置源，再发布有变化的键（含被删掉的）。 */
    private static void push(AssertableApplicationContext context, Map<String, Object> next) {
        Map<String, Object> source = source(context);
        Set<String> changed = new TreeSet<>(source.keySet());
        changed.addAll(next.keySet());
        changed.removeIf(key -> source.containsKey(key) && source.get(key).equals(next.get(key)));
        source.clear();
        source.putAll(next);
        context.publishEvent(new EnvironmentChangeEvent(context, changed));
    }

    private static Map<String, Object> source(AssertableApplicationContext context) {
        return ((MapPropertySource) ((ConfigurableEnvironment) context.getEnvironment()).getPropertySources()
                .get("nacos:canary.yaml")).getSource();
    }

    private static Map<String, Object> rules() {
        Map<String, Object> values = new HashMap<>();
        values.put(PREFIX + "enabled", "true");
        values.put(PREFIX + "tag", "gray");
        values.put(PREFIX + "signing-key", CanaryRulesTest.KEY);
        return values;
    }

    private List<String> lines(Level level) {
        return logs.list.stream().filter(event -> event.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }
}
