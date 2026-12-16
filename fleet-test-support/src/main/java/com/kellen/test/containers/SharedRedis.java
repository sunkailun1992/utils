package com.kellen.test.containers;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.Toxic;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 每个 JVM 一份的 Redis，前面挡一个 Toxiproxy，用来在测试里造故障：{@link #port()} 直连 Redis，{@link #proxiedPort()} 经代理；
 * 口令每次随机。
 *
 * <p>第一次调用 {@link #shared()} 时在同一个 Docker 网络里起 Redis 和 Toxiproxy，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试（免得每个用例都等一轮超时）。</p>
 *
 * <p>故障加在 {@link #proxy()} 上，只影响经代理的连接：卡住用
 * {@code proxy().toxics().timeout("stuck", ToxicDirection.DOWNSTREAM, 0)}（Redis 的回复全部丢掉，连接不断）；断开用
 * {@code proxy().disable()}（断掉已有连接，新连接连不上）。代理是共用的，每个用例结束都要调 {@link #heal()}，
 * 不然故障会留给后面的用例。</p>
 *
 * @param host        宿主上可达的主机名
 * @param port        直连 Redis 的宿主端口
 * @param proxiedPort 经 Toxiproxy 的宿主端口
 * @param password    Redis 口令，{@link #toString()} 里隐去
 * @param proxy       Toxiproxy 里转到 Redis 的代理，加故障用；是控制句柄，不进 {@link #toString()}
 */
public record SharedRedis(String host, int port, int proxiedPort, String password, Proxy proxy) {

    private static final String REDIS_ALIAS = "redis";
    private static final int REDIS_PORT = 6379;
    /** 口令写进配置文件，不放命令行：容器的启动命令谁都能用 docker inspect 看到。 */
    private static final String REDIS_CONFIG = "/usr/local/etc/redis/redis.conf";
    private static final String PROXY_NAME = "redis";
    /** {@link ToxiproxyContainer} 预先映射出来的第一个代理端口。 */
    private static final int PROXY_PORT = 8666;

    private static SharedRedis shared;
    private static RuntimeException startFailure;

    /**
     * 取共用的 Redis 与代理，还没启动就先启动。
     *
     * @return 连接信息与代理
     */
    public static synchronized SharedRedis shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 Redis 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
        }
        if (shared == null) {
            try {
                shared = start();
            } catch (RuntimeException e) {
                startFailure = e;
                throw e;
            }
        }
        return shared;
    }

    /**
     * 去掉代理上的全部故障：删掉所有 toxic，再把代理打开。删 timeout toxic 时 Toxiproxy 会关掉经过它的连接（回复已经丢了，
     * 连接上的请求与回复对不上），客户端重连后恢复。
     */
    public void heal() {
        try {
            for (Toxic toxic : proxy.toxics().getAll()) {
                toxic.remove();
            }
            proxy.enable();
        } catch (IOException e) {
            throw new UncheckedIOException("去掉 Toxiproxy 上的故障失败", e);
        }
    }

    @Override
    public String toString() {
        return "SharedRedis[host=" + host + ", port=" + port + ", proxiedPort=" + proxiedPort + ", password=<hidden>]";
    }

    private static SharedRedis start() {
        String password = TestSecrets.password();
        Network network = Network.newNetwork();
        GenericContainer<?> redis = new GenericContainer<>(TestImages.REDIS.imageName())
                .withNetwork(network)
                .withNetworkAliases(REDIS_ALIAS)
                .withExposedPorts(REDIS_PORT)
                .withCopyToContainer(Transferable.of("requirepass " + password + "\n"), REDIS_CONFIG)
                .withCommand("redis-server", REDIS_CONFIG)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1));
        ToxiproxyContainer toxiproxy = new ToxiproxyContainer(TestImages.TOXIPROXY.imageName())
                .withNetwork(network);
        try {
            redis.start();
            toxiproxy.start();
            Proxy proxy = new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getControlPort())
                    .createProxy(PROXY_NAME, "0.0.0.0:" + PROXY_PORT, REDIS_ALIAS + ":" + REDIS_PORT);
            return new SharedRedis(redis.getHost(), redis.getMappedPort(REDIS_PORT),
                    toxiproxy.getMappedPort(PROXY_PORT), password, proxy);
        } catch (RuntimeException | IOException e) {
            toxiproxy.stop();
            redis.stop();
            network.close();
            if (e instanceof IOException io) {
                throw new UncheckedIOException("在 Toxiproxy 里建 Redis 的代理失败", io);
            }
            throw (RuntimeException) e;
        }
    }
}
