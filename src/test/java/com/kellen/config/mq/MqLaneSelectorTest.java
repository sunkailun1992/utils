package com.kellen.config.mq;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.mq.MqHeaders;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.SelectorType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 灰度消息怎么标、归谁收：灰度实例换消费组、只收本标签的消息；正常实例收全部，其中归灰度实例的留给它。
 */
class MqLaneSelectorTest {

    private static final String CANARY_CONDITION = "(fleet_lane = 'canary' AND fleet_canary_tag = 'gray')";

    private final MqLaneSelector stable = new MqLaneSelector(CanaryTestPolicies.stable("message", "message"));

    private final MqLaneSelector canary = new MqLaneSelector(CanaryTestPolicies.canary("message"));

    @AfterEach
    void clearContext() {
        CanaryContext.clear();
    }

    @Test
    void onlyTheCanaryInstanceUsesAnotherGroup() {
        assertThat(stable.consumerGroup("g")).isEqualTo("g");
        assertThat(canary.consumerGroup("g")).isEqualTo("g-canary-gray");
    }

    @Test
    void theCanarySubscriptionKeepsTheListenersOwnFilter() {
        assertThat(canary.canarySubscription(SelectorType.TAG, " * ")).isEqualTo(CANARY_CONDITION);
        assertThat(canary.canarySubscription(SelectorType.TAG, "")).isEqualTo(CANARY_CONDITION);
        assertThat(canary.canarySubscription(SelectorType.TAG, "a || b"))
                .isEqualTo("(TAGS IN ('a', 'b')) AND " + CANARY_CONDITION);
        assertThat(canary.canarySubscription(SelectorType.SQL92, "amount > 10"))
                .isEqualTo("(amount > 10) AND " + CANARY_CONDITION);
    }

    @Test
    void applyingItTwiceChangesNothing() {
        assertThat(canary.consumerGroup("g-canary-gray")).isEqualTo("g-canary-gray");
        String once = canary.canarySubscription(SelectorType.SQL92, "amount > 10");
        assertThat(canary.canarySubscription(SelectorType.SQL92, once)).isEqualTo(once);
    }

    /** 灰度请求在正常实例上发出的消息也算灰度的；不在请求里时看本实例。 */
    @Test
    void outgoingMessagesFollowTheRequestThenTheInstance() {
        assertThat(stable.outgoing()).isNull();
        assertThat(canary.outgoing()).isEqualTo(CanaryTestPolicies.MARKED);

        CanaryContext.set(CanaryTestPolicies.MARKED);
        assertThat(stable.outgoing()).isEqualTo(CanaryTestPolicies.MARKED);
    }

    /** 标签换过以后，旧标签的消息当普通消息处理。 */
    @Test
    void onlyTheCurrentTagMarksAnIncomingMessage() {
        assertThat(stable.incoming(message("canary", "gray"))).isEqualTo(CanaryTestPolicies.MARKED);
        assertThat(stable.incoming(message("canary", "previous"))).isNull();
        assertThat(stable.incoming(message("canary", null))).isNull();
        assertThat(stable.incoming(message("stable", null))).isNull();
        assertThat(stable.incoming(message(null, null))).isNull();
    }

    @Test
    void canaryMessagesAreLeftToTheCanaryInstanceOfThisService() {
        assertThat(stable.leftToCanary(message("canary", "gray"))).isTrue();
        assertThat(stable.leftToCanary(message("canary", "previous"))).isFalse();
        assertThat(stable.leftToCanary(message("stable", null))).isFalse();
        assertThat(stable.leftToCanary(message(null, null))).isFalse();
    }

    /** 本服务没有灰度实例时灰度消息由正常实例收；服务清单推送后，下一条消息就按新的判断。 */
    @Test
    void withoutACanaryInstanceTheStableInstanceTakesEverything() {
        CanaryPolicy policy = CanaryTestPolicies.stable("message", "user");
        MqLaneSelector lanes = new MqLaneSelector(policy);
        assertThat(lanes.leftToCanary(message("canary", "gray"))).isFalse();

        policy.apply(CanaryTestPolicies.rules("message", false, Set.of("message")));
        assertThat(lanes.leftToCanary(message("canary", "gray"))).isTrue();
    }

    /** 正常实例处理失败、等着重投的消息一直归它：灰度实例的消费组不会再收到，留给灰度实例就丢了。 */
    @Test
    void aMessageTheStableInstanceFailedOnStaysWithIt() {
        MessageExt retried = message("canary", "gray");
        retried.setReconsumeTimes(1);

        assertThat(stable.leftToCanary(retried)).isFalse();
    }

    private static MessageExt message(String lane, String tag) {
        MessageExt message = new MessageExt();
        message.setTopic("github-dev-utils-test-topic");
        message.setBody("body".getBytes(StandardCharsets.UTF_8));
        if (lane != null) {
            message.putUserProperty(MqHeaders.LANE, lane);
        }
        if (tag != null) {
            message.putUserProperty(MqHeaders.CANARY_TAG, tag);
        }
        return message;
    }
}
