package com.kellen.security.txn;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.diagnostics.FailureAnalyzer;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用户上下文模式（设计第三期“用户上下文模式”；计划任务 4）：每次刷新从同一份环境读三个模式，RPC 与 HTTP 的实际模式按启动时模式与
 * 实时值合成；用户上下文模式不是 off 而两者有一个不是 strict 时这次不采纳、保持原值并记 ERROR；启动时不满足就启动失败。
 */
class UserContextModesTest {

    private static final String SOURCE = "nacos-fleet-security-policy";

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(UserContextModes.class);

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(logs);
        SecurityStartupModes.resetForTests();
    }

    @Test
    void nonOffNeedsEffectiveRpcAndHttpStrictInTheSameSnapshot() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("off", "strict", "strict")).run(context -> {
            UserContextModes modes = context.getBean(UserContextModes.class);

            push(context, modes("permissive", "strict", "permissive"));

            assertThat(modes.current()).isEqualTo(SecurityMode.OFF);
            assertThat(logs.list).anyMatch(event -> event.getLevel() == Level.ERROR);

            push(context, modes("permissive", "strict", "strict"));

            assertThat(modes.current()).as("同一次配置里两者都 strict 就采纳").isEqualTo(SecurityMode.PERMISSIVE);
        });
    }

    /** 启动时 HTTP 是 strict，运行中改成 off：实际模式是 permissive，不够。 */
    @Test
    void liveOffOnAStrictStartedLinkCountsAsPermissive() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("off", "strict", "strict")).run(context -> {
            push(context, modes("strict", "strict", "off"));

            assertThat(context.getBean(UserContextModes.class).current()).isEqualTo(SecurityMode.OFF);
        });
    }

    @Test
    void aJvmThatStartedRpcOffNeverTurnsUserContextOn() {
        startedWith(SecurityMode.OFF, SecurityMode.STRICT);
        runner(modes("off", "off", "strict")).run(context -> {
            push(context, modes("strict", "strict", "strict"));

            assertThat(context.getBean(UserContextModes.class).current()).isEqualTo(SecurityMode.OFF);
            assertThat(logs.list).anyMatch(event -> event.getLevel() == Level.ERROR);
        });
    }

    @Test
    void switchesLiveInEveryDirection() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("strict", "strict", "strict")).run(context -> {
            UserContextModes modes = context.getBean(UserContextModes.class);
            assertThat(modes.current()).isEqualTo(SecurityMode.STRICT);

            push(context, modes("off", "strict", "strict"));
            assertThat(modes.current()).isEqualTo(SecurityMode.OFF);

            push(context, modes("permissive", "strict", "strict"));
            assertThat(modes.current()).isEqualTo(SecurityMode.PERMISSIVE);

            push(context, modes("strict", "strict", "strict"));
            assertThat(modes.current()).isEqualTo(SecurityMode.STRICT);
        });
    }

    /** 先降传输层、忘了先关用户上下文：这次不采纳，用户上下文保持原值（比退回 off 更严），由 ERROR 提醒。 */
    @Test
    void turningOffIsAlwaysAccepted() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("strict", "strict", "strict")).run(context -> {
            UserContextModes modes = context.getBean(UserContextModes.class);

            push(context, modes("strict", "permissive", "strict"));
            assertThat(modes.current()).isEqualTo(SecurityMode.STRICT);

            push(context, modes("off", "permissive", "strict"));
            assertThat(modes.current()).as("关掉用户上下文不要求传输层").isEqualTo(SecurityMode.OFF);
        });
    }

    /**
     * Spring Cloud 只报值真正变了的键：先推用户上下文 strict（那时 HTTP 还是 permissive，不采纳），后来只推 HTTP 改成 strict，
     * 也要重读三个模式、采纳等着的值；只推 RPC 降级，也要重读并记 ERROR。
     */
    @Test
    void aTransportOnlyPushReReadsAllThreeModes() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("off", "strict", "permissive")).run(context -> {
            UserContextModes modes = context.getBean(UserContextModes.class);

            pushChanged(context, modes("strict", "strict", "permissive"), UserContextModes.KEY);
            assertThat(modes.current()).isEqualTo(SecurityMode.OFF);

            pushChanged(context, modes("strict", "strict", "strict"), "fleet.security.http.mode");
            assertThat(modes.current()).isEqualTo(SecurityMode.STRICT);

            long errors = errors();
            pushChanged(context, modes("strict", "permissive", "strict"), "fleet.security.rpc.mode");
            assertThat(modes.current()).isEqualTo(SecurityMode.STRICT);
            assertThat(errors()).isEqualTo(errors + 1);
        });
    }

    @Test
    void anUnreadableModeKeepsThePreviousValue() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("permissive", "strict", "strict")).run(context -> {
            push(context, modes("strcit", "strict", "strict"));

            assertThat(context.getBean(UserContextModes.class).current()).isEqualTo(SecurityMode.PERMISSIVE);
            assertThat(logs.list).anyMatch(event -> event.getLevel() == Level.ERROR);
            assertThat(logs.list).noneMatch(event -> event.getFormattedMessage().contains("strcit"));
        });
    }

    @Test
    void startupFailsWhenNonOffWithoutStrictTransport() {
        startedWith(SecurityMode.STRICT, SecurityMode.PERMISSIVE);
        runner(modes("strict", "strict", "permissive")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(UserContextModeException.class);

            FailureAnalysis analysis = new UserContextModeFailureAnalyzer().analyze(context.getStartupFailure());
            assertThat(analysis).isNotNull();
            assertThat(analysis.getDescription()).contains("用户上下文 strict").contains("RPC strict").contains("HTTP permissive");
            assertThat(analysis.getAction()).contains(UserContextModes.KEY);
        });
    }

    /** 本 JVM 没有记下某条链路的启动模式（那条链路的环境后处理器没运行过）：按 off 算。 */
    @Test
    void aLinkWithoutAStartupModeCountsAsOff() {
        startedWith(SecurityMode.STRICT, null);
        runner(modes("permissive", "strict", "strict")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(new UserContextModeFailureAnalyzer().analyze(context.getStartupFailure()).getDescription())
                    .contains("HTTP off");
        });
    }

    @Test
    void startupFailsOnAnUnreadableMode() {
        startedWith(SecurityMode.STRICT, SecurityMode.STRICT);
        runner(modes("on", "strict", "strict")).run(context -> {
            assertThat(context).hasFailed();
            FailureAnalysis analysis = new UserContextModeFailureAnalyzer().analyze(context.getStartupFailure());
            assertThat(analysis.getDescription()).contains(UserContextModes.KEY).doesNotContain("\"on\"");
            assertThat(analysis.getAction()).contains("off").contains("permissive").contains("strict");
        });
    }

    @Test
    void offStartsWithoutAnyTransportRequirement() {
        runner(modes("off", "off", "off")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(UserContextModes.class).current()).isEqualTo(SecurityMode.OFF);
        });
    }

    @Test
    void failureAnalyzerIsRegisteredForSpringBoot() {
        SpringFactoriesLoader.ArgumentResolver arguments = SpringFactoriesLoader.ArgumentResolver
                .of(BeanFactory.class, new DefaultListableBeanFactory()).and(Environment.class, new StandardEnvironment());
        assertThat(SpringFactoriesLoader.forDefaultResourceLocation().load(FailureAnalyzer.class, arguments))
                .hasAtLeastOneElementOfType(UserContextModeFailureAnalyzer.class);
    }

    private static void startedWith(SecurityMode rpc, SecurityMode http) {
        if (rpc != null) {
            SecurityStartupModes.record("rpc", rpc);
        }
        if (http != null) {
            SecurityStartupModes.record("http", http);
        }
    }

    private static ApplicationContextRunner runner(Map<String, Object> initial) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FleetUserContextAutoConfiguration.class))
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource(SOURCE, initial)));
    }

    private static Map<String, Object> modes(String userContext, String rpc, String http) {
        Map<String, Object> modes = new LinkedHashMap<>();
        modes.put("fleet.security.user-context.mode", userContext);
        modes.put("fleet.security.rpc.mode", rpc);
        modes.put("fleet.security.http.mode", http);
        return modes;
    }

    private long errors() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.ERROR).count();
    }

    /** 换掉属性源，只报给定的键变了。 */
    private static void pushChanged(AssertableApplicationContext context, Map<String, Object> modes, String... changed) {
        context.getEnvironment().getPropertySources().replace(SOURCE, new MapPropertySource(SOURCE, modes));
        context.publishEvent(new EnvironmentChangeEvent(context.getSourceApplicationContext(), Set.of(changed)));
    }

    /** 等同 Nacos 推送：换掉属性源，再按变化的键发布 {@link EnvironmentChangeEvent}。 */
    private static void push(AssertableApplicationContext context, Map<String, Object> modes) {
        MapPropertySource previous = (MapPropertySource) context.getEnvironment().getPropertySources().get(SOURCE);
        Set<String> changed = new HashSet<>(previous.getSource().keySet());
        changed.addAll(modes.keySet());
        context.getEnvironment().getPropertySources().replace(SOURCE, new MapPropertySource(SOURCE, modes));
        context.publishEvent(new EnvironmentChangeEvent(context.getSourceApplicationContext(), changed));
    }
}
