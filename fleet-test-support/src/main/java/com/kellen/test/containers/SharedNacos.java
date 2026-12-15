package com.kellen.test.containers;

/**
 * 每个 JVM 一份的 Nacos：单机模式，客户端鉴权开，令牌密钥与服务端身份键值每次随机。
 *
 * <p>第一次调用 {@link #shared()} 时启动并初始化管理员口令，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。</p>
 */
public final class SharedNacos {

    private SharedNacos() {
    }

    /**
     * 取共用的 Nacos，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized NacosConnection shared() {
        throw new UnsupportedOperationException("SharedNacos 尚未实现");
    }

    /**
     * 容器日志，供测试核对里面没有凭据。
     *
     * @return 容器日志
     */
    public static synchronized String logs() {
        throw new UnsupportedOperationException("SharedNacos 尚未实现");
    }

    /**
     * 客户端连接信息。
     *
     * <p>容器把 HTTP 端口与 gRPC 端口各映射到随机号，客户端默认按 HTTP 端口加 1000 找 gRPC，
     * 所以要把 {@code grpcPortOffset} 设进客户端属性 {@code nacos.server.grpc.port.offset}。</p>
     *
     * @param serverAddr     宿主上可达的 HTTP 地址，形如 {@code 127.0.0.1:端口}
     * @param grpcPortOffset 映射后的 gRPC 端口减映射后的 HTTP 端口，可以为负
     * @param username       管理员账号名
     * @param password       管理员口令，{@link #toString()} 里隐去
     */
    public record NacosConnection(String serverAddr, int grpcPortOffset, String username, String password) {

        @Override
        public String toString() {
            return "NacosConnection[serverAddr=" + serverAddr + ", grpcPortOffset=" + grpcPortOffset
                    + ", username=" + username + ", password=<hidden>]";
        }
    }
}
