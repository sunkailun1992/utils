package com.kellen.security.identity.openbao;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentity;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.vault.core.VaultOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenBao 会话（计划取舍 4）对着一个模拟 OpenBao 的双向 TLS 服务端：记下每次握手出示的客户端证书。证书认证登录指定角色；
 * 换证后用新证书重建客户端并登录，成功才替换、吊销旧令牌；新证书登录失败时保留原会话，下一次换证或令牌续期时再试。
 * 续期与重试排在测试自己的调度器上，由测试手动执行，结果只由输入决定。
 */
class OpenBaoSessionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TestPki pki = TestPki.create("github-dev");

    private final FakeIdentitySource source = new FakeIdentitySource(pki, "user");

    private final MockWebServer server = new MockWebServer();

    private final FakeOpenBao openBao = new FakeOpenBao();

    private final ManualTaskScheduler scheduler = new ManualTaskScheduler();

    @BeforeEach
    void start() throws Exception {
        server.useHttps(serverContext().getSocketFactory());
        server.requestClientAuth();
        server.setDispatcher(openBao);
        server.start(InetAddress.getLoopbackAddress(), 0);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void logsInWithTheGivenRole() {
        try (OpenBaoSession ignored = session()) {
            RecordedRequest login = openBao.request("/v1/auth/cert/login");
            assertThat(json(login).path("name").asString()).isEqualTo("user-tts");
            assertThat(serial(login)).isEqualTo(source.current().leaf().getSerialNumber());
        }
    }

    @Test
    void rebuildsTheClientAndLogsInAgainAfterRotation() {
        try (OpenBaoSession session = session()) {
            VaultOperations before = session.operations();

            WorkloadIdentity next = source.rotate("user");
            scheduler.runPending();

            List<RecordedRequest> logins = openBao.requests("/v1/auth/cert/login");
            assertThat(logins).hasSize(2);
            assertThat(serial(logins.get(1))).isEqualTo(next.leaf().getSerialNumber());
            assertThat(session.operations()).isNotSameAs(before);

            session.operations().write("transit/sign/fleet-txn-token", Map.of("input", "aC5w"));
            RecordedRequest sign = openBao.request("/v1/transit/sign/fleet-txn-token");
            assertThat(sign.getHeaders().get("X-Vault-Token")).isEqualTo("t-2");
            assertThat(serial(sign)).isEqualTo(next.leaf().getSerialNumber());
            assertThat(openBao.tokensRevoked()).containsExactly("t-1");
        }
    }

    @Test
    void aFailedReLoginKeepsTheCurrentSession() {
        Logger log = (Logger) LoggerFactory.getLogger(OpenBaoSession.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        log.addAppender(appender);
        try (OpenBaoSession session = session()) {
            VaultOperations before = session.operations();
            openBao.denyLogin = true;

            source.rotate("user");
            scheduler.runPending();

            assertThat(session.operations()).isSameAs(before);
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("user-tts");
            });
            assertThat(openBao.tokensRevoked()).isEmpty();
            session.operations().write("transit/sign/fleet-txn-token", Map.of("input", "aC5w"));
            assertThat(openBao.request("/v1/transit/sign/fleet-txn-token").getHeaders().get("X-Vault-Token")).isEqualTo("t-1");
        } finally {
            log.detachAppender(appender);
        }
    }

    /** 新证书登录失败后保留原会话；此后原令牌每续期成功一次就再试一次新证书，不必等到下一次换证（旧证书到期前就要换过去）。 */
    @Test
    void retriesTheNewCertificateWhenTheCurrentTokenIsRenewed() {
        try (OpenBaoSession session = session()) {
            VaultOperations before = session.operations();
            openBao.denyLogin = true;
            WorkloadIdentity next = source.rotate("user");

            scheduler.runPending();   // 原令牌续期一次（续期成功，排上一次重试）；换证后的登录被拒
            assertThat(openBao.requests("/v1/auth/token/renew-self")).hasSize(1);
            assertThat(session.operations()).isSameAs(before);

            openBao.denyLogin = false;
            scheduler.runPending();   // 重试：用新证书登录并替换

            List<RecordedRequest> logins = openBao.requests("/v1/auth/cert/login");
            assertThat(serial(logins.get(logins.size() - 1))).isEqualTo(next.leaf().getSerialNumber());
            assertThat(session.operations()).isNotSameAs(before);
            assertThat(openBao.tokensRevoked()).containsExactly("t-1");
        }
    }

    @Test
    void closeRevokesTheTokenAndStopsFollowingRotations() {
        OpenBaoSession session = session();
        session.close();

        assertThat(openBao.tokensRevoked()).containsExactly("t-1");
        source.rotate("user");
        scheduler.runPending();
        assertThat(openBao.requests("/v1/auth/cert/login")).hasSize(1);
    }

    private OpenBaoSession session() {
        OpenBaoSettings settings = new OpenBaoSettings(URI.create("https://127.0.0.1:" + server.getPort()), "pki", "cert",
                "approle", SpiffeId.parse("spiffe://github-dev/openbao"), Duration.ofSeconds(5), Duration.ofSeconds(10));
        return new OpenBaoSession(settings, source, "user-tts", scheduler);
    }

    private SSLContext serverContext() throws Exception {
        TestPki.IssuedIdentity openbao = pki.issue("openbao", Duration.ofHours(24));
        char[] password = "test".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("openbao", openbao.privateKey(), password, openbao.chain().toArray(Certificate[]::new));
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("root", pki.root());
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance("PKIX");
        trustManagers.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        return context;
    }

    private static BigInteger serial(RecordedRequest request) {
        return ((X509Certificate) request.getHandshake().peerCertificates().get(0)).getSerialNumber();
    }

    private static JsonNode json(RecordedRequest request) {
        return JSON.readTree(request.getBody() == null ? "{}" : request.getBody().utf8());
    }

    /** 模拟 OpenBao 的证书认证登录、令牌续期与吊销、Transit 签名；每次登录发一个新令牌 t-1、t-2…，可续期，寿命 900 秒。 */
    private static final class FakeOpenBao extends Dispatcher {

        private final List<RecordedRequest> requests = Collections.synchronizedList(new ArrayList<>());

        private final AtomicInteger tokens = new AtomicInteger();

        private volatile boolean denyLogin;

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            requests.add(request);
            return switch (request.getUrl().encodedPath()) {
                case "/v1/auth/cert/login" -> denyLogin ? error(400, "invalid certificate or no client certificate supplied")
                        : auth("t-" + tokens.incrementAndGet());
                case "/v1/auth/token/renew-self" -> auth(request.getHeaders().get("X-Vault-Token"));
                case "/v1/auth/token/revoke-self" -> new MockResponse.Builder().code(204).build();
                case "/v1/transit/sign/fleet-txn-token" -> json(200, "{\"data\":{\"signature\":\"vault:v1:AA\",\"key_version\":1}}");
                default -> error(404, "no handler for " + request.getUrl().encodedPath());
            };
        }

        List<RecordedRequest> requests(String path) {
            return requests.stream().filter(r -> r.getUrl().encodedPath().equals(path)).toList();
        }

        RecordedRequest request(String path) {
            return requests(path).stream().findFirst().orElseThrow();
        }

        List<String> tokensRevoked() {
            return requests("/v1/auth/token/revoke-self").stream().map(r -> r.getHeaders().get("X-Vault-Token")).toList();
        }

        private static MockResponse auth(String token) {
            return json(200, "{\"auth\":{\"client_token\":\"" + token + "\",\"accessor\":\"a-" + token
                    + "\",\"policies\":[\"user-tts\"],\"lease_duration\":900,\"renewable\":true}}");
        }

        private static MockResponse error(int code, String message) {
            return json(code, "{\"errors\":[\"" + message + "\"]}");
        }

        private static MockResponse json(int code, String body) {
            return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
        }
    }

    /** 测试用调度器：只排队，{@link #runPending()} 执行调用时已排上的任务（执行中新排的留到下一次），不看真实时间。 */
    static final class ManualTaskScheduler implements TaskScheduler {

        private final Deque<Task> queue = new ArrayDeque<>();

        synchronized void runPending() {
            List<Task> now = new ArrayList<>(queue);
            queue.clear();
            for (Task task : now) {
                if (!task.cancelled) {
                    task.command.run();
                }
            }
        }

        private synchronized ScheduledFuture<?> enqueue(Runnable command) {
            Task task = new Task(command);
            queue.add(task);
            return task;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return enqueue(task);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            return enqueue(task);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return enqueue(task);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return enqueue(task);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return enqueue(task);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return enqueue(task);
        }

        private static final class Task implements ScheduledFuture<Object> {

            private final Runnable command;

            private volatile boolean cancelled;

            private Task(Runnable command) {
                this.command = command;
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return 0;
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                cancelled = true;
                return true;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }

            @Override
            public boolean isDone() {
                return cancelled;
            }

            @Override
            public Object get() {
                return null;
            }

            @Override
            public Object get(long timeout, TimeUnit unit) {
                return null;
            }
        }
    }
}
