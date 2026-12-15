package com.kellen.test.containers;

/**
 * 每个 JVM 一份的 RustFS（S3 兼容对象存储）：网页控制台关，访问密钥每次随机。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。</p>
 */
public final class SharedRustFs {

    private SharedRustFs() {
    }

    /**
     * 取共用的 RustFS，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized RustFsConnection shared() {
        throw new UnsupportedOperationException("SharedRustFs 尚未实现");
    }

    /**
     * 容器日志，供测试核对里面没有凭据。
     *
     * @return 容器日志
     */
    public static synchronized String logs() {
        throw new UnsupportedOperationException("SharedRustFs 尚未实现");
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
