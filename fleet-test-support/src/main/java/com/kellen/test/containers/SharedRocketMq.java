package com.kellen.test.containers;

import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.containers.wait.strategy.WaitStrategy;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;

/**
 * 每个 JVM 一份的 RocketMQ：一个 namesrv 加一个 broker，ACL 2.0 开，自动建主题开，属性过滤开（SQL92 订阅要用）。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试（免得每个用例都等一轮超时）。</p>
 *
 * <p>客户端先问 namesrv，再按 broker 登记的地址直连 broker。broker 登记的是 {@code brokerIP1:listenPort}，
 * RocketMQ 没有单独的“对外公布端口”，所以起容器之前就选好宿主上的一个空闲端口当监听端口，并按同一端口号映射出来，
 * 登记的 {@code 127.0.0.1:端口} 在宿主上就能直接连上。</p>
 */
public final class SharedRocketMq {

    private static final String NAMESRV_ALIAS = "namesrv";
    private static final int NAMESRV_PORT = 9876;
    private static final String BROKER_CONFIG = "/home/rocketmq/broker-it.conf";
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(120);
    private static final String BOOT_SUCCESS = ".*boot success.*";
    /** broker 登记到 namesrv 成功时写的那一句，只进它自己的日志文件，不进容器标准输出。 */
    private static final String REGISTERED = "Registering current broker to name server completed";
    private static final String BROKER_LOG = "/home/rocketmq/logs/rocketmqlogs/broker.log";
    /** broker 的存储日志，定时消息服务的进度也写在这里。 */
    private static final String STORE_LOG = "/home/rocketmq/logs/rocketmqlogs/store.log";
    /** store.log 里与定时消息有关的行：启动时恢复到的读取时刻、每 10 秒一行的进度、定时服务线程里的报错。 */
    private static final String TIMER_LINES = "Timer recover ok|Timer progress-check|Error occurred in Timer";
    private static final int TIMER_LINE_COUNT = 6;
    /**
     * 监听端口从这一段里挑，不让系统分。Docker 给容器随机映射的宿主端口也出自系统自动分配的那一段（Linux 缺省从 32768 起），
     * 从那里挑的话，选好以后、broker 启动之前，先起来的 namesrv 可能分到同一个号。
     */
    static final int LOWEST_LISTEN_PORT = 20_000;
    static final int HIGHEST_LISTEN_PORT = 29_999;
    /** 连挑这么多个都被占着就放弃：正常情况下第一个就能用。 */
    static final int PORT_ATTEMPTS = 20;

    private static GenericContainer<?> namesrv;
    private static GenericContainer<?> broker;
    private static RocketMqConnection connection;
    private static RuntimeException startFailure;

    private SharedRocketMq() {
    }

    /**
     * 取共用的 RocketMQ，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized RocketMqConnection shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 RocketMQ 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
        }
        if (connection == null) {
            try {
                connection = start();
            } catch (RuntimeException e) {
                startFailure = e;
                throw e;
            }
        }
        return connection;
    }

    /**
     * namesrv 与 broker 的容器日志，供测试核对里面没有凭据；还没启动就先启动。
     *
     * @return 两个容器的日志
     */
    public static synchronized String logs() {
        shared();
        return namesrv.getLogs() + broker.getLogs();
    }

    /**
     * broker 定时消息服务的进度，供用例等延时消息超时时诊断；还没启动就先启动。取 store.log 里与定时消息有关的最近几行：
     * 启动时恢复到的读取时刻、每 10 秒一行的进度（读到哪一秒、落后几秒、各环节排队数），以及定时服务线程里的报错。
     *
     * @return 最近几行，一行一条；读不到时是原因
     */
    public static synchronized String timerProgress() {
        shared();
        try {
            Container.ExecResult result = broker.execInContainer("sh", "-c",
                    "grep -E '" + TIMER_LINES + "' " + STORE_LOG + " | tail -n " + TIMER_LINE_COUNT);
            String lines = result.getStdout().strip();
            return lines.isEmpty() ? "store.log 里还没有定时消息的进度" : lines;
        } catch (IOException e) {
            return "读不到 broker 的 store.log：" + e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "读 broker 的 store.log 时被中断";
        }
    }

    private static RocketMqConnection start() {
        String accessKey = TestSecrets.name("rmq-");
        String secretKey = TestSecrets.password();
        Network network = Network.newNetwork();
        GenericContainer<?> nameServer = nameServer(network);
        GenericContainer<?> brokerServer = broker(network, accessKey, secretKey);
        try {
            nameServer.start();
            brokerServer.start();
        } catch (RuntimeException e) {
            brokerServer.stop();
            nameServer.stop();
            network.close();
            throw e;
        }
        namesrv = nameServer;
        broker = brokerServer;
        return connection(nameServer, accessKey, secretKey);
    }

    static RocketMqConnection connection(GenericContainer<?> nameServer, String accessKey, String secretKey) {
        return new RocketMqConnection("127.0.0.1:" + nameServer.getMappedPort(NAMESRV_PORT), accessKey, secretKey);
    }

    static GenericContainer<?> nameServer(Network network) {
        return new GenericContainer<>(TestImages.ROCKETMQ.imageName())
                .withNetwork(network)
                .withNetworkAliases(NAMESRV_ALIAS)
                .withEnv("HEAP_OPTS", "-Xms256m -Xmx256m -Xmn128m")
                .withCommand("sh", "mqnamesrv")
                .withExposedPorts(NAMESRV_PORT)
                .waitingFor(Wait.forLogMessage(BOOT_SUCCESS, 1).withStartupTimeout(STARTUP_TIMEOUT));
    }

    static GenericContainer<?> broker(Network network, String accessKey, String secretKey) {
        int listenPort = freeListenPort(SharedRocketMq::listenPortCandidate);
        return new FixedPortBroker(TestImages.ROCKETMQ.imageName(), listenPort)
                .withNetwork(network)
                .withEnv("HEAP_OPTS", "-Xms512m -Xmx512m -Xmn256m -XX:MaxDirectMemorySize=512m")
                .withCopyToContainer(Transferable.of(brokerConfig(listenPort, accessKey, secretKey)), BROKER_CONFIG)
                .withCommand("sh", "mqbroker", "-n", NAMESRV_ALIAS + ":" + NAMESRV_PORT, "-c", BROKER_CONFIG)
                .waitingFor(brokerReady());
    }

    /**
     * 启动完成并且已登记到 namesrv 才算就绪。只看 boot success 不够：broker 的客户端异步连接 namesrv，第一次登记时还没连上，
     * RocketMQ 5.5.0 就直接跳过、照样打印 boot success，10 秒后才再登记；这段时间发消息会报 No route info of this topic。
     */
    private static WaitStrategy brokerReady() {
        return new WaitAllStrategy()
                .withStrategy(Wait.forLogMessage(BOOT_SUCCESS, 1))
                .withStrategy(Wait.forSuccessfulCommand("grep -q '" + REGISTERED + "' " + BROKER_LOG))
                .withStartupTimeout(STARTUP_TIMEOUT);
    }

    /**
     * broker 配置：键名与 NAS 上 broker 的 ACL 2.0 配置一致；同一个账号既是初始超级用户，也是 broker 内部调用的凭据。
     */
    private static String brokerConfig(int listenPort, String accessKey, String secretKey) {
        String user = "{\"username\":\"" + accessKey + "\",\"password\":\"" + secretKey + "\"}";
        String innerClient = "{\"accessKey\":\"" + accessKey + "\",\"secretKey\":\"" + secretKey + "\"}";
        return String.join("\n",
                "brokerClusterName=DefaultCluster",
                "brokerName=broker-a",
                "brokerId=0",
                "brokerRole=ASYNC_MASTER",
                "flushDiskType=ASYNC_FLUSH",
                "brokerIP1=127.0.0.1",
                "listenPort=" + listenPort,
                "autoCreateTopicEnable=true",
                "autoCreateSubscriptionGroup=true",
                // utils 的消费者一律按 SQL92 订阅（泳道过滤）；broker 缺省不开属性过滤，消费者启动时会被拒。与 NAS 一致。
                "enablePropertyFilter=true",
                "authenticationEnabled=true",
                "authenticationProvider=org.apache.rocketmq.auth.authentication.provider.DefaultAuthenticationProvider",
                "authenticationMetadataProvider="
                        + "org.apache.rocketmq.auth.authentication.provider.LocalAuthenticationMetadataProvider",
                "authorizationEnabled=true",
                "authorizationProvider=org.apache.rocketmq.auth.authorization.provider.DefaultAuthorizationProvider",
                "authorizationMetadataProvider="
                        + "org.apache.rocketmq.auth.authorization.provider.LocalAuthorizationMetadataProvider",
                "initAuthenticationUser=" + user,
                "innerClientAuthenticationCredentials=" + innerClient,
                "");
    }

    static int freeListenPort(IntSupplier candidates) {
        for (int attempt = 0; attempt < PORT_ATTEMPTS; attempt++) {
            int port = candidates.getAsInt();
            if (freeOnEveryAddress(port)) {
                return port;
            }
        }
        throw new IllegalStateException("连挑 " + PORT_ATTEMPTS + " 个监听端口都已被占用");
    }

    static int listenPortCandidate() {
        return ThreadLocalRandom.current().nextInt(LOWEST_LISTEN_PORT, HIGHEST_LISTEN_PORT + 1);
    }

    /** 在通配地址上绑一次，绑上了就马上放开。要关掉地址复用：开着的话，macOS 上看不出只在回环地址上监听的程序。 */
    private static boolean freeOnEveryAddress(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(port), 1);
            return true;
        } catch (BindException taken) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("核对不了宿主上的端口 " + port + " 有没有人占用", e);
        }
    }

    /** 宿主端口与容器端口同号的 broker：broker 登记的端口就是宿主上的客户端要连的端口。 */
    private static final class FixedPortBroker extends GenericContainer<FixedPortBroker> {

        FixedPortBroker(DockerImageName image, int listenPort) {
            super(image);
            addFixedExposedPort(listenPort, listenPort);
        }
    }

    /**
     * 客户端连接信息；账号是 ACL 2.0 的超级用户。
     *
     * @param nameServer 宿主上可达的 namesrv 地址，形如 {@code 127.0.0.1:端口}
     * @param accessKey  账号名
     * @param secretKey  账号密钥，{@link #toString()} 里隐去
     */
    public record RocketMqConnection(String nameServer, String accessKey, String secretKey) {

        @Override
        public String toString() {
            return "RocketMqConnection[nameServer=" + nameServer + ", accessKey=" + accessKey
                    + ", secretKey=<hidden>]";
        }
    }
}
