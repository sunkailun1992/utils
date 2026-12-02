package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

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
