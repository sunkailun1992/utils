package com.kellen.resilience;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.logging.LogLevel;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nacos 模板按设计稿读出来：{@code traffic-governance.yaml} 的 {@code fleet.resilience}（“开关与配置”），
 * 以及 Redis 与 rag 引擎图谱请求的超时（“Redis、数据库、Keycloak 与 OpenBao”“rag”）。用各服务读配置时的同一套绑定规则读，
 * 写法错了（如 {@code 1 s}）在这里就失败。{@code logging.yml} 的日志级别也这样读，再看限流用的 Redis 出错时哪些日志器还出得了声。
 */
class ResilienceTemplateTest {

    private static final String TEMPLATES = "ops/github-dev/nacos/DEFAULT_GROUP/";

    @Test
    void deployedTemplateReadsAsTheDesignSays() throws IOException {
        StandardEnvironment environment = template("traffic-governance.yaml");

        ResilienceSettings settings = ResilienceSettings.read(environment);

        // 上线先用 observe 核对过没有达到阈值的记录，2026-12-23 起模板是 enforce；要退档改 Nacos 里的值，不改这里
        assertThat(settings.mode()).isEqualTo(ResilienceMode.ENFORCE);
        assertThat(settings.defaults()).isEqualTo(new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50));
        assertThat(settings.maxConcurrentRequests()).isEqualTo(32);
        assertThat(settings.targets()).isEmpty();
        assertThat(ResilienceSettings.unknownKeys(environment)).isEmpty();
    }

    @Test
    void redisAndRagEngineTimeoutsAreTheDesignedOnes() throws IOException {
        Binder redis = Binder.get(template("redis.yaml"));
        Binder rag = Binder.get(template("rag-spring.yaml"));

        assertThat(redis.bind("spring.data.redis.timeout", Duration.class).get()).isEqualTo(Duration.ofSeconds(1));
        assertThat(redis.bind("spring.data.redis.connect-timeout", Duration.class).get()).isEqualTo(Duration.ofSeconds(2));
        // 比网关缺省的 9 秒短，页面看得到 rag 自己的提示
        assertThat(rag.bind("rag.engine.graph-timeout-millis", Integer.class).get()).isEqualTo(7000);
    }

    @Test
    void redisOutageKeepsTheGatewayWarningWithoutTheOfficialStackTrace() throws IOException {
        LoggerContext loggers = loggersLeveledBy("logging.yml");

        // 官方 RedisRateLimiter 的日志器随子类取名；Redis 出错时它每个请求记一条 ERROR，带整段堆栈和 Redis 地址
        assertThat(loggers.getLogger("com.kellen.config.resilience.FailClosedRedisRateLimiter").isErrorEnabled()).isFalse();
        // 只关这一个类：同一个包里 GatewayErrorHandler 的“回 503”那行 WARN 留着，原因靠它和计数、告警看
        assertThat(loggers.getLogger("com.kellen.config.resilience.GatewayErrorHandler").isWarnEnabled()).isTrue();
    }

    /** 一套独立的 Logback 日志器，级别按模板的 {@code logging.level} 设好：键和值照 Spring Boot 启动时的绑定读，再按级别名设到 Logback 上。 */
    private static LoggerContext loggersLeveledBy(String name) throws IOException {
        LoggerContext loggers = new LoggerContext();
        Binder.get(template(name)).bind("logging.level", Bindable.mapOf(String.class, LogLevel.class)).get()
                .forEach((logger, level) -> loggers.getLogger(logger).setLevel(Level.valueOf(level.name())));
        return loggers;
    }

    /** 只有这一个模板的环境：去掉系统属性与环境变量，结果只由模板决定。 */
    private static StandardEnvironment template(String name) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        new YamlPropertySourceLoader().load(name, new FileSystemResource(TEMPLATES + name))
                .forEach(environment.getPropertySources()::addLast);
        return environment;
    }
}
