package com.kellen.test.containers;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * 每个 JVM 一份的 Nacos：单机模式，客户端鉴权开，令牌密钥与服务端身份键值每次随机。
 *
 * <p>第一次调用 {@link #shared()} 时启动并初始化管理员口令，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试。</p>
 *
 * <p>Nacos 的令牌密钥只认标准 base64 且至少 256 位，所以用 {@link TestSecrets#base64Key(int)}；
 * 管理员账号固定是 {@code nacos}，口令在就绪后经 {@code POST /nacos/v3/auth/user/admin} 设一次。</p>
 */
public final class SharedNacos {

    private static final int HTTP_PORT = 8848;
    private static final int GRPC_PORT = 9848;
    private static final String USERNAME = "nacos";
    private static final String READINESS_PATH = "/nacos/v3/admin/core/state/readiness";
    private static final String ADMIN_INIT_PATH = "/nacos/v3/auth/user/admin";
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern SUCCESS_CODE = Pattern.compile("\"code\"\\s*:\\s*0\\s*[,}]");

    private static GenericContainer<?> container;
    private static NacosConnection connection;
    private static RuntimeException startFailure;

    private SharedNacos() {
    }

    /**
     * 取共用的 Nacos，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized NacosConnection shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 Nacos 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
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

    private static NacosConnection start() {
        String password = TestSecrets.password();
        GenericContainer<?> nacos = new GenericContainer<>(TestImages.NACOS.imageName())
                .withEnv("MODE", "standalone")
                .withEnv("NACOS_AUTH_ENABLE", "true")
                .withEnv("NACOS_AUTH_TOKEN", TestSecrets.base64Key(32))
                .withEnv("NACOS_AUTH_IDENTITY_KEY", TestSecrets.password())
                .withEnv("NACOS_AUTH_IDENTITY_VALUE", TestSecrets.password())
                .withEnv("JVM_XMS", "512m")
                .withEnv("JVM_XMX", "512m")
                .withEnv("JVM_XMN", "256m")
                .withExposedPorts(HTTP_PORT, GRPC_PORT)
                .waitingFor(Wait.forHttp(READINESS_PATH).forPort(HTTP_PORT).forStatusCode(200)
                        .withStartupTimeout(STARTUP_TIMEOUT));
        try {
            nacos.start();
            String serverAddr = "127.0.0.1:" + nacos.getMappedPort(HTTP_PORT);
            initAdminPassword(serverAddr, password);
            container = nacos;
            int grpcPortOffset = nacos.getMappedPort(GRPC_PORT) - nacos.getMappedPort(HTTP_PORT);
            return new NacosConnection(serverAddr, grpcPortOffset, USERNAME, password);
        } catch (RuntimeException e) {
            nacos.stop();
            throw e;
        }
    }

    /** 设管理员口令。响应体里带着口令，只看状态码与业务码，不回显响应体。 */
    private static void initAdminPassword(String serverAddr, String password) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + serverAddr + ADMIN_INIT_PATH))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "password=" + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                .build();
        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build()) {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException("Nacos 管理员口令初始化请求失败", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Nacos 管理员口令初始化被中断", e);
        }
        if (response.statusCode() != 200 || !SUCCESS_CODE.matcher(response.body()).find()) {
            throw new IllegalStateException("Nacos 管理员口令初始化失败：HTTP " + response.statusCode());
        }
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
