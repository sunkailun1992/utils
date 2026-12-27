package com.kellen.config.mq;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryRules;
import com.kellen.utils.mq.MqHeaders;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.SelectorType;

import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * 灰度消息怎么标、归谁收（阿里 MSE 消息灰度的做法：灰度消费者另用一个消费组；消费方没有灰度实例时由正常实例收）。
 *
 * <ul>
 *     <li>发送：灰度请求发出的，和灰度实例自己发起的，都带灰度标签；</li>
 *     <li>灰度实例：消费组名加 {@code -canary-<标签>}，订阅改成只收本标签的消息；</li>
 *     <li>正常实例：消费组名与订阅都不变，收到归灰度实例的消息就跳过。有灰度实例的服务清单能随时换，所以收到时才判断，不写进订阅。</li>
 * </ul>
 *
 * <p>正常实例处理失败、等着重投的消息一直归它自己：清单换了也不跳过，否则就没有人再处理。清单刚换的那一小会儿，同一条消息
 * 可能两边都收到（消费方本来就要幂等）；照灰度规范写的先后开关，就不会两边都不收。灰度实例的订阅是 SQL92，broker 须开
 * {@code enablePropertyFilter}。</p>
 */
public final class MqLaneSelector {

    /** 灰度规则。 */
    private final CanaryPolicy canaryPolicy;

    /**
     * 创建选择器。
     *
     * @param canaryPolicy 灰度规则
     */
    public MqLaneSelector(CanaryPolicy canaryPolicy) {
        this.canaryPolicy = canaryPolicy;
    }

    /**
     * 当前线程发出的消息带的灰度标记：在灰度请求里用请求的，否则灰度实例用自己的。
     *
     * @return 灰度标记；普通消息为 null
     */
    public CanaryContext.Snapshot outgoing() {
        CanaryContext.Snapshot request = CanaryContext.get();
        return request != null ? request : canaryPolicy.ownLane();
    }

    /**
     * 收到的消息上的灰度标记。
     *
     * @param message 收到的消息
     * @return 灰度标记；普通消息，或带的是已经换掉的旧标签，返回 null
     */
    CanaryContext.Snapshot incoming(Message message) {
        CanaryRules rules = canaryPolicy.rules();
        return marked(rules, message) ? new CanaryContext.Snapshot(rules.tag()) : null;
    }

    /**
     * 正常实例收到的这条消息，是不是该留给本服务的灰度实例。
     *
     * @param message 收到的消息
     * @return 本服务有灰度实例，这是灰度消息，而且不是本实例处理失败后重投回来的
     */
    boolean leftToCanary(MessageExt message) {
        CanaryRules rules = canaryPolicy.rules();
        return message.getReconsumeTimes() == 0 && rules.hasCanary(rules.service()) && marked(rules, message);
    }

    /**
     * 本实例用的消费组名。
     *
     * @param original 配置里的消费组名
     * @return 正常实例原样返回；灰度实例加后缀，已带后缀的不再加
     */
    String consumerGroup(String original) {
        CanaryContext.Snapshot own = canaryPolicy.ownLane();
        if (own == null) {
            return original;
        }
        String suffix = "-" + CanaryRules.CANARY_LANE + "-" + own.tag();
        return original.endsWith(suffix) ? original : original + suffix;
    }

    /**
     * 灰度实例用的 SQL92 订阅表达式：监听器原有的过滤条件，加上“只收本标签的消息”。
     *
     * @param originalType       监听器原有的选择器类型
     * @param originalExpression 监听器原有的表达式（tag 写法如 {@code a || b}，{@code *} 表示全部）
     * @return SQL92 表达式；已经合并过的原样返回
     */
    String canarySubscription(SelectorType originalType, String originalExpression) {
        String condition = "(" + MqHeaders.LANE + " = '" + CanaryRules.CANARY_LANE + "' AND "
                + MqHeaders.CANARY_TAG + " = '" + canaryPolicy.rules().tag() + "')";
        String expression = originalExpression == null ? "" : originalExpression.trim();
        if (expression.isEmpty() || "*".equals(expression)) {
            return condition;
        }
        if (originalType == SelectorType.SQL92) {
            return expression.endsWith(condition) ? expression : "(" + expression + ") AND " + condition;
        }
        String tags = Arrays.stream(expression.split("\\|\\|"))
                .map(String::trim)
                .filter(tag -> !tag.isEmpty())
                .map(tag -> "'" + tag.replace("'", "''") + "'")
                .collect(Collectors.joining(", "));
        return "(TAGS IN (" + tags + ")) AND " + condition;
    }

    private static boolean marked(CanaryRules rules, Message message) {
        return CanaryRules.CANARY_LANE.equals(message.getUserProperty(MqHeaders.LANE))
                && rules.tag().equals(message.getUserProperty(MqHeaders.CANARY_TAG));
    }
}
