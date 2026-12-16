package com.kellen.security.identity.openbao;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.TestPki;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.vault.client.VaultResponses;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Transit 签名客户端（计划取舍 2）：走通用写接口，请求带 {@code marshaling_algorithm=jws} 与显式的 {@code key_version}；
 * 返回的 {@code vault:v<N>:} 前缀去掉后就是 JWS 第三段，版本与长度不对都当作不可用。
 */
class OpenBaoTransitTest {

    private final VaultOperations ops = mock(VaultOperations.class);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final OpenBaoTransit transit = new OpenBaoTransit(() -> ops, "transit", registry);

    @Test
    void signSendsJwsMarshalingSha256AndTheExplicitVersion() {
        when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(new byte[64]), 3));

        transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII));

        verify(ops).write("transit/sign/fleet-txn-token", Map.of("input", "aC5w", "hash_algorithm", "sha2-256",
                "marshaling_algorithm", "jws", "key_version", 3));
    }

    @Test
    void stripsTheVaultPrefixAndReturnsTheRawSignature() {
        byte[] raw = new byte[64];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 7 + 1);
        }
        when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(raw), 3));

        assertThat(transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII))).isEqualTo(raw);
    }

    @Test
    void aSignatureFromAnotherVersionIsRejected() {
        when(ops.write(anyString(), any())).thenReturn(signature("vault:v4:" + b64url(new byte[64]), 3));
        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII)))
                .isInstanceOf(TransitUnavailableException.class);

        when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(new byte[64]), 4));
        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII)))
                .isInstanceOf(TransitUnavailableException.class);
    }

    @Test
    void aSignatureThatIsNot64BytesIsRejected() {
        for (int length : new int[]{63, 65}) {
            when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(new byte[length]), 3));
            assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII)))
                    .isInstanceOf(TransitUnavailableException.class);
        }
    }

    @Test
    void readKeyParsesEveryVersionsPublicKeyAndCreationTime() throws Exception {
        ECPublicKey first = newPublicKey();
        ECPublicKey second = newPublicKey();
        Map<String, Object> keys = new HashMap<>();
        keys.put("1", Map.of("creation_time", "2026-12-07T08:00:00.123456789Z", "name", "P-256", "public_key", pem(first)));
        keys.put("2", Map.of("creation_time", "2026-12-14T16:00:00+08:00", "name", "P-256", "public_key", pem(second)));
        VaultResponse response = new VaultResponse();
        response.setData(Map.of("name", "fleet-txn-token", "type", "ecdsa-p256", "latest_version", 2, "keys", keys));
        when(ops.read("transit/keys/fleet-txn-token")).thenReturn(response);

        TransitKey key = transit.readKey("fleet-txn-token");

        assertThat(key.name()).isEqualTo("fleet-txn-token");
        assertThat(key.latestVersion()).isEqualTo(2);
        assertThat(key.versions()).containsOnlyKeys(1, 2);
        assertThat(key.versions().get(1).publicKey()).isEqualTo(first);
        assertThat(key.versions().get(1).createdAt()).isEqualTo(Instant.parse("2026-12-07T08:00:00.123456789Z"));
        assertThat(key.versions().get(2).publicKey()).isEqualTo(second);
        assertThat(key.versions().get(2).createdAt()).isEqualTo(Instant.parse("2026-12-14T08:00:00Z"));
        assertThat(key.versions().get(2).version()).isEqualTo(2);
    }

    @Test
    void failuresAreTimedAndCounted() {
        when(ops.write(anyString(), any())).thenThrow(new ResourceAccessException("connect timed out"));

        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 1, "h.p".getBytes(US_ASCII)))
                .isInstanceOf(TransitUnavailableException.class);

        assertThat(registry.get("fleet.identity.transit.sign").tag("result", "failure").timer().count()).isEqualTo(1);
        assertThat(registry.find("fleet.identity.transit.sign").tag("result", "success").timer()).isNull();
    }

    /** 非 2xx（例如策略不许签别的钥时的 403）也归为不可用，说明里带状态码，便于排查。 */
    @Test
    void aNon2xxResponseIsUnavailableWithItsStatus() {
        // 真实的 VaultTemplate 把非 2xx 包成 VaultException，原始的 HTTP 异常在 cause 里
        when(ops.read(anyString())).thenThrow(VaultResponses.buildException(HttpClientErrorException.create(HttpStatus.FORBIDDEN,
                "Forbidden", HttpHeaders.EMPTY, "{\"errors\":[\"permission denied\"]}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8), "transit/keys/other-key"));

        assertThatThrownBy(() -> transit.readKey("other-key"))
                .isInstanceOf(TransitUnavailableException.class).hasMessageContaining("403");
    }

    /**
     * 签名会话单独限时（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）：调用方等登录上下文一共 3 秒，签名缺省连接 1 秒、
     * 读 2 秒，领证书和续期仍按全局的 5 秒、10 秒。经公开入口 {@link OpenBaoTransit#login} 对着模拟 OpenBao 的 HTTPS 服务端，
     * Transit 的读超时给 300 毫秒、全局的给 10 秒。
     */
    @Nested
    class OwnTimeouts {

        private static final String LOGIN = "/v1/auth/cert/login";

        private static final String SIGN = "/v1/transit/sign/fleet-txn-token";

        private final TestPki pki = TestPki.create("github-dev");

        private final MockWebServer server = new MockWebServer();

        private final StallingOpenBao openBao = new StallingOpenBao();

        @BeforeEach
        void start() throws Exception {
            server.useHttps(FakeOpenBaoTls.serverContext(pki).getSocketFactory());
            server.requestClientAuth();
            server.setDispatcher(openBao);
            server.start(InetAddress.getLoopbackAddress(), 0);
        }

        @AfterEach
        void stop() {
            server.close();
        }

        @Test
        void signingGivesUpAfterItsOwnReadTimeout() {
            try (OpenBaoTransit transit = login()) {
                openBao.signStalls = true;

                assertGivesUpAfterTheTransitReadTimeout(transit);
                assertThat(openBao.paths()).containsExactly(LOGIN, SIGN);
            }
        }

        /**
         * 没有可用的会话（会话过期被丢掉，或启动时没登录上）时，签名先登录，登录接口停住也按同一个时限放弃。用“启动时登录被拒”
         * 造出没有会话的状态：两种情况走同一段（Spring Vault 发现没有令牌就先登录），等会话真的过期却要靠续期调度和真实时间。
         */
        @Test
        void aLoginInsideSigningUsesTheSameLimit() {
            openBao.loginSealed = true;
            try (OpenBaoTransit transit = login()) {
                openBao.loginStalls = true;

                assertGivesUpAfterTheTransitReadTimeout(transit);
                assertThat(openBao.paths()).containsExactly(LOGIN, LOGIN);
            }
        }

        private OpenBaoTransit login() {
            IdentityProperties properties = new IdentityProperties();
            properties.getOpenbao().setUri(URI.create("https://127.0.0.1:" + server.getPort()));
            properties.getOpenbao().setReadTimeout(Duration.ofSeconds(10));
            properties.getOpenbao().getTransit().setReadTimeout(Duration.ofMillis(300));
            return OpenBaoTransit.login(properties, new FakeIdentitySource(pki, "user"), "user-tts", new SimpleMeterRegistry());
        }

        private static void assertGivesUpAfterTheTransitReadTimeout(OpenBaoTransit transit) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 1, "h.p".getBytes(US_ASCII)))
                    .isInstanceOf(TransitUnavailableException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("等满 Transit 的读超时（300 毫秒）就放弃，不等全局的 10 秒")
                    .isBetween(Duration.ofMillis(250), Duration.ofSeconds(1));
        }
    }

    /** 模拟 OpenBao：证书认证登录（可以回 503 或停住）、Transit 签名（可以停住）、吊销令牌；记下请求的路径。 */
    private static final class StallingOpenBao extends Dispatcher {

        private final List<String> paths = new CopyOnWriteArrayList<>();

        private volatile boolean loginSealed;

        private volatile boolean loginStalls;

        private volatile boolean signStalls;

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            String path = request.getUrl().encodedPath();
            paths.add(path);
            return switch (path) {
                case "/v1/auth/cert/login" -> loginStalls ? stalled() : loginSealed ? json(503, "{\"errors\":[\"Vault is sealed\"]}")
                        : json(200, "{\"auth\":{\"client_token\":\"t-1\",\"accessor\":\"a-1\",\"policies\":[\"user-tts\"],"
                        + "\"lease_duration\":900,\"renewable\":true}}");
                case "/v1/transit/sign/fleet-txn-token" -> signStalls ? stalled()
                        : json(200, "{\"data\":{\"signature\":\"vault:v1:" + b64url(new byte[64]) + "\",\"key_version\":1}}");
                case "/v1/auth/token/revoke-self" -> new MockResponse.Builder().code(204).build();
                default -> json(404, "{\"errors\":[\"no handler for " + path + "\"]}");
            };
        }

        List<String> paths() {
            return List.copyOf(paths);
        }

        private static MockResponse stalled() {
            return new MockResponse.Builder().onResponseStart(SocketEffect.Stall.INSTANCE).build();
        }

        private static MockResponse json(int code, String body) {
            return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
        }
    }

    private static VaultResponse signature(String signature, int keyVersion) {
        VaultResponse response = new VaultResponse();
        response.setData(Map.of("signature", signature, "key_version", keyVersion));
        return response;
    }

    private static String b64url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ECPublicKey newPublicKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        return (ECPublicKey) pair.getPublic();
    }

    private static String pem(ECPublicKey key) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(US_ASCII)).encodeToString(key.getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
    }
}
