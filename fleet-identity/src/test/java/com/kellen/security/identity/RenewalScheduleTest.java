package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 续期时机照 step CLI：寿命过 2/3 时续期，再提前寿命 1/20 以内的随机抖动（设计第一期第 2 节）。
 */
class RenewalScheduleTest {

    @Test
    void renewsAtTwoThirdsMinusAtMostOneTwentiethOfTheLifetime() {
        Instant notBefore = Instant.parse("2026-12-01T00:00:00Z");
        Instant notAfter = notBefore.plus(Duration.ofHours(24));
        assertThat(RenewalSchedule.nextRenewal(notBefore, notAfter, fixed(0.0))).isEqualTo(notBefore.plus(Duration.ofHours(16)));
        assertThat(RenewalSchedule.nextRenewal(notBefore, notAfter, fixed(0.999999)))
                .isAfter(notBefore.plus(Duration.ofMinutes(16 * 60 - 72)))
                .isBefore(notBefore.plus(Duration.ofMinutes(16 * 60 - 71)));
        assertThat(RenewalSchedule.RETRY_INTERVAL).isEqualTo(Duration.ofMinutes(1));
    }

    /**
     * 服务镜像里的 JRE 没有 {@code jdk.random} 模块：2026-12-25 端到端流水线里 user 启动时报
     * {@code No implementation of the random number generator algorithm "L32X64MixRandom" is available}。
     * 把子进程的可见模块限制成 {@code java.se} 再取随机源，等于在那样的运行时上跑。
     */
    @Test
    void theJitterSourceWorksOnARuntimeWithoutTheJdkRandomModule() throws Exception {
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--limit-modules", "java.se",
                "-cp", System.getProperty("java.class.path"),
                JitterSourceProbe.class.getName())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        assertThat(output).contains("jitter ok");
    }

    static RandomGenerator fixed(double value) {
        return new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0L;
            }

            @Override
            public double nextDouble() {
                return value;
            }
        };
    }
}
