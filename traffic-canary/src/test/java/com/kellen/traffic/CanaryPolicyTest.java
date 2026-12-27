package com.kellen.traffic;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 谁走灰度、下一跳去哪、别人递来的凭据认不认，都由这一个类回答。
 */
class CanaryPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-27T00:00:00Z");

    private static final String KEY = CanaryRulesTest.KEY;

    @AfterEach
    void clearContext() {
        CanaryContext.clear();
    }

    @Test
    void listedLoginNamesAreSelected() {
        CanaryPolicy policy = policy(rules("gateway", false, Set.of("message"), Set.of("alice"), 0));

        assertThat(policy.selects("alice", "id-1")).isTrue();
        assertThat(policy.selects(" Alice ", "id-1")).isTrue();
        assertThat(policy.selects("bob", "id-2")).isFalse();
        assertThat(policy.selects(null, null)).as("没登录").isFalse();
    }

    /** 同一个人每次结果一样；名单之外按比例，大致符合设的百分比。 */
    @Test
    void theRestAreSelectedByAStablePercentage() {
        CanaryPolicy tenPercent = policy(rules("gateway", false, Set.of("message"), Set.of(), 10));
        CanaryPolicy thirtyPercent = policy(rules("gateway", false, Set.of("message"), Set.of(), 30));
        Set<String> subjects = IntStream.range(0, 20_000).mapToObj(i -> new UUID(0x9E3779B97F4A7C15L * i, i).toString())
                .collect(java.util.stream.Collectors.toSet());

        long ten = subjects.stream().filter(id -> tenPercent.selects("someone", id)).count();
        assertThat(ten).isBetween(1_800L, 2_200L);
        assertThat(subjects.stream().filter(id -> tenPercent.selects("someone", id)))
                .as("调大比例时，原来在灰度的人还在灰度").allMatch(id -> thirtyPercent.selects("someone", id));
        assertThat(subjects).allMatch(id -> tenPercent.selects("someone", id) == tenPercent.selects("renamed", id));
    }

    @Test
    void zeroAndHundredPercentAreExact() {
        CanaryPolicy none = policy(rules("gateway", false, Set.of("message"), Set.of(), 0));
        CanaryPolicy all = policy(rules("gateway", false, Set.of("message"), Set.of(), 100));

        IntStream.range(0, 500).mapToObj(i -> "id-" + i).forEach(id -> {
            assertThat(none.selects("someone", id)).isFalse();
            assertThat(all.selects("someone", id)).isTrue();
        });
        assertThat(all.selects(null, null)).as("没登录的不参加比例").isFalse();
    }

    @Test
    void nobodyIsSelectedWhenSwitchedOffOrNoServiceHasACanary() {
        CanaryRules off = new CanaryRules(false, false, "gateway", "gray", KEY, Set.of("message"), Set.of("alice"), 100);
        CanaryPolicy noCanary = policy(rules("gateway", false, Set.of(), Set.of("alice"), 100));

        assertThat(policy(off).selects("alice", "id-1")).isFalse();
        assertThat(noCanary.selects("alice", "id-1")).isFalse();
    }

    @Test
    void aNormalRequestGoesToTheNormalInstanceWithoutAGrant() {
        CanaryRoute route = policy(rules("gateway", false, Set.of("message"), Set.of(), 0)).route("message");

        assertThat(route.canary()).isFalse();
        assertThat(route.discoveryName()).isEqualTo("message");
        assertThat(route.lane()).isEqualTo("stable");
        assertThat(route.token()).isNull();
    }

    @Test
    void aCanaryRequestGoesToTheCanaryInstanceWithAGrantForThatService() {
        CanaryContext.set(new CanaryContext.Snapshot("gray"));

        CanaryRoute route = policy(rules("gateway", false, Set.of("message"), Set.of(), 0)).route("message");

        assertThat(route.canary()).isTrue();
        assertThat(route.discoveryName()).isEqualTo("message-canary-gray");
        assertThat(route.lane()).isEqualTo("gray");
        assertThat(CanaryGrant.verify(route.token(), KEY, NOW))
                .isEqualTo(new CanaryGrant("message", "gray", NOW.plusSeconds(45)));
    }

    /** 目标没有灰度实例时去正常实例，但标记照样带上，再往下一跳还能回到灰度。 */
    @Test
    void theMarkSurvivesAServiceWithoutACanary() {
        CanaryPolicy gateway = policy(rules("gateway", false, Set.of("user"), Set.of(), 0));
        CanaryRoute toMessage = gateway.route("message", new CanaryContext.Snapshot("gray"));
        assertThat(toMessage.canary()).isFalse();
        assertThat(toMessage.discoveryName()).isEqualTo("message");
        assertThat(toMessage.lane()).isEqualTo("stable");

        CanaryPolicy message = policy(rules("message", false, Set.of("user"), Set.of(), 0));
        CanaryContext.Snapshot received = message.verify(toMessage.token());

        assertThat(received).isEqualTo(new CanaryContext.Snapshot("gray"));
        assertThat(message.route("user", received).discoveryName()).isEqualTo("user-canary-gray");
    }

    @Test
    void onlyAGrantForThisServiceAndTagIsAccepted() {
        CanaryPolicy message = policy(rules("message", true, Set.of("message"), Set.of(), 0));
        Instant expiry = NOW.plusSeconds(45);

        assertThat(message.verify(CanaryGrant.issue("message", "gray", expiry, KEY))).isNotNull();
        assertThat(message.verify(CanaryGrant.issue("user", "gray", expiry, KEY))).as("给别的服务的").isNull();
        assertThat(message.verify(CanaryGrant.issue("message", "blue", expiry, KEY))).as("别的标签").isNull();
        assertThat(message.verify(CanaryGrant.issue("message", "gray", NOW, KEY))).as("已过期").isNull();
        assertThat(message.verify("garbage")).isNull();
        assertThat(message.verify(null)).isNull();
    }

    /** 没有密钥等于没有灰度：不认凭据，也不签。 */
    @Test
    void withoutAKeyThereIsNoCanary() {
        CanaryPolicy policy = policy(CanaryRules.off("message"));

        assertThat(policy.verify(CanaryGrant.issue("message", "gray", NOW.plusSeconds(45), KEY))).isNull();
        CanaryRoute route = policy.route("user", new CanaryContext.Snapshot("gray"));
        assertThat(route.canary()).isFalse();
        assertThat(route.token()).isNull();
    }

    /** 总开关关着时标签可以留空，这时签不出凭据：在路上的灰度请求改去正常实例，不报错。 */
    @Test
    void withoutATagRequestsAlreadyMarkedGoToTheNormalInstance() {
        CanaryPolicy policy = policy(new CanaryRules(false, false, "message", "", KEY, Set.of("user"), Set.of(), 0));

        CanaryRoute route = policy.route("user", new CanaryContext.Snapshot("gray"));

        assertThat(route.canary()).isFalse();
        assertThat(route.token()).isNull();
    }

    /** 关掉总开关只是不再有新的灰度请求，正在路上的照样走完。 */
    @Test
    void requestsAlreadyMarkedFinishAfterTheSwitchIsTurnedOff() {
        CanaryPolicy message = policy(new CanaryRules(false, false, "message", "gray", KEY, Set.of("user"), Set.of(), 0));

        CanaryContext.Snapshot received = message.verify(CanaryGrant.issue("message", "gray", NOW.plusSeconds(30), KEY));

        assertThat(received).isNotNull();
        assertThat(message.route("user", received).discoveryName()).isEqualTo("user-canary-gray");
    }

    /** 灰度实例自己发起的活（取公钥、后台任务）也属于灰度；正常实例没有。 */
    @Test
    void onlyACanaryInstanceHasALaneOfItsOwn() {
        assertThat(policy(rules("message", true, Set.of("message"), Set.of(), 0)).ownLane())
                .isEqualTo(new CanaryContext.Snapshot("gray"));
        assertThat(policy(rules("message", false, Set.of("message"), Set.of(), 0)).ownLane()).isNull();
    }

    @Test
    void newRulesReplaceTheOldOnesAtOnce() {
        CanaryPolicy policy = policy(rules("gateway", false, Set.of("message"), Set.of("alice"), 0));
        assertThat(policy.selects("alice", "id-1")).isTrue();

        policy.apply(rules("gateway", false, Set.of("message"), Set.of(), 0));

        assertThat(policy.selects("alice", "id-1")).isFalse();
    }

    private static CanaryRules rules(String service, boolean instance, Set<String> services, Set<String> users, int percent) {
        return new CanaryRules(true, instance, service, "gray", KEY, services, users, percent);
    }

    private static CanaryPolicy policy(CanaryRules rules) {
        return new CanaryPolicy(rules, Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
