package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.UnprocessedRequestFilter;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.rpc.ServerExpectation;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 建流工厂没装身份桥时：JVM 启动模式是 off 就交给内置工厂；不是 off 就拒绝，不建流。
 *
 * <p>装了身份桥时把“连接未就绪”与身份拒绝分开：取不到连接、握手在本次调用剩余时间内没完成、握手途中连接断开，都还没发请求帧，
 * 标“未发出”交给统一重试，不记身份判定；只有 TLS 层报错才按握手失败拒绝。握手的另一端用 Netty 本地通道模拟，不经网络。</p>
 */
class ServerIdentityClientStreamFactoryTest {

    private static final String SERVICE = "com.kellen.rpc.user.UserRpcService";

    private static final SpiffeId USER = SpiffeId.forService("github-dev", "user");

    private final ServerIdentityClientStreamFactory factory = new ServerIdentityClientStreamFactory();

    private final TestPki pki = TestPki.create("github-dev");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final EventLoopGroup loop = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());

    private FrameworkModel framework;

    private ApplicationModel application;

    private AbstractConnectionClient client;

    private Channel server;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        client = mock(AbstractConnectionClient.class);
        when(client.getUrl()).thenReturn(URL.valueOf("tri://127.0.0.1:50051/" + SERVICE).setScopeModel(application));
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
        FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        DubboIdentityBridge.clear();
        if (server != null) {
            server.close().syncUninterruptibly();
        }
        loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        framework.destroy();
    }

    @Test
    void notInstalledInAJvmStartedOffLeavesTheStreamToTheBuiltInFactory() {
        assertThat(factory.createClientStream(client, framework, Runnable::run, null, null)).isNull();
    }

    @Test
    void notInstalledInAJvmStartedOnIsRejected() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(RpcSecurityMode.PERMISSIVE);

        assertThatThrownBy(() -> factory.createClientStream(client, framework, Runnable::run, null, null))
                .isInstanceOfSatisfying(RpcException.class,
                        failure -> assertThat(failure.getCode()).as(failure.getMessage()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));
    }

    @Test
    void noConnectionIsNotReadyAndTheRequestCountsAsNotSent() {
        install();
        when(client.getChannel(true)).thenReturn(null);
        RpcInvocation invocation = new RpcInvocation();

        RpcException failure = createWithin(invocation, Duration.ofSeconds(1));

        assertThat(failure.getCode()).as(failure.getMessage()).isEqualTo(RpcException.NETWORK_EXCEPTION);
        assertThat(UnprocessedRequestFilter.isMarkedNotSent(invocation)).isTrue();
        assertThat(identityDecisions()).isZero();
    }

    /** 握手等待不超过本次调用的剩余时间（固定上限 3 秒）：剩余 200 毫秒就只等 200 毫秒。 */
    @Test
    void handshakeStillRunningAtTheCallDeadlineIsNotReadyWithoutWaitingTheFullThreeSeconds() throws Exception {
        install();
        when(client.getChannel(true)).thenReturn(tlsClientTo(peer -> { }));
        RpcInvocation invocation = new RpcInvocation();

        long started = System.nanoTime();
        RpcException failure = createWithin(invocation, Duration.ofMillis(200));
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(failure.getCode()).as(failure.getMessage()).isEqualTo(RpcException.NETWORK_EXCEPTION);
        assertThat(UnprocessedRequestFilter.isMarkedNotSent(invocation)).isTrue();
        assertThat(took).isLessThan(Duration.ofSeconds(2));
        assertThat(identityDecisions()).isZero();
    }

    @Test
    void connectionClosedDuringTheHandshakeIsNotReady() throws Exception {
        install();
        AtomicReference<Channel> peer = new AtomicReference<>();
        when(client.getChannel(true)).thenReturn(tlsClientTo(peer::set));
        RpcInvocation invocation = new RpcInvocation();

        RpcException failure = createWhileWaiting(invocation, () -> peer.get().close());

        assertThat(failure.getCode()).as(failure.getMessage()).isEqualTo(RpcException.NETWORK_EXCEPTION);
        assertThat(UnprocessedRequestFilter.isMarkedNotSent(invocation)).isTrue();
        assertThat(identityDecisions()).isZero();
    }

    @Test
    void tlsErrorDuringTheHandshakeIsStillRejectedAsAHandshakeFailure() throws Exception {
        install();
        AtomicReference<Channel> peer = new AtomicReference<>();
        when(client.getChannel(true)).thenReturn(tlsClientTo(peer::set));
        RpcInvocation invocation = new RpcInvocation();

        RpcException failure = createWhileWaiting(invocation, () -> peer.get().writeAndFlush(
                Unpooled.copiedBuffer("HTTP/1.1 400 Bad Request\r\n\r\n", StandardCharsets.US_ASCII)));

        assertThat(failure.getCode()).as(failure.getMessage()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION);
        assertThat(UnprocessedRequestFilter.isMarkedNotSent(invocation)).isFalse();
        assertThat(decisions("rejected", "handshake_failed")).isEqualTo(1.0);
    }

    private void install() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(STRICT);
        properties.setTrustDomain("github-dev");
        properties.setServices(TlsDubboHarness.rules("user", "ai"));
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "ai"),
                new RpcAccessPolicy(() -> properties), STRICT));
    }

    /** 在调用线程上放好本次调用的期望与截止时间，然后建流，返回抛出的异常。 */
    private RpcException createWithin(RpcInvocation invocation, Duration remaining) {
        try (ServerExpectationHolder.Scope ignored = ServerExpectationHolder.enter(SERVICE, new ServerExpectation.Exact(USER),
                invocation, System.nanoTime() + remaining.toNanos())) {
            RpcException failure = catchThrowableOfType(RpcException.class,
                    () -> factory.createClientStream(client, framework, Runnable::run, null, null));
            assertThat(failure).as("建流应当失败").isNotNull();
            return failure;
        }
    }

    /** 在另一个线程里建流（剩余时间 3 秒），等它进入握手等待后执行 {@code whileWaiting}。 */
    private RpcException createWhileWaiting(RpcInvocation invocation, Runnable whileWaiting) throws Exception {
        CompletableFuture<RpcException> outcome = new CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                outcome.complete(createWithin(invocation, Duration.ofSeconds(3)));
            } catch (Throwable e) {
                outcome.completeExceptionally(e);
            }
        }, "stream-factory-test");
        worker.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (worker.getState() != Thread.State.TIMED_WAITING && !outcome.isDone()) {
            assertThat(System.nanoTime()).as("等建流进入握手等待").isLessThan(deadline);
            Thread.onSpinWait();
        }
        whileWaiting.run();
        return outcome.get(5, TimeUnit.SECONDS);
    }

    /** 连上一个本地对端，客户端一侧装 TLS（握手随连接开始）；对端不做 TLS，连上后交给 {@code onPeer}。 */
    private Channel tlsClientTo(Consumer<Channel> onPeer) throws Exception {
        LocalAddress address = new LocalAddress("stream-factory-" + UUID.randomUUID());
        server = new ServerBootstrap().group(loop).channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel peer) {
                        peer.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) {
                                onPeer.accept(ctx.channel());
                                ctx.fireChannelActive();
                            }
                        });
                    }
                }).bind(address).sync().channel();
        SslContext tls = SslContextBuilder.forClient().build();
        return new Bootstrap().group(loop).channel(LocalChannel.class)
                .handler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel channel) {
                        channel.pipeline().addLast(tls.newHandler(channel.alloc()));
                    }
                }).connect(address).sync().channel();
    }

    private double identityDecisions() {
        return registry.find("fleet.rpc.identity.decisions").counters().stream().mapToDouble(counter -> counter.count()).sum();
    }

    private double decisions(String result, String reason) {
        var counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", "consumer", "service", SERVICE, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
