package com.kellen.traffic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仓库里的灰度规则模板，配上服务引导配置的约定写法，放进 Spring 真实的配置加载里走一遍：缺省谁也不走灰度，填了名单就按名单；
 * 同一个服务加上 canary profile 就是灰度实例，它自己那一段压过 Nacos 模板里“我是正常实例”的缺省值。
 */
class CanaryTemplateTest {

    private static final Path TEMPLATES = Path.of("ops/nacos/DEFAULT_GROUP");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(GITHUB_[A-Z_]+)(?::([^}]*))?}");

    private static final String BASE = """
            spring:
              application:
                name: message
              profiles:
                active: ${APP_ENV:prod}
            """;

    /** 与 verify_configuration.py 的 canary_section 同一种写法，只把 nacos: 导入换成文件；谁压过谁由 Spring 决定，与从哪里导入无关。 */
    private static final String PROFILE = """
            spring:
              config:
                import:
                  - "file:%1$s/traffic-governance.yaml"
                  - "file:%1$s/canary.yaml"
            ---
            spring:
              config:
                activate:
                  on-profile: canary
              cloud:
                nacos:
                  discovery:
                    service: ${spring.application.name}-canary-${traffic.governance.canary.tag}
                    metadata:
                      "[traffic.lane]": canary
                      "[canary.tag]": ${traffic.governance.canary.tag}
            """;

    @TempDir
    private Path directory;

    @Test
    void theTemplateSendsNobodyToACanaryUntilTheEnvironmentFillsItIn() throws IOException {
        run("prod", Map.of(), environment -> {
            CanaryRules rules = CanaryRules.read(environment);
            assertThat(rules).isEqualTo(new CanaryRules(true, false, "message", "gray", CanaryTestPolicies.KEY, Set.of(), Set.of(), 0));
            assertThat(new CanaryPolicy(rules).selects("alice", "1")).isFalse();
            assertThat(CanaryRules.unknownKeys(environment)).isEmpty();
        });
    }

    @Test
    void theListsAndThePercentageComeFromTheEnvironmentFile() throws IOException {
        run("prod", Map.of("GITHUB_CANARY_SERVICES", "message, user", "GITHUB_CANARY_USERS", "Alice, bob",
                "GITHUB_CANARY_PERCENT", "10"), environment -> {
            CanaryRules rules = CanaryRules.read(environment);
            assertThat(rules.services()).containsExactlyInAnyOrder("message", "user");
            assertThat(rules.users()).containsExactlyInAnyOrder("alice", "bob");
            assertThat(rules.percent()).isEqualTo(10);
        });
    }

    @Test
    void aServiceRegistersAsANormalInstanceByDefault() throws IOException {
        run("prod", Map.of(), environment -> {
            assertThat(environment.getProperty("spring.cloud.nacos.discovery.service")).isNull();
            assertThat(metadata(environment)).containsExactlyEntriesOf(Map.of("traffic.lane", "stable"));
        });
    }

    @Test
    void theCanaryProfileTurnsTheSameServiceIntoACanaryInstance() throws IOException {
        run("prod,canary", Map.of(), environment -> {
            assertThat(environment.getProperty("spring.cloud.nacos.discovery.service")).isEqualTo("message-canary-gray");
            assertThat(metadata(environment)).containsExactlyInAnyOrderEntriesOf(Map.of("traffic.lane", "canary", "canary.tag", "gray"));
            assertThat(CanaryRules.read(environment).instance()).isTrue();
        });
    }

    private void run(String profiles, Map<String, String> values, Consumer<Environment> check) throws IOException {
        for (String dataId : new String[]{"traffic-governance.yaml", "canary.yaml"}) {
            Files.writeString(directory.resolve(dataId), render(Files.readString(TEMPLATES.resolve(dataId)), values));
        }
        Files.writeString(directory.resolve("application.yml"), BASE);
        Files.writeString(directory.resolve("application-prod.yml"), PROFILE.formatted(directory));
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.config.location=" + directory.toUri(), "APP_ENV=" + profiles)
                .run(context -> check.accept(context.getEnvironment()));
    }

    /** 照 render_nacos.py：占位符整个换成带引号的字符串，环境没给的用模板里的缺省值；没有缺省值又没给就失败。 */
    private static String render(String template, Map<String, String> values) {
        return PLACEHOLDER.matcher(template).replaceAll(match -> {
            String name = match.group(1);
            String value = "GITHUB_PERSONAL_CANARY_SIGNING_KEY".equals(name) ? CanaryTestPolicies.KEY
                    : values.getOrDefault(name, match.group(2));
            return Matcher.quoteReplacement('"' + Objects.requireNonNull(value, name) + '"');
        });
    }

    private static Map<String, String> metadata(Environment environment) {
        return Binder.get(environment)
                .bind("spring.cloud.nacos.discovery.metadata", Bindable.mapOf(String.class, String.class)).get();
    }
}
