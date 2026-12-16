package com.kellen.resilience;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.security.cert.CertificateException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * 内部 HTTP 调用的结果怎么记入熔断（设计稿“什么算失败”）：对方答了不算失败；没等到回答、断开、连不上、对方说过载算失败；
 * 自己这边拒绝、调用方取消、证书或身份不符、对方的 TLS 告警不计。
 *
 * <p>出错时按下面的规则依次判断，先命中的为准；每条规则都查异常自己和整条原因链。Netty 与 reactor-netty 的类按全限定名比对，
 * 本模块不依赖它们。</p>
 * <ol>
 *     <li>{@link CallRejectedException}、连接池排队超时或排队已满：不计；</li>
 *     <li>调用方自己的线程被中断：{@link InterruptedException}、{@link ClosedByInterruptException}、不是读超时的
 *         {@link InterruptedIOException}，不计（JDK 客户端把中断包成 {@link IOException}，不能当成断开）；</li>
 *     <li>{@link CertificateException}、{@link SSLPeerUnverifiedException}：不计；</li>
 *     <li>{@link ConnectException}、{@link HttpConnectTimeoutException}、{@link UnknownHostException}、
 *         {@link NoRouteToHostException}：{@code connect}；</li>
 *     <li>{@link HttpTimeoutException}、{@link SocketTimeoutException}、{@link TimeoutException}、Netty 的读超时：{@code timeout}；</li>
 *     <li>原因是 {@link EOFException}、{@link SocketException} 或 {@link ClosedChannelException} 的 {@link SSLException}，
 *         Netty 的引擎已关闭、握手途中断开：{@code disconnected}；</li>
 *     <li>其余 {@link SSLException}（收到对方的告警）：不计；</li>
 *     <li>其余 {@link IOException}、reactor-netty 的中断：{@code disconnected}；</li>
 *     <li>其余：不计。</li>
 * </ol>
 */
public final class HttpFailures {

    private static final Set<String> LOCAL_POOL_REJECTIONS = Set.of(
            "reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException",
            "reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException");

    private static final Set<String> NETTY_TIMEOUTS = Set.of("io.netty.handler.timeout.ReadTimeoutException");

    private static final Set<String> NETTY_DISCONNECTS = Set.of(
            "io.netty.handler.ssl.SslClosedEngineException",
            "io.netty.handler.ssl.StacklessSSLHandshakeException");

    private static final Set<String> REACTOR_NETTY_ABORTS = Set.of("reactor.netty.channel.AbortedException");

    /** 原因链最多查这么多层，防止自引用或极深的包装。 */
    private static final int MAX_DEPTH = 32;

    private HttpFailures() {
    }

    /**
     * 对方回的状态码算不算失败。
     *
     * @param status HTTP 状态码
     * @return 429、502、503、504 是失败；其余（含 500、501 与其他 4xx）都是对方的回答
     */
    public static boolean countsAsFailure(int status) {
        return status == 429 || status == 502 || status == 503 || status == 504;
    }

    /**
     * 出错时的失败类别。
     *
     * @param failure 调用抛出的异常
     * @return {@code connect}、{@code timeout} 或 {@code disconnected}；空表示不计入熔断
     */
    public static Optional<String> category(Throwable failure) {
        if (anyInChain(failure, t -> t instanceof CallRejectedException || isA(t, LOCAL_POOL_REJECTIONS))) {
            return Optional.empty();
        }
        if (anyInChain(failure, HttpFailures::interruptedCaller)) {
            return Optional.empty();
        }
        if (anyInChain(failure, t -> t instanceof CertificateException || t instanceof SSLPeerUnverifiedException)) {
            return Optional.empty();
        }
        if (anyInChain(failure, t -> t instanceof ConnectException || t instanceof HttpConnectTimeoutException
                || t instanceof UnknownHostException || t instanceof NoRouteToHostException)) {
            return Optional.of("connect");
        }
        if (anyInChain(failure, t -> t instanceof HttpTimeoutException || t instanceof SocketTimeoutException
                || t instanceof TimeoutException || isA(t, NETTY_TIMEOUTS))) {
            return Optional.of("timeout");
        }
        if (anyInChain(failure, t -> t instanceof SSLException && closedUnderneath(t.getCause()) || isA(t, NETTY_DISCONNECTS))) {
            return Optional.of("disconnected");
        }
        if (anyInChain(failure, t -> t instanceof SSLException)) {
            return Optional.empty();
        }
        if (anyInChain(failure, t -> t instanceof IOException || isA(t, REACTOR_NETTY_ABORTS))) {
            return Optional.of("disconnected");
        }
        return Optional.empty();
    }

    /** 调用方自己的线程被中断；{@link SocketTimeoutException} 也是 {@link InterruptedIOException}，但它是读超时。 */
    private static boolean interruptedCaller(Throwable failure) {
        return failure instanceof InterruptedException || failure instanceof ClosedByInterruptException
                || failure instanceof InterruptedIOException && !(failure instanceof SocketTimeoutException);
    }

    private static boolean closedUnderneath(Throwable cause) {
        return cause instanceof EOFException || cause instanceof SocketException || cause instanceof ClosedChannelException;
    }

    private static boolean anyInChain(Throwable failure, Predicate<Throwable> rule) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (rule.test(current)) {
                return true;
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return false;
    }

    /** 自己或某个父类的全限定名在表里。 */
    private static boolean isA(Throwable failure, Set<String> classNames) {
        for (Class<?> type = failure.getClass(); type != null; type = type.getSuperclass()) {
            if (classNames.contains(type.getName())) {
                return true;
            }
        }
        return false;
    }
}
