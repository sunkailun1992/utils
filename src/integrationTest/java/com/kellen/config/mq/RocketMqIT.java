package com.kellen.config.mq;

import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.test.containers.SharedRocketMq;
import com.kellen.test.containers.SharedRocketMq.RocketMqConnection;
import com.kellen.test.containers.TestSecrets;
import com.kellen.traffic.CanaryAutoConfiguration;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.context.TenantContextHolder;
import com.kellen.utils.mq.MqSendException;
import com.kellen.utils.mq.MqSendOptions;
import com.kellen.utils.mq.MqTemplate;
import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.acl.common.SessionCredentials;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import org.apache.rocketmq.client.impl.MQAdminImpl;
import org.apache.rocketmq.client.impl.consumer.ProcessQueue;
import org.apache.rocketmq.client.impl.consumer.RebalanceImpl;
import org.apache.rocketmq.client.impl.factory.MQClientInstance;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.body.ConsumerConnection;
import org.apache.rocketmq.remoting.protocol.heartbeat.SubscriptionData;
import org.apache.rocketmq.spring.annotation.ConsumeMode;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.support.DefaultRocketMQListenerContainer;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 连 CI 里起的 RocketMQ 5.5 容器（{@link SharedRocketMq}，ACL 2.0 开）验证 utils 消息模块：上下文随消息传递、
 * 灰度与正常分开收、延时、顺序、错误口令被拒。本机没有 Docker 时整类跳过。
 *
 * <p>两个主题名每次运行随机生成，用例开始前先建好；生产者与消费者都用容器的超级用户账号。消费组名带本次运行的时间戳，
 * 消息内容带本次运行的标记；同一 JVM 里后起的消费组可能读到前面用例留下的消息，断言只看本用例发出的。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class RocketMqIT {

    /** 普通测试主题，每次运行随机生成。 */
    static final String TOPIC = TestSecrets.name("utils-it-");

    /** 顺序测试主题，每次运行随机生成。 */
    static final String ORDERLY_TOPIC = TestSecrets.name("utils-it-orderly-");

    /** 收发双方的服务名；灰度规则按它判断有没有灰度实例。 */
    private static final String SERVICE = "utils-it";

    /** broker 收下延时消息后先存进这个系统主题，到点再转投原主题（RocketMQ 5.5 的 {@code TimerMessageStore.TIMER_TOPIC}）。 */
    private static final String TIMER_TOPIC = "rmq_sys_wheel_timer";

    /** 等 broker 认到消费者当前订阅版本的上限：两次定时心跳（客户端缺省 30 秒一次）再留 5 秒。 */
    private static final Duration SUBSCRIPTION_CATCH_UP = Duration.ofSeconds(65);

    /**
     * 等一条处理失败的消息重投回来的上限：第一次重投隔 10 秒；新消费组的重试主题刚建，客户端要等下一次取路由（30 秒一次）、
     * 再分一次队列（20 秒一次）才开始拉它。合计 60 秒，再留 30 秒。
     */
    private static final Duration REDELIVERY = Duration.ofSeconds(90);

    /** 本次运行的标记（新加坡时间，到毫秒）。 */
    private static final String RUN = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(LocalDateTime.now(ZoneId.of("Asia/Singapore")));

    private final RocketMqConnection mq = SharedRocketMq.shared();

    /** 真实的 rocketmq-spring 与 utils 自动配置，生产者与消费者都用容器的账号；监听器的主题经属性给出。 */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CanaryAutoConfiguration.class, RocketMQAutoConfiguration.class,
                    MqAutoConfiguration.class))
            .withPropertyValues(
                    "rocketmq.name-server=" + mq.nameServer(),
                    "rocketmq.producer.access-key=" + mq.accessKey(),
                    "rocketmq.producer.secret-key=" + mq.secretKey(),
                    "rocketmq.consumer.access-key=" + mq.accessKey(),
                    "rocketmq.consumer.secret-key=" + mq.secretKey(),
                    "fleet.mq.test.topic=" + TOPIC,
                    "fleet.mq.test.orderly-topic=" + ORDERLY_TOPIC);

    /**
     * 用例开始前先建好两个主题，并等 namesrv 查得到路由：消费者启动时要先拿到主题的队列，{@link #awaitReady} 才等得到。
     * broker 开着自动建主题，第一条消息就会建出主题；这条消息不在任何用例的断言里。
     */
    @BeforeAll
    static void createTopics() throws Exception {
        RocketMqConnection shared = SharedRocketMq.shared();
        DefaultMQProducer producer = new DefaultMQProducer(groupName("topics"),
                new AclClientRPCHook(new SessionCredentials(shared.accessKey(), shared.secretKey())));
        producer.setNamesrvAddr(shared.nameServer());
        producer.start();
        try {
            for (String topic : List.of(TOPIC, ORDERLY_TOPIC)) {
                producer.send(new Message(topic, (RUN + "-create").getBytes(StandardCharsets.UTF_8)));
                await().atMost(Duration.ofSeconds(30)).ignoreExceptions()
                        .until(() -> !producer.fetchPublishMessageQueues(topic).isEmpty());
            }
        } finally {
            producer.shutdown();
        }
    }

    @AfterEach
    void clearContext() {
        TenantContextHolder.clear();
        UserContextHolder.clear();
        CanaryContext.clear();
    }

    @Test
    void sendAndReceiveWithContext() {
        runner.withPropertyValues(producerGroup("ctx"), consumerGroup("ctx"))
                .withBean(TopicListener.class)
                .run(context -> {
                    awaitReady(context, TOPIC);
                    String id = RUN + "-ctx";
                    TenantContextHolder.setTenantId("tenant-live");
                    UserContextHolder.set(new SecurityUser("user-live", "live", "tenant-live", List.of()));
                    try {
                        context.getBean(MqTemplate.class).send(TOPIC, id);
                    } finally {
                        TenantContextHolder.clear();
                        UserContextHolder.clear();
                    }

                    Received received = awaitReceived(context, id, Duration.ofSeconds(30));
                    assertThat(received.tenantId()).isEqualTo("tenant-live");
                    assertThat(received.userId()).isEqualTo("user-live");
                });
    }

    /** 消费方有灰度实例：灰度消息（灰度实例发的、正常实例在灰度请求里发的）只由它收，普通消息只由正常实例收。 */
    @Test
    void canaryMessagesGoToTheCanaryConsumerOnly() {
        runner.withPropertyValues(producerGroup("stable"), consumerGroup("lane"))
                .withPropertyValues(canaryRules(SERVICE))
                .withBean(TopicListener.class)
                .run(stable -> runner.withPropertyValues(producerGroup("canary"), consumerGroup("lane"),
                                "spring.cloud.nacos.discovery.metadata[traffic.lane]=canary")
                        .withPropertyValues(canaryRules(SERVICE))
                        .withBean(TopicListener.class)
                        .run(canary -> {
                            assertThat(canary.getBean(DefaultRocketMQListenerContainer.class).getConsumerGroup())
                                    .isEqualTo(groupName("lane") + "-canary-gray");
                            awaitReady(stable, TOPIC);
                            awaitReady(canary, TOPIC);
                            TopicListener stableListener = stable.getBean(TopicListener.class);
                            TopicListener canaryListener = canary.getBean(TopicListener.class);
                            String canaryId = RUN + "-lane-canary";
                            String requestId = RUN + "-lane-canary-request";
                            String stableId = RUN + "-lane-stable";

                            canary.getBean(MqTemplate.class).send(TOPIC, canaryId);
                            sendInCanaryRequest(stable, requestId);
                            stable.getBean(MqTemplate.class).send(TOPIC, stableId);

                            assertThat(awaitReceived(canary, canaryId, Duration.ofSeconds(30)).canaryTag()).isEqualTo("gray");
                            assertThat(awaitReceived(canary, requestId, Duration.ofSeconds(30)).canaryTag()).isEqualTo("gray");
                            assertThat(awaitReceived(stable, stableId, Duration.ofSeconds(30)).canaryTag()).isNull();
                            // 条件一旦变假就不会再变真（收到的消息不会被移除），所以 atMost 只给轮询留余量，不放宽判定。
                            await().during(Duration.ofSeconds(10)).atMost(Duration.ofSeconds(20))
                                    .until(() -> !stableListener.received.containsKey(canaryId)
                                            && !stableListener.received.containsKey(requestId)
                                            && !canaryListener.received.containsKey(stableId));
                        }));
    }

    /** 消费方没有灰度实例：灰度消息由正常实例收，处理期间仍是灰度请求。 */
    @Test
    void withoutACanaryInstanceTheStableConsumerHandlesCanaryMessages() {
        runner.withPropertyValues(producerGroup("pass"), consumerGroup("pass"))
                .withPropertyValues(canaryRules("user"))
                .withBean(TopicListener.class)
                .run(context -> {
                    awaitReady(context, TOPIC);
                    String id = RUN + "-pass";

                    sendInCanaryRequest(context, id);

                    assertThat(awaitReceived(context, id, Duration.ofSeconds(30)).canaryTag()).isEqualTo("gray");
                });
    }

    /**
     * 正常实例处理失败的灰度消息，等重投时本服务登记了灰度实例：重投来的还由正常实例处理完。这时灰度实例的消费组只从登记前后收起，
     * 收不到更早的这一条，跳过就丢了。
     */
    @Test
    void aMessageTheStableConsumerFailedOnComesBackToIt() {
        runner.withPropertyValues(producerGroup("retry"), consumerGroup("retry"))
                .withPropertyValues(canaryRules("user"))
                .withBean(FailsOnceListener.class)
                .run(context -> {
                    awaitReady(context, TOPIC);
                    String id = RUN + FailsOnceListener.MARK;

                    sendInCanaryRequest(context, id);

                    assertThat(awaitReceived(context, id, REDELIVERY).canaryTag()).isEqualTo("gray");
                    assertThat(context.getBean(CanaryPolicy.class).rules().hasCanary(SERVICE)).as("重投时已经登记了灰度实例").isTrue();
                });
    }

    @Test
    void delayDelaysDelivery() {
        runner.withPropertyValues(producerGroup("delay"), consumerGroup("delay"))
                .withBean(TopicListener.class)
                .run(context -> {
                    awaitReady(context, TOPIC);
                    String id = RUN + "-delay";
                    long sentAt = System.nanoTime();
                    context.getBean(MqTemplate.class).send(TOPIC, id, MqSendOptions.none().withDelay(Duration.ofSeconds(5)));

                    Received received = awaitReceived(context, id, Duration.ofSeconds(30));
                    Duration took = Duration.ofNanos(received.at() - sentAt);
                    System.out.println("实测 RocketMqIT 延时 5 秒的消息 " + took.toMillis() + " 毫秒后收到");
                    // broker 把投递时刻按 timerPrecisionMs（缺省 1 秒）向下取整（RocketMQ 5.5 的 HookUtils.transformTimerMessage），
                    // 所以延时 5 秒的消息最早 4 秒后到；下限照这条规则写，上限由上面 30 秒的等待兜住。
                    assertThat(took).isGreaterThanOrEqualTo(Duration.ofSeconds(4));
                });
    }

    @Test
    void orderKeyKeepsOrder() {
        runner.withPropertyValues(producerGroup("orderly"), consumerGroup("orderly"))
                .withBean(OrderlyListener.class)
                .run(context -> {
                    awaitReady(context, ORDERLY_TOPIC);
                    List<String> sent = IntStream.range(0, 20).mapToObj(i -> RUN + "-orderly-" + i).toList();
                    MqTemplate template = context.getBean(MqTemplate.class);
                    for (String id : sent) {
                        template.send(ORDERLY_TOPIC, id, MqSendOptions.none().withOrderKey(RUN));
                    }

                    OrderlyListener listener = context.getBean(OrderlyListener.class);
                    await().atMost(Duration.ofSeconds(30)).until(() -> listener.received.keySet().containsAll(sent));
                    assertThat(listener.order.stream().filter(sent::contains).distinct().toList()).containsExactlyElementsOf(sent);
                });
    }

    @Test
    void wrongSecretIsRejected() {
        runner.withPropertyValues(producerGroup("right"))
                .run(context -> context.getBean(MqTemplate.class).send(TOPIC, RUN + "-right")); // 对照：同一账号、正确口令能发出。
        runner.withPropertyValues(producerGroup("wrong"), "rocketmq.producer.secret-key=wrong-" + UUID.randomUUID())
                .run(context -> assertThatThrownBy(() -> context.getBean(MqTemplate.class).send(TOPIC, RUN + "-wrong"))
                        .isInstanceOf(MqSendException.class));
    }

    /** 一组开着的灰度规则，写明哪个服务有灰度实例；本用例的收发双方都叫 {@link #SERVICE}。 */
    private static String[] canaryRules(String canaryService) {
        return new String[]{"spring.application.name=" + SERVICE,
                "traffic.governance.canary.enabled=true",
                "traffic.governance.canary.tag=" + CanaryTestPolicies.TAG,
                "traffic.governance.canary.signing-key=" + CanaryTestPolicies.KEY,
                "traffic.governance.canary.services=" + canaryService};
    }

    /** 在一个灰度请求里发一条消息。 */
    private static void sendInCanaryRequest(ApplicationContext context, String id) {
        CanaryContext.set(CanaryTestPolicies.MARKED);
        try {
            context.getBean(MqTemplate.class).send(TOPIC, id);
        } finally {
            CanaryContext.clear();
        }
    }

    /** 本次运行某个用例的消费组名（未加灰度后缀）。 */
    private static String groupName(String name) {
        return "utils-it-" + RUN + "-" + name;
    }

    private static String consumerGroup(String name) {
        return "fleet.mq.test.group=" + groupName(name);
    }

    private static String producerGroup(String name) {
        return "rocketmq.producer.group=utils-it-" + RUN + "-producer-" + name;
    }

    /**
     * 等消费者就绪：负载均衡分到了主题的全部队列（此后发出的消息一定在它的起始位点之后），而且 broker 认到了它当前的订阅版本。
     *
     * <p>RocketMQ 5.5.1 客户端分到的队列一变，就把订阅版本换成当前时刻，再用 tryLock 发一次心跳；锁正被别的心跳占着时，这次心跳
     * 直接放弃（{@code MQClientInstance#sendHeartbeatToAllBrokerWithLockV2}）。broker 手里还是旧版本时，带新版本的拉取一律回
     * “订阅不是最新”，客户端隔几秒重拉，等下一次定时心跳（缺省 30 秒一次）才恢复，这期间一条也收不到。所以发消息前先等 broker
     * 认到当前版本，等了多久打成“实测”行；超过两次定时心跳还没认到，按缺陷失败。</p>
     */
    private static void awaitReady(ApplicationContext context, String topic) {
        DefaultMQPushConsumer consumer = context.getBean(DefaultRocketMQListenerContainer.class).getConsumer();
        RebalanceImpl rebalance = consumer.getDefaultMQPushConsumerImpl().getRebalanceImpl();
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            Set<MessageQueue> queues = rebalance.getTopicSubscribeInfoTable().get(topic);
            long assigned = rebalance.getProcessQueueTable().keySet().stream().filter(q -> topic.equals(q.getTopic())).count();
            return queues != null && !queues.isEmpty() && assigned == queues.size();
        });
        long started = System.nanoTime();
        await().atMost(SUBSCRIPTION_CATCH_UP).ignoreExceptions()
                .until(() -> brokerSubVersion(consumer, topic) >= clientSubVersion(rebalance, topic));
        System.out.println("实测 RocketMqIT 消费组 " + consumer.getConsumerGroup().substring(groupName("").length())
                + " 分到队列后，broker 认到当前订阅版本等了 " + Duration.ofNanos(System.nanoTime() - started).toMillis() + " 毫秒");
    }

    /** 消费者自己当前的订阅版本；没有这个主题的订阅时是 -1。 */
    private static long clientSubVersion(RebalanceImpl rebalance, String topic) {
        SubscriptionData subscription = rebalance.getSubscriptionInner().get(topic);
        return subscription == null ? -1 : subscription.getSubVersion();
    }

    /** broker 上登记的这个消费组对主题的订阅版本（来自消费者最近一次送到的心跳）；没有登记时是 -1。 */
    private static long brokerSubVersion(DefaultMQPushConsumer consumer, String topic) throws Exception {
        MQClientInstance client = consumer.getDefaultMQPushConsumerImpl().getmQClientFactory();
        ConsumerConnection connection = client.getMQClientAPIImpl()
                .getConsumerConnectionList(client.findBrokerAddrByTopic(topic), consumer.getConsumerGroup(), 3_000);
        SubscriptionData subscription = connection.getSubscriptionTable().get(topic);
        return subscription == null ? -1 : subscription.getSubVersion();
    }

    /**
     * 等这个上下文里的普通主题监听器收到本用例发出的消息。等不到时先打出诊断（每行以“实测 ”开头，CI 日志里看得到）再照常失败。
     */
    private static Received awaitReceived(ApplicationContext context, String id, Duration timeout) {
        TopicListener listener = context.getBean(TopicListener.class);
        try {
            await().atMost(timeout).until(() -> listener.received.containsKey(id));
        } catch (ConditionTimeoutException e) {
            diagnose(context, listener, id, timeout).forEach(line -> System.out.println("实测 RocketMqIT " + line));
            throw e;
        }
        return listener.received.get(id);
    }

    /**
     * 等不到消息时的诊断：本次运行已收到哪些、订阅表达式、消费者与 broker 各自的订阅版本、各队列 broker 上的最大位点与本地消费位点、处理队列的状态、
     * 定时主题的最大位点和 broker 定时消息的进度。据此分得清是 broker 没投到主题（定时进度落后、主题位点没涨），
     * 还是消息已在主题里而消费者没取走。每一项单独取，取不到就写下原因，诊断本身不掩盖原来的失败。
     */
    private static List<String> diagnose(ApplicationContext context, RecordingListener listener, String id, Duration timeout) {
        List<String> lines = new ArrayList<>();
        lines.add("等 " + id + " 超过 " + timeout.toSeconds() + " 秒没收到；本次运行已收到 "
                + listener.order.stream().filter(message -> message.startsWith(RUN)).toList());
        DefaultMQPushConsumer consumer = context.getBean(DefaultRocketMQListenerContainer.class).getConsumer();
        RebalanceImpl rebalance = consumer.getDefaultMQPushConsumerImpl().getRebalanceImpl();
        MQAdminImpl admin = consumer.getDefaultMQPushConsumerImpl().getmQClientFactory().getMQAdminImpl();
        SubscriptionData subscription = rebalance.getSubscriptionInner().get(TOPIC);
        lines.add("订阅 " + (subscription == null ? "无" : subscription.getExpressionType() + " " + subscription.getSubString()));
        lines.add("订阅版本：消费者 " + clientSubVersion(rebalance, TOPIC) + "，broker " + attempt(() -> brokerSubVersion(consumer, TOPIC)));
        List<MessageQueue> queues = rebalance.getTopicSubscribeInfoTable().getOrDefault(TOPIC, Set.of()).stream()
                .sorted(Comparator.comparingInt(MessageQueue::getQueueId)).toList();
        long now = System.currentTimeMillis();
        for (MessageQueue queue : queues) {
            ProcessQueue process = rebalance.getProcessQueueTable().get(queue);
            long consumed = consumer.getDefaultMQPushConsumerImpl().getOffsetStore().readOffset(queue, ReadOffsetType.READ_FROM_MEMORY);
            lines.add("队列 " + queue.getQueueId() + "：broker 最大位点 " + attempt(() -> admin.maxOffset(queue))
                    + "，本地消费位点 " + consumed
                    + (process == null ? "，没有处理队列" : "，处理队列积压 " + process.getMsgCount().get() + " 条，上次拉取在 "
                            + (now - process.getLastPullTimestamp()) + " 毫秒前，上次消费在 " + (now - process.getLastConsumeTimestamp())
                            + " 毫秒前" + (process.isDropped() ? "，已丢弃" : "")));
        }
        queues.stream().findFirst().ifPresent(queue -> lines.add("定时主题最大位点 "
                + attempt(() -> admin.maxOffset(new MessageQueue(TIMER_TOPIC, queue.getBrokerName(), 0)))));
        SharedRocketMq.timerProgress().lines().forEach(line -> lines.add("broker 定时进度 " + line));
        return lines;
    }

    /** 诊断里的一项：取得到就是值，取不到就是异常。 */
    private static String attempt(Callable<?> value) {
        try {
            return String.valueOf(value.call());
        } catch (Exception e) {
            return "取不到（" + e + "）";
        }
    }

    /** 收到一条消息时的时刻（System.nanoTime）与消费线程上的租户、用户、灰度标签。 */
    record Received(long at, String tenantId, String userId, String canaryTag) {
    }

    /** 记下收到的消息内容（按到达顺序）与消费时线程上的上下文。 */
    abstract static class RecordingListener implements RocketMQListener<String> {

        final Map<String, Received> received = new ConcurrentHashMap<>();

        final List<String> order = new CopyOnWriteArrayList<>();

        @Override
        public void onMessage(String message) {
            CanaryContext.Snapshot canary = CanaryContext.get();
            received.putIfAbsent(message, new Received(System.nanoTime(), TenantContextHolder.getTenantId(),
                    UserContextHolder.getUserId(), canary == null ? null : canary.tag()));
            order.add(message);
        }
    }

    /** 普通主题的监听器；消费组由各用例的 {@code fleet.mq.test.group} 给出。 */
    @RocketMQMessageListener(topic = "${fleet.mq.test.topic}", consumerGroup = "${fleet.mq.test.group}")
    static class TopicListener extends RecordingListener {
    }

    /** 本用例那条消息第一次来时失败，失败前给本服务登记上灰度实例；重投来的照常记下。 */
    @RocketMQMessageListener(topic = "${fleet.mq.test.topic}", consumerGroup = "${fleet.mq.test.group}")
    static class FailsOnceListener extends TopicListener {

        static final String MARK = "-retry";

        private final CanaryPolicy policy;

        private final AtomicBoolean failed = new AtomicBoolean();

        FailsOnceListener(CanaryPolicy policy) {
            this.policy = policy;
        }

        @Override
        public void onMessage(String message) {
            if (message.equals(RUN + MARK) && failed.compareAndSet(false, true)) {
                policy.apply(CanaryTestPolicies.rules(SERVICE, false, Set.of(SERVICE)));
                throw new IllegalStateException("第一次处理失败");
            }
            super.onMessage(message);
        }
    }

    /** 顺序主题的顺序消费监听器。 */
    @RocketMQMessageListener(topic = "${fleet.mq.test.orderly-topic}", consumerGroup = "${fleet.mq.test.group}",
            consumeMode = ConsumeMode.ORDERLY)
    static class OrderlyListener extends RecordingListener {
    }
}
