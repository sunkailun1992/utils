package com.kellen.config.mq;

import com.kellen.traffic.CanaryPolicy;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.MessageSelector;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.ConsumeOrderlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListener;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.listener.MessageListenerOrderly;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.util.List;
import java.util.function.Supplier;

/**
 * rocketmq-spring 的 Bean 后置处理器（照芋道的 {@code TenantRocketMQInitializer}）：
 * 给 {@link RocketMQTemplate} 的生产者挂发送钩子，给每个监听容器的消费者挂消费钩子；灰度实例换消费组与订阅，
 * 正常实例跳过归灰度实例的消息（见 {@link MqLaneSelector}）。
 */
public class MqRocketMqInitializer implements BeanPostProcessor {

    /** 灰度规则；后置处理器创建得早，第一次用到时才取。 */
    private final Supplier<CanaryPolicy> canaryPolicy;

    /**
     * 创建后置处理器。
     *
     * @param canaryPolicy 取灰度规则的方法
     */
    public MqRocketMqInitializer(Supplier<CanaryPolicy> canaryPolicy) {
        this.canaryPolicy = canaryPolicy;
    }

    /**
     * 监听容器在 {@code afterPropertiesSet} 里按消费组名创建消费者，所以组名要在初始化前改。
     */
    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        if (bean instanceof DefaultRocketMQListenerContainer container && container.getConsumerGroup() != null) {
            container.setConsumerGroup(new MqLaneSelector(canaryPolicy.get()).consumerGroup(container.getConsumerGroup()));
        }
        return bean;
    }

    /** 监听容器的消费者此时已创建、还没启动。 */
    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof RocketMQTemplate template) {
            registerSendHook(template.getProducer());
        } else if (bean instanceof DefaultRocketMQListenerContainer container && container.getConsumer() != null) {
            CanaryPolicy policy = canaryPolicy.get();
            container.getConsumer().getDefaultMQPushConsumerImpl()
                    .registerConsumeMessageHook(new MqContextConsumeMessageHook(policy));
            if (policy.rules().instance()) {
                subscribeToCanaryMessages(container, new MqLaneSelector(policy));
            } else {
                leaveCanaryMessages(container.getConsumer(), new MqLaneSelector(policy));
            }
        }
        return bean;
    }

    private void registerSendHook(DefaultMQProducer producer) {
        if (producer != null) {
            producer.getDefaultMQProducerImpl().registerSendMessageHook(new MqContextSendMessageHook(canaryPolicy.get()));
        }
    }

    /** 灰度实例：覆盖容器按注解做的订阅，只收本标签的消息。 */
    private static void subscribeToCanaryMessages(DefaultRocketMQListenerContainer container, MqLaneSelector lanes) {
        String expression = lanes.canarySubscription(container.getSelectorType(), container.getSelectorExpression());
        try {
            container.getConsumer().subscribe(container.getTopic(), MessageSelector.bySql(expression));
        } catch (MQClientException ex) {
            throw new IllegalStateException("灰度实例重设 RocketMQ 订阅失败：" + container.getTopic(), ex);
        }
    }

    /** 正常实例：在容器的监听器外面包一层，归灰度实例的消息确认后跳过，其余照旧处理。 */
    private static void leaveCanaryMessages(DefaultMQPushConsumer consumer, MqLaneSelector lanes) {
        MessageListener listener = consumer.getMessageListener();
        if (listener instanceof MessageListenerConcurrently concurrently) {
            consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> leftToCanary(messages, lanes)
                    ? ConsumeConcurrentlyStatus.CONSUME_SUCCESS : concurrently.consumeMessage(messages, context));
        } else if (listener instanceof MessageListenerOrderly orderly) {
            consumer.registerMessageListener((MessageListenerOrderly) (messages, context) -> leftToCanary(messages, lanes)
                    ? ConsumeOrderlyStatus.SUCCESS : orderly.consumeMessage(messages, context));
        } else {
            throw new IllegalStateException("认不得的 RocketMQ 监听器，没法跳过灰度消息：消费组 " + consumer.getConsumerGroup());
        }
    }

    /** 只支持单条消费（见 {@link MqContextConsumeMessageHook}）；真来了一批，混着普通消息就整批处理，不漏。 */
    private static boolean leftToCanary(List<MessageExt> messages, MqLaneSelector lanes) {
        return messages.stream().allMatch(lanes::leftToCanary);
    }
}
