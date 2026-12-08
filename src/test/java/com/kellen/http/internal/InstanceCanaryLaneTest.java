package com.kellen.http.internal;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 本实例所在的灰度泳道（任务 18 取舍）：灰度开启且配了 HTTP 标签才在泳道里；泳道实例的快照是一张发给自己、标签为本泳道、
 * 30 秒到期的授权，签不出来就失败。
 */
class InstanceCanaryLaneTest {

    private static final String KEY = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("instance-canary-lane-test-key-32".getBytes(StandardCharsets.US_ASCII));

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T06:00:00Z"), ZoneOffset.UTC);

    private final MockEnvironment environment = new MockEnvironment().withProperty("spring.application.name", "ai")
            .withProperty("traffic.governance.canary.signing-key", KEY);

    @Test
    void aStableInstanceHasNoLane() {
        assertThat(new InstanceCanaryLane(environment, CLOCK).snapshot()).isNull();
    }

    @Test
    void aTagWithoutTheCanaryEnabledIsStillStable() {
        environment.setProperty("traffic.governance.canary.http-tag", "kellen-local");

        assertThat(new InstanceCanaryLane(environment, CLOCK).snapshot()).isNull();
    }

    @Test
    void aLaneInstanceGetsAShortGrantForItselfInItsLane() {
        lane("kellen-local");

        CanaryContext.Snapshot snapshot = new InstanceCanaryLane(environment, CLOCK).snapshot();

        assertThat(snapshot.grant()).isEqualTo(new CanaryGrant("ai", "kellen-local", CLOCK.instant().plusSeconds(30)));
        assertThat(CanaryGrant.verify(snapshot.token(), KEY, CLOCK.instant())).as("令牌与快照里的授权一致").isEqualTo(snapshot.grant());
    }

    @Test
    void aLaneInstanceThatCannotSignFails() {
        lane("kellen-local");
        environment.setProperty("traffic.governance.canary.signing-key", "not-a-key");

        assertThatThrownBy(() -> new InstanceCanaryLane(environment, CLOCK).snapshot()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kellen-local");
    }

    private void lane(String tag) {
        environment.setProperty("traffic.governance.canary.enabled", "true");
        environment.setProperty("traffic.governance.canary.http-tag", tag);
    }
}
