package com.kellen.resilience;

import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static com.kellen.resilience.ResilienceSettings.read;
import static com.kellen.resilience.ResilienceSettings.unknownKeys;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 三档开关与阈值的读取：与 Nacos 推送走同一种 YAML 解析，没加引号的 off、拼错的键名、超出范围的值都按设计稿处理。
 */
class ResilienceSettingsTest {

    /** 设计稿“开关与配置”里的整段 YAML，原样照抄（含注释）。 */
    private static final String DESIGN_YAML = """
            fleet:
              resilience:
                mode: enforce                  # off | observe | enforce
                breaker:
                  window-type: count           # count | time
                  window-size: 10              # 次数；按时间时是秒数
                  minimum-calls: 5
                  failure-rate: 50
                  open-duration: 10s
                max-concurrent-calls: 50       # 调用方，每个目标
                max-concurrent-requests: 32    # Dubbo 提供方，每个进程
                targets: {}                    # 个别目标另设，没有就不写；接口全名带点，键要写成 "[全名]"
            """;

    @Test
    void absentConfigurationMeansOff() {
        assertThat(read(environment("other: 1"))).isEqualTo(ResilienceSettings.DISABLED);
    }

    @Test
    void readsTheDesignedValues() {
        ResilienceSettings settings = read(environment(DESIGN_YAML));

        assertThat(settings.mode()).isEqualTo(ResilienceMode.ENFORCE);
        assertThat(settings.defaults()).isEqualTo(new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50));
        assertThat(settings.maxConcurrentRequests()).isEqualTo(32);
        assertThat(settings.targets()).isEmpty();
        assertThat(unknownKeys(environment(DESIGN_YAML))).isEmpty();
    }

    @Test
    void unquotedYamlOffIsOff() {
        assertThat(read(environment("fleet.resilience.mode: off")).mode()).isEqualTo(ResilienceMode.OFF);
    }

    @Test
    void aTargetOverridesOnlyWhatItSets() {
        String yaml = """
                fleet:
                  resilience:
                    mode: observe
                    targets:
                      "[com.kellen.user.UserRpcService]":
                        breaker:
                          open-duration: 30s
                """;
        ResilienceSettings settings = read(environment(yaml));

        assertThat(settings.limitsFor("com.kellen.user.UserRpcService"))
                .isEqualTo(new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(30), 50));
        assertThat(settings.limitsFor("other")).isEqualTo(settings.defaults());
        assertThat(unknownKeys(environment(yaml))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            fleet.resilience.mode                    | on
            fleet.resilience.mode                    | fast
            fleet.resilience.breaker.window-size     | 0
            fleet.resilience.breaker.window-size     | 1001
            fleet.resilience.breaker.minimum-calls   | 11
            fleet.resilience.breaker.failure-rate    | 0
            fleet.resilience.breaker.failure-rate    | 101
            fleet.resilience.breaker.failure-rate    | NaN
            fleet.resilience.breaker.open-duration   | 99ms
            fleet.resilience.breaker.open-duration   | 11m
            fleet.resilience.max-concurrent-calls    | 0
            fleet.resilience.max-concurrent-requests | 10001
            """)
    void badValuesAreRejectedByKeyNameOnly(String key, String value) {
        assertThatThrownBy(() -> read(environment(key + ": " + value)))
                .isInstanceOf(InvalidResilienceSettingsException.class)
                .hasMessageContaining(key)
                .hasMessageNotContaining(value);
    }

    @Test
    void misspelledKeysAreNamed() {
        assertThat(unknownKeys(environment("fleet.resilience.breaker.open-durration: 10s")))
                .containsExactly("fleet.resilience.breaker.open-durration");
    }

    @Test
    void aMisspelledKeyIsNamedEvenNextToABadValue() {
        String yaml = """
                fleet.resilience:
                  mode: fast
                  breaker.open-durration: 10s
                """;

        assertThat(unknownKeys(environment(yaml))).containsExactly("fleet.resilience.breaker.open-durration");
    }

    @Test
    void keysUnderATargetAreNamedWithTheTarget() {
        String badValue = """
                fleet.resilience.targets:
                  "[com.kellen.user.UserRpcService]":
                    breaker.window-size: 3
                """;
        String misspelled = """
                fleet.resilience.targets:
                  "[com.kellen.user.UserRpcService]":
                    breaker.open-durration: 30s
                """;

        assertThatThrownBy(() -> read(environment(badValue)))
                .isInstanceOf(InvalidResilienceSettingsException.class)
                .hasMessageContaining("fleet.resilience.targets[com.kellen.user.UserRpcService].breaker.minimum-calls");
        assertThat(unknownKeys(environment(misspelled)))
                .containsExactly("fleet.resilience.targets[com.kellen.user.UserRpcService].breaker.open-durration");
    }

    @Test
    void aTimeWindowMayAskForMoreCallsThanItsSeconds() {
        String yaml = """
                fleet.resilience.breaker:
                  window-type: time
                  window-size: 3
                  minimum-calls: 20
                """;

        assertThat(read(environment(yaml)).defaults())
                .isEqualTo(new Limits(WindowType.TIME, 3, 20, 50f, Duration.ofSeconds(10), 50));
    }

    private static StandardEnvironment environment(String yaml) {
        StandardEnvironment environment = new StandardEnvironment();
        try {
            new YamlPropertySourceLoader()
                    .load("nacos-push", new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)))
                    .forEach(environment.getPropertySources()::addFirst);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return environment;
    }
}
