package com.kellen.test.containers;

/**
 * 每个 JVM 一份的 RocketMQ：一个 namesrv 加一个 broker，ACL 2.0 开，自动建主题开。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。</p>
 */
public final class SharedRocketMq {

    private SharedRocketMq() {
    }

    /**
     * 取共用的 RocketMQ，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized RocketMqConnection shared() {
        throw new UnsupportedOperationException("SharedRocketMq 尚未实现");
    }

    /**
     * namesrv 与 broker 的容器日志，供测试核对里面没有凭据。
     *
     * @return 两个容器的日志
     */
    public static synchronized String logs() {
        throw new UnsupportedOperationException("SharedRocketMq 尚未实现");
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
