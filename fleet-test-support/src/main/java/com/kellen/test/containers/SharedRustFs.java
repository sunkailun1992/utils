package com.kellen.test.containers;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.time.Duration;

/**
 * 每个 JVM 一份的 RustFS（S3 兼容对象存储）：网页控制台关，访问密钥每次随机。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试。就绪以 {@code /health/ready} 返回 200 为准
 * （存储与身份模块都起来之前它返回 503）。</p>
 */
public final class SharedRustFs {

    private static final int S3_PORT = 9000;
    private static final String REGION = "us-east-1";
    private static final String READINESS_PATH = "/health/ready";
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(120);

    private static GenericContainer<?> container;
    private static RustFsConnection connection;
    private static RuntimeException startFailure;

    private SharedRustFs() {
    }

    /**
     * 取共用的 RustFS，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized RustFsConnection shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 RustFS 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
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
     * 容器日志，供测试核对里面没有凭据；还没启动就先启动。
     *
     * @return 容器日志
     */
    public static synchronized String logs() {
        shared();
        return container.getLogs();
    }

    private static RustFsConnection start() {
        String accessKey = TestSecrets.name("ak-");
        String secretKey = TestSecrets.password();
        GenericContainer<?> rustfs = new GenericContainer<>(TestImages.RUSTFS.imageName())
                .withEnv("RUSTFS_ACCESS_KEY", accessKey)
                .withEnv("RUSTFS_SECRET_KEY", secretKey)
                .withEnv("RUSTFS_CONSOLE_ENABLE", "false")
                .withExposedPorts(S3_PORT)
                .waitingFor(Wait.forHttp(READINESS_PATH).forPort(S3_PORT).forStatusCode(200)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        try {
            rustfs.start();
        } catch (RuntimeException e) {
            rustfs.stop();
            throw e;
        }
        container = rustfs;
        return new RustFsConnection("http://127.0.0.1:" + rustfs.getMappedPort(S3_PORT), accessKey, secretKey, REGION);
    }

    /**
     * S3 客户端连接信息；用路径式访问（{@code endpoint/桶/对象}）。
     *
     * @param endpoint  宿主上可达的 S3 地址，形如 {@code http://127.0.0.1:端口}
     * @param accessKey 访问密钥 ID
     * @param secretKey 私密访问密钥，{@link #toString()} 里隐去
     * @param region    签名用的区域
     */
    public record RustFsConnection(String endpoint, String accessKey, String secretKey, String region) {

        @Override
        public String toString() {
            return "RustFsConnection[endpoint=" + endpoint + ", accessKey=" + accessKey
                    + ", secretKey=<hidden>, region=" + region + "]";
        }
    }
}
