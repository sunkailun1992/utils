package com.kellen.security.identity.openbao;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 连 OpenBao 的 HTTP 客户端：连接池里的连接全占住时，等空闲连接也按连接超时放弃，不等库缺省的 3 分钟。签名会话的调用方一共只等 3 秒，
 * 排队等连接不能比这还长。
 */
class OpenBaoTlsClientsTest {

    /** HttpClient 5 连接池每个目标最多几条连接（缺省值，这里不改）。 */
    private static final int CONNECTIONS_PER_ROUTE = PoolingHttpClientConnectionManager.DEFAULT_MAX_CONNECTIONS_PER_ROUTE;

    private final TestPki pki = TestPki.create("github-dev");

    private final MockWebServer server = new MockWebServer();

    private final CountDownLatch requestsHeld = new CountDownLatch(CONNECTIONS_PER_ROUTE);

    private final ExecutorService callers = Executors.newFixedThreadPool(CONNECTIONS_PER_ROUTE);

    @BeforeEach
    void start() throws Exception {
        server.useHttps(FakeOpenBaoTls.serverContext(pki).getSocketFactory());
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                requestsHeld.countDown();
                return new MockResponse.Builder().onResponseStart(SocketEffect.Stall.INSTANCE).build();
            }
        });
        server.start(InetAddress.getLoopbackAddress(), 0);
    }

    @AfterEach
    void stop() {
        callers.shutdownNow();
        server.close();
    }

    @Test
    void waitingForAPooledConnectionEndsWithTheConnectTimeout() throws Exception {
        OpenBaoSettings settings = new OpenBaoSettings(URI.create("https://127.0.0.1:" + server.getPort()), "pki", "cert",
                "approle", SpiffeId.parse("spiffe://github-dev/openbao"), Duration.ofMillis(300), Duration.ofSeconds(10));
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.anonymous(settings, List.of(pki.root()));
        try {
            for (int i = 0; i < CONNECTIONS_PER_ROUTE; i++) {
                callers.submit(() -> get(factory));
            }
            assertThat(requestsHeld.await(10, TimeUnit.SECONDS)).as("池里每条连接都有请求停在 OpenBao 上").isTrue();

            long started = System.nanoTime();
            assertThatThrownBy(() -> get(factory)).isInstanceOf(ConnectionRequestTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("等空闲连接到连接超时（300 毫秒）就放弃")
                    .isBetween(Duration.ofMillis(250), Duration.ofSeconds(1));
        } finally {
            factory.destroy();
        }
    }

    private int get(ClientHttpRequestFactory factory) throws IOException {
        try (ClientHttpResponse response = factory.createRequest(URI.create("https://127.0.0.1:" + server.getPort() + "/v1/sys/health"),
                HttpMethod.GET).execute()) {
            return response.getStatusCode().value();
        }
    }
}
