package com.kellen.traffic;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 路由凭据：改一个字符、换一把钥匙、过期或有效期超过上限都不认。
 */
class CanaryGrantTest {

    private static final Instant NOW = Instant.parse("2026-12-27T00:00:00Z");

    private static final String KEY = CanaryRulesTest.KEY;

    @Test
    void roundTrips() {
        String token = CanaryGrant.issue("message", "gray", NOW.plusSeconds(45), KEY);

        assertThat(CanaryGrant.verify(token, KEY, NOW)).isEqualTo(new CanaryGrant("message", "gray", NOW.plusSeconds(45)));
    }

    @Test
    void anyChangedPartIsRejected() {
        String token = CanaryGrant.issue("message", "gray", NOW.plusSeconds(45), KEY);
        byte[] other = new byte[32];
        other[0] = 1;

        assertThat(CanaryGrant.verify(token.replace("message", "messagf"), KEY, NOW)).isNull();
        assertThat(CanaryGrant.verify(token.replace("gray", "blue"), KEY, NOW)).isNull();
        assertThat(CanaryGrant.verify(token.substring(0, token.length() - 2) + "AA", KEY, NOW)).isNull();
        assertThat(CanaryGrant.verify(token + ".x", KEY, NOW)).isNull();
        assertThat(CanaryGrant.verify(token, Base64.getUrlEncoder().withoutPadding().encodeToString(other), NOW)).isNull();
    }

    @Test
    void lifetimeIsBoundedOnBothSides() {
        String token = CanaryGrant.issue("message", "gray", NOW.plusSeconds(60), KEY);

        assertThat(CanaryGrant.verify(token, KEY, NOW)).isNotNull();
        assertThat(CanaryGrant.verify(token, KEY, NOW.plusSeconds(60))).as("到期那一刻").isNull();
        assertThat(CanaryGrant.verify(token, KEY, NOW.minusSeconds(1))).as("超过 60 秒的不认").isNull();
    }

    @Test
    void theStableTagAndBadLabelsCannotBeSigned() {
        assertThatThrownBy(() -> CanaryGrant.issue("message", "stable", NOW.plusSeconds(45), KEY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanaryGrant.issue("Message", "gray", NOW.plusSeconds(45), KEY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanaryGrant.issue("message", "gray", NOW.plusSeconds(45), "short"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
