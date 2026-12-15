package com.kellen.test.containers;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * 每个 JVM 一份的 Keycloak（{@code start-dev}），导入测试 realm {@code github-dev}；另可按需起一个走 HTTPS 的。
 *
 * <p>realm 模板在类路径 {@value #REALM_TEMPLATE}：网关、ai 与 user 管理三个机密客户端的密钥和测试用户的口令都写成
 * {@code ${REALM_…}} 占位符，Keycloak 导入时用同名环境变量替换。每次启动都用 {@link TestSecrets} 现生成这四个值，
 * 不写进仓库，也不复用固定口令；不建 master 域的引导管理员（测试只用 realm 里的客户端）。</p>
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试。容器输出由 testcontainers-keycloak 自带的转发写进
 * {@code tc.<镜像>} 日志器，CI 失败时随测试报告上传。</p>
 */
public final class SharedKeycloak {

    /** realm 模板的类路径位置；Keycloak 按目录导入时要求文件名为“域名-realm.json”。 */
    static final String REALM_TEMPLATE = "/fleet-test-support/keycloak/github-dev-realm.json";
    private static final String REALM = "github-dev";
    private static final String TEST_USERNAME = "fleet-live-test";
    private static final String TEST_USER_ID = "live-test-0001";
    private static final int HTTPS_PORT = 8443;
    private static final int MANAGEMENT_PORT = 9000;
    private static final String CERTIFICATE_FILE = "/opt/keycloak/conf/fleet-tls/cert.pem";
    private static final String CERTIFICATE_KEY_FILE = "/opt/keycloak/conf/fleet-tls/key.pem";
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(180);

    private static KeycloakContainer container;
    private static KeycloakConnection connection;
    private static RuntimeException startFailure;

    private SharedKeycloak() {
    }

    /**
     * 取共用的 Keycloak（HTTP），还没启动就先启动。
     *
     * @return 连接信息，签发方形如 {@code http://localhost:端口/realms/github-dev}
     */
    public static synchronized KeycloakConnection shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 Keycloak 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
        }
        if (connection == null) {
            Secrets secrets = Secrets.generate();
            KeycloakContainer keycloak = newContainer(secrets);
            try {
                keycloak.start();
                container = keycloak;
                connection = secrets.connection(keycloak.getAuthServerUrl() + "/realms/" + REALM);
            } catch (RuntimeException e) {
                keycloak.stop();
                startFailure = e;
                throw e;
            }
        }
        return connection;
    }

    /**
     * 共用容器的日志，供测试核对里面没有凭据；还没启动就先启动。
     *
     * @return 容器日志
     */
    public static synchronized String logs() {
        shared();
        return container.getLogs();
    }

    /**
     * 新起一个走 HTTPS 的 Keycloak，不与 {@link #shared()} 共用；同一份 realm 模板，另生成一套密钥与口令。
     *
     * <p>证书与私钥拷进容器，经 {@code KC_HTTPS_CERTIFICATE_FILE}、{@code KC_HTTPS_CERTIFICATE_KEY_FILE} 启用 8443；
     * 管理端口随之也走 HTTPS，就绪检查只看它活没活、不校验证书。客户端要自己信任签这张证书的根。</p>
     *
     * @param certificatePem 服务端证书链（PEM），SAN 要含 {@code localhost}
     * @param privateKeyPem  对应私钥（PKCS#8 PEM）
     * @return 正在运行的容器与连接信息，签发方形如 {@code https://localhost:端口/realms/github-dev}；用完关闭
     */
    public static TlsKeycloak startTls(String certificatePem, String privateKeyPem) {
        Secrets secrets = Secrets.generate();
        KeycloakContainer keycloak = newContainer(secrets)
                .withCopyToContainer(Transferable.of(certificatePem.getBytes(StandardCharsets.US_ASCII)), CERTIFICATE_FILE)
                .withCopyToContainer(Transferable.of(privateKeyPem.getBytes(StandardCharsets.US_ASCII)), CERTIFICATE_KEY_FILE)
                .withEnv("KC_HTTPS_CERTIFICATE_FILE", CERTIFICATE_FILE)
                .withEnv("KC_HTTPS_CERTIFICATE_KEY_FILE", CERTIFICATE_KEY_FILE);
        keycloak.waitingFor(Wait.forHttp("/health/started").forPort(MANAGEMENT_PORT).usingTls().allowInsecure()
                .withStartupTimeout(STARTUP_TIMEOUT));
        try {
            keycloak.start();
            String issuer = "https://" + keycloak.getHost() + ":" + keycloak.getMappedPort(HTTPS_PORT) + "/realms/" + REALM;
            return new TlsKeycloak(secrets.connection(issuer), keycloak);
        } catch (RuntimeException e) {
            keycloak.stop();
            throw e;
        }
    }

    private static KeycloakContainer newContainer(Secrets secrets) {
        return new KeycloakContainer(TestImages.KEYCLOAK.imageName())
                .withRealmImportFile(REALM_TEMPLATE)
                .withBootstrapAdminDisabled()
                .withStartupTimeout(STARTUP_TIMEOUT)
                .withEnv(secrets.environment());
    }

    /** 一次启动用的四个值，环境变量名与模板里的占位符同名。 */
    private record Secrets(String gatewayClientSecret, String aiClientSecret, String userAdminClientSecret,
                           String testPassword) {

        static Secrets generate() {
            return new Secrets(TestSecrets.token(32), TestSecrets.token(32), TestSecrets.token(32), TestSecrets.password());
        }

        Map<String, String> environment() {
            return Map.of("REALM_GATEWAY_CLIENT_SECRET", gatewayClientSecret, "REALM_AI_CLIENT_SECRET", aiClientSecret,
                    "REALM_USER_ADMIN_CLIENT_SECRET", userAdminClientSecret, "REALM_TEST_USER_PASSWORD", testPassword);
        }

        KeycloakConnection connection(String issuer) {
            return new KeycloakConnection(issuer, gatewayClientSecret, aiClientSecret, userAdminClientSecret,
                    TEST_USERNAME, testPassword, TEST_USER_ID);
        }

        @Override
        public String toString() {
            return "Secrets[<hidden>]";
        }
    }

    /**
     * 测试 realm 的连接信息。
     *
     * @param issuer                签发方（域地址）
     * @param gatewayClientSecret   {@code github-gateway} 的客户端密钥
     * @param aiClientSecret        {@code github-ai} 的客户端密钥
     * @param userAdminClientSecret {@code github-user-admin} 的客户端密钥（服务账号有 {@code manage-users}、{@code view-users}）
     * @param testUsername          测试用户名
     * @param testPassword          测试用户口令
     * @param testUserId            测试用户的 {@code user_id} 属性
     */
    public record KeycloakConnection(String issuer, String gatewayClientSecret, String aiClientSecret,
                                     String userAdminClientSecret, String testUsername, String testPassword,
                                     String testUserId) {

        @Override
        public String toString() {
            return "KeycloakConnection[issuer=" + issuer + ", gatewayClientSecret=<hidden>, aiClientSecret=<hidden>"
                    + ", userAdminClientSecret=<hidden>, testUsername=" + testUsername + ", testPassword=<hidden>"
                    + ", testUserId=" + testUserId + "]";
        }
    }

    /**
     * {@link #startTls(String, String)} 起的容器：{@link #connection()} 取连接信息，用完 {@link #close()} 停掉。
     */
    public static final class TlsKeycloak implements AutoCloseable {

        private final KeycloakConnection connection;
        private final KeycloakContainer container;

        private TlsKeycloak(KeycloakConnection connection, KeycloakContainer container) {
            this.connection = connection;
            this.container = container;
        }

        /**
         * 连接信息。
         *
         * @return 连接信息
         */
        public KeycloakConnection connection() {
            return connection;
        }

        /**
         * 容器日志，供测试核对里面没有凭据。
         *
         * @return 容器日志
         */
        public String logs() {
            return container.getLogs();
        }

        @Override
        public void close() {
            container.stop();
        }
    }
}
