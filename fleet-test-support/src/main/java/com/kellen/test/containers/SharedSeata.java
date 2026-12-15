package com.kellen.test.containers;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;

/**
 * 每个 JVM 一份的 Seata TC（事务协调器），用镜像自带的 file 模式：配置、注册与事务会话都在容器里，不连 Nacos，也不要数据库。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试。客户端把 {@link SeataConnection#grouplist()}
 * 填进 {@code service.default.grouplist}。</p>
 */
public final class SharedSeata {

    /** TC 的服务端口：Seata 2.7 里与 {@code server.port} 相同，镜像缺省 8091。 */
    private static final int SERVICE_PORT = 8091;

    /** 镜像启动脚本给 JVM 的堆：没给时按整机内存的 70%～75% 定，固定成脚本自己的下限 256 MB。 */
    private static final String HEAP = "256m";

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(180);

    private static SeataConnection connection;
    private static RuntimeException startFailure;

    private SharedSeata() {
    }

    /**
     * 取共用的 Seata TC，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized SeataConnection shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 Seata TC 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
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

    private static SeataConnection start() {
        GenericContainer<?> seata = new GenericContainer<>(TestImages.SEATA.imageName())
                // 两项都要给：只给 JVM_XMX 时，脚本把 JVM_XMS 回落到 2048m。
                .withEnv("JVM_XMX", HEAP)
                .withEnv("JVM_XMS", HEAP)
                .withExposedPorts(SERVICE_PORT)
                // ServerRunner 在 TC 全部启动完才打这一行；启动出错时进程直接退出，等待随之失败。
                .waitingFor(Wait.forLogMessage(".*seata server started in \\d+ millSeconds.*\\n", 1)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        try {
            seata.start();
        } catch (RuntimeException e) {
            seata.stop();
            throw e;
        }
        return new SeataConnection("127.0.0.1:" + seata.getMappedPort(SERVICE_PORT));
    }

    /**
     * 共用 Seata TC 的连接信息。
     *
     * @param grouplist TC 的 {@code 主机:端口}，端口是映射到宿主机的 8091
     */
    public record SeataConnection(String grouplist) {
    }
}
