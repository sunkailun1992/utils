package com.kellen.resilience;

import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nacos 模板按设计稿读出来：{@code traffic-governance.yaml} 的 {@code fleet.resilience}（“开关与配置”），
 * 以及 Redis 与 rag 引擎图谱请求的超时（“Redis、数据库、Keycloak 与 OpenBao”“rag”）。用各服务读配置时的同一套绑定规则读，
 * 写法错了（如 {@code 1 s}）在这里就失败。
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
