package com.kellen.config.dubbo;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http2.Http2Connection;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamChannel;
import org.apache.dubbo.remoting.http12.netty4.h2.NettyH2StreamChannel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.tri.h12.http2.Http2TripleClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.AbstractTripleClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 守护测试：Dubbo 3.3.7 回收 HTTP/2 流控额度（{@code consumeBytes}）时，先在调用它的业务线程上查连接的流表
 * （{@link Http2Connection#stream(int)}，底层是非线程安全的 IntObjectHashMap），再把回收交给事件循环；客户端
 * {@link Http2TripleClientStream} 与服务端 {@link NettyH2StreamChannel} 都是这样。测试 JVM 开着断言时，事件循环同时删表项会让
 * IntObjectHashMap 抛 AssertionError，Triple 调用卡到超时，所以 build.gradle 只对 IntObjectHashMap 关断言
 * （{@link TestJvmAssertionScopeTest} 核对范围）。
 *
 * <p>上游 Dubbo 3.3 分支提交 d1d1bde70 把查表与回收一起放进事件循环（做法与本测试的写法同上游 NettyH2StreamChannelTest）。这里的
 * 用例失败，说明 Dubbo 已含该修复：删掉 build.gradle 里的 {@code -da:io.netty.util.collection.IntObjectHashMap}、本测试与
 * TestJvmAssertionScopeTest。</p>
 */
class DubboFlowControlOffEventLoopGuardTest {

    private static final String UPGRADED =
            "Dubbo 已在事件循环里查流表（含上游 d1d1bde70）：删掉 build.gradle 里的 -da:io.netty.util.collection.IntObjectHashMap、"
                    + "DubboFlowControlOffEventLoopGuardTest 与 TestJvmAssertionScopeTest";

    @Test
    void serverStreamChannelStillLooksUpTheStreamBeforeHandingOffToTheEventLoop() throws Exception {
        Mocks mocks = new Mocks();
        NettyH2StreamChannel channel = new NettyH2StreamChannel(mocks.streamChannel, null, mocks.connection);

        channel.consumeBytes(10);

        assertThat(lookups(mocks.connection)).as(UPGRADED).isEqualTo(1);
        mocks.runLoopTask();
        verify(mocks.connection.local().flowController()).consumeBytes(mocks.stream, 10);
    }

    @Test
    void clientStreamStillLooksUpTheStreamBeforeHandingOffToTheEventLoop() throws Exception {
        Mocks mocks = new Mocks();
        FrameworkModel framework = new FrameworkModel();
        try {
            Http2TripleClientStream stream = new Http2TripleClientStream(framework, Runnable::run, mock(TripleWriteQueue.class),
                    mock(ClientStream.Listener.class), mocks.streamChannel);
            stream.initStream();
            streamChannelFuture(stream).complete(mocks.streamChannel);

            consumeBytes(stream, 10);

            assertThat(lookups(mocks.connection)).as(UPGRADED).isEqualTo(1);
            mocks.runLoopTask();
            verify(mocks.connection.local().flowController()).consumeBytes(mocks.stream, 10);
        } finally {
            framework.destroy();
        }
    }

    /** 调用 consumeBytes 之后、事件循环任务执行之前，查流表的次数。 */
    private static long lookups(Http2Connection connection) {
        return mockingDetails(connection).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("stream"))
                .count();
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Channel> streamChannelFuture(AbstractTripleClientStream stream) throws Exception {
        Method method = AbstractTripleClientStream.class.getDeclaredMethod("getStreamChannelFuture");
        method.setAccessible(true);
        return (CompletableFuture<Channel>) method.invoke(stream);
    }

    private static void consumeBytes(Http2TripleClientStream stream, int bytes) throws Exception {
        Method method = Http2TripleClientStream.class.getDeclaredMethod("consumeBytes", int.class);
        method.setAccessible(true);
        method.invoke(stream, bytes);
    }

    /** 不在事件循环里的子流通道：事件循环把任务存下来，由测试决定何时执行。 */
    private static final class Mocks {

        final Http2Connection connection = mock(Http2Connection.class, RETURNS_DEEP_STUBS);

        final Http2Stream stream = mock(Http2Stream.class);

        final Http2StreamChannel streamChannel = mock(Http2StreamChannel.class);

        private final AtomicReference<Runnable> pending = new AtomicReference<>();

        Mocks() {
            EventLoop loop = mock(EventLoop.class);
            doAnswer(call -> {
                pending.set(call.getArgument(0));
                return null;
            }).when(loop).execute(any(Runnable.class));
            Http2FrameStream frameStream = mock(Http2FrameStream.class);
            when(frameStream.id()).thenReturn(3);
            when(connection.stream(3)).thenReturn(stream);
            Http2FrameCodec codec = mock(Http2FrameCodec.class);
            when(codec.connection()).thenReturn(connection);
            ChannelHandlerContext context = mock(ChannelHandlerContext.class);
            when(context.handler()).thenReturn(codec);
            ChannelPipeline pipeline = mock(ChannelPipeline.class);
            when(pipeline.context(Http2FrameCodec.class)).thenReturn(context);
            Channel parent = mock(Channel.class);
            when(parent.pipeline()).thenReturn(pipeline);
            when(parent.eventLoop()).thenReturn(loop);
            when(streamChannel.parent()).thenReturn(parent);
            when(streamChannel.stream()).thenReturn(frameStream);
            when(streamChannel.eventLoop()).thenReturn(loop);
        }

        void runLoopTask() {
            assertThat(pending.get()).as("回收交给了事件循环").isNotNull();
            pending.get().run();
        }
    }
}
