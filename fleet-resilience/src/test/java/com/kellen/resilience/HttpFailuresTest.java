package com.kellen.resilience;

import com.kellen.resilience.CallRejectedException.Reason;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.ssl.SslClosedEngineException;
import io.netty.handler.timeout.ReadTimeoutException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.netty.channel.AbortedException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.security.cert.CertificateExpiredException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * 内部 HTTP 的出错分类（设计稿“什么算失败”）：用真实的异常类，按规则的先后判断，每条规则都查整条原因链。
 */
class HttpFailuresTest {

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 503, 504})
    void overloadedOrUnavailableStatusesAreFailures(int status) {
        assertThat(HttpFailures.countsAsFailure(status)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 302, 400, 401, 403, 404, 409, 500, 501})
    void answersAreNotFailures(int status) {
        assertThat(HttpFailures.countsAsFailure(status)).isFalse();
    }

    @ParameterizedTest(name = "{0} → {1}")
    @MethodSource("failures")
    void failuresAreSortedByTheFirstRuleThatMatches(Throwable failure, String category) {
        assertThat(HttpFailures.category(failure)).isEqualTo(Optional.ofNullable(category));
    }

    static Stream<Arguments> failures() {
        return Stream.of(
                // 自己这边拒绝，连接池排队超时、排队已满：不计。
                arguments(new CallRejectedException(Reason.BREAKER, "ai-agent", "stable", Duration.ofSeconds(10)), null),
                arguments(new IOException("wrapped", new CallRejectedException(Reason.CALLER_LIMIT, "ai-agent", "stable",
                        Duration.ZERO)), null),
                arguments(new PoolAcquireTimeoutException(Duration.ofSeconds(1)), null),
                arguments(new RuntimeException(new PoolAcquirePendingLimitException(1)), null),
                // 调用方自己的线程被中断（调用方取消）：不计。JDK 客户端把中断包成 I/O 异常，RestClient 再包一层。
                arguments(new IOException("Request was interrupted", new InterruptedException()), null),
                arguments(new RuntimeException(new IOException("Request was interrupted", new InterruptedException())), null),
                arguments(new ClosedByInterruptException(), null),
                // 单独的 InterruptedIOException 不算中断：别的客户端用它表示超时（如整次调用超时），照常计入。
                arguments(new InterruptedIOException("timeout"), "disconnected"),
                // 对方证书或身份不符：不计，即使外面包的是 I/O 异常。
                arguments(new SSLHandshakeException("handshake", new CertificateExpiredException("expired")), null),
                arguments(new IOException(new SSLPeerUnverifiedException("peer")), null),
                // 连不上。
                arguments(new ConnectException("refused"), "connect"),
                arguments(new HttpConnectTimeoutException("connect timed out"), "connect"),
                arguments(new UnknownHostException("ai-agent"), "connect"),
                arguments(new NoRouteToHostException("no route"), "connect"),
                arguments(new ConnectTimeoutException("netty connect"), "connect"),
                arguments(new TimeoutException("outer").initCause(new ConnectException("refused")), "connect"),
                // 没按时答。
                arguments(new HttpTimeoutException("request timed out"), "timeout"),
                arguments(new SocketTimeoutException("read timed out"), "timeout"),
                arguments(new TimeoutException("Did not observe any item"), "timeout"),
                arguments(ReadTimeoutException.INSTANCE, "timeout"),
                arguments(new RuntimeException(new ReadTimeoutException()), "timeout"),
                arguments(new SSLException("read", new SocketTimeoutException("read timed out")), "timeout"),
                // 握手或读写途中断开。
                arguments(new SSLException("closed", new EOFException()), "disconnected"),
                arguments(new SSLException("reset", new SocketException("Connection reset")), "disconnected"),
                arguments(new SSLException("closed", new ClosedChannelException()), "disconnected"),
                arguments(new SslClosedEngineException("engine closed"), "disconnected"),
                arguments(stacklessHandshakeException(), "disconnected"),
                // 收到对方的告警：不计。
                arguments(new SSLException("Received fatal alert: bad_certificate"), null),
                arguments(new SSLHandshakeException("Received fatal alert: handshake_failure"), null),
                // 其余 I/O 异常与 reactor-netty 的中断：断开。
                arguments(new IOException("Broken pipe"), "disconnected"),
                arguments(new EOFException(), "disconnected"),
                arguments(new SocketException("Connection reset"), "disconnected"),
                arguments(new AbortedException("Connection prematurely closed BEFORE response"), "disconnected"),
                arguments(new RuntimeException(new AbortedException("Connection prematurely closed DURING response")),
                        "disconnected"),
                // 其余：不计。
                arguments(new IllegalStateException("bug"), null),
                arguments(new RuntimeException(), null));
    }

    /** Netty 握手途中断开时抛的异常，类不公开，只能经它自己的工厂方法造。 */
    private static Throwable stacklessHandshakeException() {
        try {
            Class<?> type = Class.forName("io.netty.handler.ssl.StacklessSSLHandshakeException");
            Method newInstance = type.getDeclaredMethod("newInstance", String.class, Class.class, String.class);
            newInstance.setAccessible(true);
            return (Throwable) newInstance.invoke(null, "Connection closed while SSL/TLS handshake was in progress",
                    HttpFailuresTest.class, "stacklessHandshakeException");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
