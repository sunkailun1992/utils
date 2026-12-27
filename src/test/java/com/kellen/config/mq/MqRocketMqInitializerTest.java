package com.kellen.config.mq;

import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.mq.MqHeaders;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListener;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.listener.MessageListenerOrderly;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.filter.ExpressionType;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.heartbeat.SubscriptionData;
import org.apache.rocketmq.spring.annotation.ConsumeMode;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.apache.rocketmq.spring.support.RocketMQMessageConverter;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.messaging.support.MessageBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后置处理器：给 RocketMQTemplate 的生产者与监听容器的消费者挂上收发钩子；灰度实例换消费组与订阅，正常实例把归灰度实例的消息留给它；
 * 转换器缺省忽略未知字段。
 */
class MqRocketMqInitializerTest {

    /** 测试主题与消费组。 */
    static final String TOPIC = "github-dev-utils-test-topic";
    static final String GROUP = "github-dev-utils-test-group";

    @Test
    void hooksAreRegisteredOnTemplateAndContainer() throws Exception {
        MqRocketMqInitializer initializer = new MqRocketMqInitializer(() -> CanaryTestPolicies.stable("message"));
        RocketMQTemplate template = new RocketMQTemplate();
        template.setProducer(new DefaultMQProducer("github-dev-utils-test-producer"));
        initializer.postProcessAfterInitialization(template, "rocketMQTemplate");
        assertThat(template.getProducer().getDefaultMQProducerImpl().hasSendMessageHook()).isTrue();

        DefaultRocketMQListenerContainer container = initialized(CanaryTestPolicies.stable("message"), new StringListener());
        assertThat(container.getConsumer().getDefaultMQPushConsumerImpl().hasHook()).isTrue();
    }

    @Test
    void theCanaryInstanceUsesItsOwnGroupAndSubscription() throws Exception {
        DefaultRocketMQListenerContainer container = initialized(CanaryTestPolicies.canary("message"), new StringListener());

        assertThat(container.getConsumerGroup()).isEqualTo(GROUP + "-canary-gray");
        assertThat(container.getConsumer().getConsumerGroup()).isEqualTo(GROUP + "-canary-gray");
        SubscriptionData subscription = subscription(container);
        assertThat(subscription.getExpressionType()).isEqualTo(ExpressionType.SQL92);
        assertThat(subscription.getSubString()).isEqualTo("(fleet_lane = 'canary' AND fleet_canary_tag = 'gray')");
    }

    @Test
    void theStableInstanceKeepsItsGroupAndSubscription() throws Exception {
        DefaultRocketMQListenerContainer container = initialized(CanaryTestPolicies.stable("message", "message"), new StringListener());

        assertThat(container.getConsumerGroup()).isEqualTo(GROUP);
        assertThat(container.getConsumer().getConsumerGroup()).isEqualTo(GROUP);
        SubscriptionData subscription = subscription(container);
        assertThat(subscription.getExpressionType()).isEqualTo(ExpressionType.TAG);
        assertThat(subscription.getSubString()).isEqualTo("*");
    }

    @Test
    void theStableInstanceLeavesCanaryMessagesToTheCanaryInstance() throws Exception {
        assertCanaryMessagesAreLeft(new StringListener());
    }

    @Test
    void orderlyConsumersLeaveThemToo() throws Exception {
        assertCanaryMessagesAreLeft(new OrderlyStringListener());
    }

    /**
     * rocketmq-spring 缺省的转换器（Spring 的 MappingJackson2MessageConverter 已关掉 FAIL_ON_UNKNOWN_PROPERTIES）忽略未知字段：
     * 生产方以后给事件加字段，旧消费方照常消费。锁住这一行为，依赖升级改了缺省时这里会先失败。
     */
    @Test
    void defaultConverterIgnoresUnknownFields() {
        Object converted = new RocketMQMessageConverter().getMessageConverter()
                .fromMessage(MessageBuilder.withPayload("{\"eventId\":\"e\",\"foo\":1}").build(), Probe.class);
        assertThat(converted).isInstanceOf(Probe.class);
        assertThat(((Probe) converted).getEventId()).isEqualTo("e");
    }

    /** 归灰度实例的消息确认后跳过，不交给业务监听器；自己处理失败过的、本服务没有灰度实例时的，都自己处理。 */
    private static void assertCanaryMessagesAreLeft(RecordingListener listener) throws Exception {
        CanaryPolicy policy = CanaryTestPolicies.stable("message", "message");
        DefaultRocketMQListenerContainer container = initialized(policy, listener);

        assertThat(consume(container, message("plain", "stable", null))).isTrue();
        assertThat(consume(container, message("marked", "canary", "gray"))).as("跳过也要确认，否则会一直重投").isTrue();
        assertThat(listener.received).containsExactly("plain");

        MessageExt retried = message("retried", "canary", "gray");
        retried.setReconsumeTimes(1);
        assertThat(consume(container, retried)).isTrue();
        assertThat(listener.received).containsExactly("plain", "retried");

        policy.apply(CanaryTestPolicies.rules("message", false, Set.of()));
        assertThat(consume(container, message("marked again", "canary", "gray"))).isTrue();
        assertThat(listener.received).containsExactly("plain", "retried", "marked again");
    }

    /** 按 Spring 的顺序走一遍：初始化前、初始化、初始化后。 */
    private static DefaultRocketMQListenerContainer initialized(CanaryPolicy policy, RecordingListener listener) throws Exception {
        MqRocketMqInitializer initializer = new MqRocketMqInitializer(() -> policy);
        DefaultRocketMQListenerContainer container = container(listener);
        initializer.postProcessBeforeInitialization(container, "container");
        container.afterPropertiesSet();
        initializer.postProcessAfterInitialization(container, "container");
        return container;
    }

    /** 建一个未启动的监听容器：主题、消费组、监听器与注解齐全，不连 broker。 */
    private static DefaultRocketMQListenerContainer container(RecordingListener listener) {
        DefaultRocketMQListenerContainer container = new DefaultRocketMQListenerContainer();
        StaticApplicationContext context = new StaticApplicationContext();
        // 收到消息时，容器按自己的名字从上下文里取自己。
        context.getBeanFactory().registerSingleton("container", container);
        container.setApplicationContext(context);
        container.setName("container");
        container.setNameServer("127.0.0.1:9876");
        container.setTopic(TOPIC);
        container.setConsumerGroup(GROUP);
        container.setRocketMQListener(listener);
        container.setRocketMQMessageListener(listener.getClass().getAnnotation(RocketMQMessageListener.class));
        return container;
    }

    private static SubscriptionData subscription(DefaultRocketMQListenerContainer container) {
        return container.getConsumer().getDefaultMQPushConsumerImpl().getSubscriptionInner().get(TOPIC);
    }

    /** 把一条消息交给客户端启动后会调用的那个监听器，返回它有没有确认。 */
    private static boolean consume(DefaultRocketMQListenerContainer container, MessageExt message) {
        MessageListener listener = container.getConsumer().getDefaultMQPushConsumerImpl().getMessageListenerInner();
        MessageQueue queue = new MessageQueue(TOPIC, "broker", 0);
        if (listener instanceof MessageListenerOrderly orderly) {
            return orderly.consumeMessage(List.of(message), new ConsumeOrderlyContext(queue)) == ConsumeOrderlyStatus.SUCCESS;
        }
        return ((MessageListenerConcurrently) listener).consumeMessage(List.of(message), new ConsumeConcurrentlyContext(queue))
                == ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }

    private static MessageExt message(String body, String lane, String tag) {
        MessageExt message = new MessageExt();
        message.setTopic(TOPIC);
        message.setBody(body.getBytes(StandardCharsets.UTF_8));
        message.putUserProperty(MqHeaders.LANE, lane);
        if (tag != null) {
            message.putUserProperty(MqHeaders.CANARY_TAG, tag);
        }
        return message;
    }

    /** 记下交到业务监听器手里的消息。 */
    abstract static class RecordingListener implements RocketMQListener<String> {

        final List<String> received = new ArrayList<>();

        @Override
        public void onMessage(String message) {
            received.add(message);
        }
    }

    /** 并发消费。 */
    @RocketMQMessageListener(topic = TOPIC, consumerGroup = GROUP)
    static class StringListener extends RecordingListener {
    }

    /** 顺序消费。 */
    @RocketMQMessageListener(topic = TOPIC, consumerGroup = GROUP, consumeMode = ConsumeMode.ORDERLY)
    static class OrderlyStringListener extends RecordingListener {
    }

    /** 反序列化目标：只有 eventId 一个字段。 */
    static class Probe {

        private String eventId;

        public String getEventId() {
            return eventId;
        }

        public void setEventId(String eventId) {
            this.eventId = eventId;
        }
    }
}
