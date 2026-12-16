package com.kellen.test.containers;

import com.kellen.test.containers.SharedRocketMq.RocketMqConnection;
import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.acl.common.SessionCredentials;
import org.apache.rocketmq.client.ClientConfig;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.rebalance.AllocateMessageQueueAveragely;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.protocol.ResponseCode;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

/**
 * 共用 RocketMQ 的探针：宿主上的客户端经 namesrv 拿到 broker 登记的地址后能收发；
 * 错的密钥被 ACL 2.0 拒绝；容器日志里没有凭据；定时消息的进度读得到；broker 登记到 namesrv 之后才算就绪。
 */
@Testcontainers(disabledWithoutDocker = true)
class SharedRocketMqIT {

    /** 新主题要等 broker 登记路由、消费者重新均衡（默认 20 秒一轮），总时限给 60 秒。 */
    private static final long RECEIVE_SECONDS = 60;
    private static final int SEND_TIMEOUT_MILLIS = 10_000;

    @Test
    void messageReachesConsumerThroughRegisteredBrokerAddress() throws Exception {
        RocketMqConnection mq = SharedRocketMq.shared();
        String topic = TestSecrets.name("it-");
        String body = TestSecrets.name("probe-");

        assertThat(sendOnce(mq, mq.secretKey(), topic, body).getSendStatus()).isEqualTo(SendStatus.SEND_OK);

        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        DefaultMQPushConsumer consumer = startConsumer(mq, topic, received);
        try {
            assertThat(received.poll(RECEIVE_SECONDS, TimeUnit.SECONDS)).isEqualTo(body);
        } finally {
            consumer.shutdown();
        }
    }

    @Test
    void wrongSecretIsRejected() {
        RocketMqConnection mq = SharedRocketMq.shared();

        Throwable thrown = catchThrowable(() -> sendOnce(mq, TestSecrets.password(), TestSecrets.name("it-"), "denied"));

        assertThat(thrown).isInstanceOfAny(MQClientException.class, MQBrokerException.class);
        assertThat(responseCode(thrown)).as("broker 的鉴权失败码").isEqualTo(ResponseCode.NO_PERMISSION);
    }

    @Test
    void containerLogsCarryNoSecret() throws Exception {
        RocketMqConnection mq = SharedRocketMq.shared();
        // 先走一遍对的与错的密钥，让鉴权相关的日志都出现过，再核对。
        sendOnce(mq, mq.secretKey(), TestSecrets.name("it-"), "logs");
        catchThrowable(() -> sendOnce(mq, TestSecrets.password(), TestSecrets.name("it-"), "logs"));

        TestSecrets.assertAbsent(SharedRocketMq.logs());
    }

    /** 定时消息的进度读得到：broker 启动后每 10 秒往 store.log 写一行，延时消息等不到时用例要把它打出来，里面不能有凭据。 */
    @Test
    void timerProgressIsReadable() {
        SharedRocketMq.shared();

        await().atMost(Duration.ofSeconds(30)).until(() -> SharedRocketMq.timerProgress().contains("Timer progress-check"));

        TestSecrets.assertAbsent(SharedRocketMq.timerProgress());
    }

    /**
     * 让 broker 先于 namesrv 启动：连不上 namesrv 时第一次登记会落空，broker 照样打印 boot success，10 秒后才再登记。
     * 这段时间里发消息会报 No route info，夹具不能算就绪；就绪之后第一条消息不用重试就要发得出去。
     */
    @Test
    void brokerIsReadyOnlyAfterRegisteringWithNameServer() throws Exception {
        String accessKey = TestSecrets.name("rmq-");
        String secretKey = TestSecrets.password();
        try (Network network = Network.newNetwork();
                GenericContainer<?> nameServer = SharedRocketMq.nameServer(network);
                GenericContainer<?> broker = SharedRocketMq.broker(network, accessKey, secretKey)) {
            CompletableFuture<Void> brokerStart = CompletableFuture.runAsync(broker::start);
            await().atMost(Duration.ofSeconds(60)).ignoreExceptions()
                    .until(() -> broker.getLogs().contains("boot success"));
            await("broker 还没登记到 namesrv，不能算就绪").during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(5))
                    .until(() -> !brokerStart.isDone());

            nameServer.start();
            brokerStart.get(60, TimeUnit.SECONDS);

            RocketMqConnection mq = SharedRocketMq.connection(nameServer, accessKey, secretKey);
            assertThat(sendOnce(mq, secretKey, TestSecrets.name("it-"), "first").getSendStatus())
                    .isEqualTo(SendStatus.SEND_OK);
        }
    }

    private static SendResult sendOnce(RocketMqConnection mq, String secretKey, String topic, String body)
            throws Exception {
        DefaultMQProducer producer = client(
                new DefaultMQProducer(TestSecrets.name("it-pg-"), hook(mq.accessKey(), secretKey)), mq);
        producer.setRetryTimesWhenSendFailed(0);
        producer.setSendMsgTimeout(SEND_TIMEOUT_MILLIS);
        producer.start();
        try {
            return producer.send(new Message(topic, body.getBytes(StandardCharsets.UTF_8)));
        } finally {
            producer.shutdown();
        }
    }

    private static DefaultMQPushConsumer startConsumer(RocketMqConnection mq, String topic,
            BlockingQueue<String> received) throws MQClientException {
        DefaultMQPushConsumer consumer = client(new DefaultMQPushConsumer(TestSecrets.name("it-cg-"),
                hook(mq.accessKey(), mq.secretKey()), new AllocateMessageQueueAveragely()), mq);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.subscribe(topic, "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            messages.forEach(message -> received.add(new String(message.getBody(), StandardCharsets.UTF_8)));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        consumer.start();
        return consumer;
    }

    private static <T extends ClientConfig> T client(T client, RocketMqConnection mq) {
        client.setNamesrvAddr(mq.nameServer());
        // 每个客户端用自己的实例：同一实例名会共用第一个客户端的签名钩子，错密钥的用例就测不出来。
        client.setInstanceName(TestSecrets.name("it-"));
        client.setPollNameServerInterval(1_000);
        client.setVipChannelEnabled(false);
        return client;
    }

    private static AclClientRPCHook hook(String accessKey, String secretKey) {
        return new AclClientRPCHook(new SessionCredentials(accessKey, secretKey));
    }

    /** 不重试时 broker 的拒绝码在 {@link MQBrokerException} 上，重试用尽后转到 {@link MQClientException} 上。 */
    private static int responseCode(Throwable thrown) {
        if (thrown instanceof MQBrokerException broker) {
            return broker.getResponseCode();
        }
        if (thrown instanceof MQClientException client) {
            return client.getResponseCode();
        }
        return -1;
    }
}
