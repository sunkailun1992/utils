package com.kellen.config.dubbo;

import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataIntegrityViolationException;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 连接下提供方异常的出口整形（设计补充“提供方异常的出口整形”）：提供方与调用端都在本进程，调用端经
 * {@link InterruptingTcpProxy}（只转发）连到提供方，所有调用走同一条连接。
 *
 * <p>8 个调用停在提供方方法里时，另一个调用让提供方抛出 12-16 实测里会断连接的 5 种异常，以及 Spring 的异常、{@code Error} 与带原因的
 * 状态异常。整形前，对象图里有类不在 Dubbo 序列化白名单（STRICT）里时编码失败，Dubbo 断开整条连接（3.3.8 仍是），8 个调用一起
 * 失败；Spring 的异常由 Dubbo 的 {@code ExceptionFilter} 把整段栈放进消息发给调用方。整形后调用方只收到约定的形状，
 * 8 个调用照常返回，连接只建过一次。停住的调用用 {@code write}（没声明幂等）：发出后断开的失败不重试，断连接时用例一定是红的。</p>
 *
 * <p>提供方发回的 {@code RpcException} 与状态异常，调用方 Dubbo 的 {@code RpcExceptionFilter} 会重新抛出，{@code AsyncRpcResult} 取结果时
 * 再包一层（{@code RpcException} 套 {@code ExecutionException}），这两种在原因链的底部核对；整形前就是这样，熔断与重试按原因链分类。</p>
 */
class ProviderExceptionTripleIntegrationTest {

    private static final int HELD = 8;

    /** 各种异常的原消息都带这个标记，调用方收到的异常里不应出现（状态异常的描述、{@code RpcException} 的消息除外）。 */
    private static final String SECRET = "row-42";

    private static final String FIXED_SENTENCE = "Internal error processing RetryProbeService#write";

    private final HoldingProvider provider = new HoldingProvider();

    private FrameworkModel framework;

    private ModuleModel module;

    private ServiceConfig<RetryProbeService> service;

    private ReferenceConfig<RetryProbeService> reference;

    private InterruptingTcpProxy proxy;

    @BeforeEach
    void exportBehindTheProxy() throws Exception {
        framework = new FrameworkModel();
        ApplicationModel application = framework.defaultApplication();
        // 只测 Triple RPC：不经 Spring 启动的 Dubbo 拿不到 Spring 上下文，Triple 的 Spring REST 适配器会导出失败。
        application.modelEnvironment().updateAppConfigMap(Map.of("dubbo.protocol.triple.rest.enabled", "false"));
        ApplicationConfig applicationConfig = new ApplicationConfig("provider-exception-test");
        applicationConfig.setQosEnable(false);
        applicationConfig.setShutwait("100");
        application.getApplicationConfigManager().setApplication(applicationConfig);
        module = application.newModule();

        service = new ServiceConfig<>(module);
        service.setInterface(RetryProbeService.class);
        service.setRef(provider);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        ProtocolConfig protocol = new ProtocolConfig("tri", DubboTestPorts.free());
        protocol.setHost(InetAddress.getLoopbackAddress().getHostAddress());
        service.setProtocol(protocol);
        service.export();

        // Dubbo 连本机回环地址时会换成本机地址（NetUtils#filterLocalHost），代理就监听那个地址。
        proxy = InterruptingTcpProxy.start(InetAddress.getByName(NetUtils.getLocalHost()),
                service.getExportedUrls().get(0).getPort());
    }

    @AfterEach
    void stopDubboAndProxy() throws Exception {
        provider.release.countDown();
        if (reference != null) {
            reference.destroy();
        }
        service.unexport();
        proxy.close();
        framework.destroy();
    }

    /**
     * 同一连接上 8 个调用停在提供方方法里，另一个调用出错：调用方收到约定的形状，提供方只执行了它一次，8 个调用全部照常返回，
     * 代理只接过一条连接（没有断开重连）。
     */
    @ParameterizedTest
    @EnumSource(Thrown.class)
    void aFailingCallLeavesTheOthersOnTheConnectionAlone(Thrown thrown) throws Exception {
        RetryProbeService probe = reference();
        assertThat(probe.write("warm")).isEqualTo("write:warm");
        ExecutorService callers = Executors.newFixedThreadPool(HELD);
        try {
            List<Future<String>> held = new ArrayList<>();
            for (int i = 0; i < HELD; i++) {
                held.add(callers.submit(() -> probe.write(HoldingProvider.HOLD)));
            }
            assertThat(provider.entered.await(5, TimeUnit.SECONDS)).as("8 个调用都已进入提供方方法").isTrue();

            assertThatThrownBy(() -> probe.write(thrown.name())).satisfies(thrown.expectedAtTheCaller);

            provider.release.countDown();
            for (Future<String> call : held) {
                assertThat(call.get(5, TimeUnit.SECONDS)).isEqualTo("write:" + HoldingProvider.HOLD);
            }
        } finally {
            callers.shutdownNow();
        }
        assertThat(provider.calls(thrown.name())).isOne();
        // 只建过一条连接是被测的性质，而且是确定的：Triple 对同一地址只用一条连接，引用是懒加载的，热身调用建好它；
        // 再出现第二条，只能是这条被断开后重连
        assertThat(proxy.acceptedConnections()).isOne();
    }

    /** 直连提供方（经代理）的引用，超时 5 秒。 */
    private RetryProbeService reference() {
        reference = new ReferenceConfig<>(module);
        reference.setInterface(RetryProbeService.class);
        reference.setUrl("tri://" + NetUtils.getLocalHost() + ":" + proxy.port() + "/" + RetryProbeService.class.getName());
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        reference.setTimeout(5000);
        return reference.get();
    }

    /** 业务异常、{@code Error} 与 Spring 的异常：调用方收到恰好是 {@link RuntimeException}，消息是固定的一句话，没有原因。 */
    private static void fixedSentence(Throwable failure) {
        assertThat(failure).isExactlyInstanceOf(RuntimeException.class).hasMessage(FIXED_SENTENCE).hasNoCause();
        assertThat(failure.getSuppressed()).isEmpty();
        assertThat(stackTraceOf(failure)).doesNotContain(SECRET);
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }

    /** 异常打印出来的全文：类、消息、栈，连同整条原因链与被抑制的异常。 */
    private static String stackTraceOf(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    /** 提供方方法抛出的异常（{@link #name()} 是调用的 key），以及调用方应当收到的形状。 */
    enum Thrown {

        NO_SUCH_ELEMENT(() -> new NoSuchElementException(SECRET), ProviderExceptionTripleIntegrationTest::fixedSentence),

        UNSUPPORTED_OPERATION(() -> new UnsupportedOperationException(SECRET),
                ProviderExceptionTripleIntegrationTest::fixedSentence),

        /** 原因的类（{@link DateTimeException}）不在白名单里。 */
        ILLEGAL_ARGUMENT_WITH_UNLISTED_CAUSE(() -> new IllegalArgumentException(SECRET, new DateTimeException(SECRET)),
                ProviderExceptionTripleIntegrationTest::fixedSentence),

        /**
         * 同步调下游失败时的样子：原因是 {@link ExecutionException}，不在白名单里。提供方发回的整形后同码、同消息、没有原因，在调用方
         * 原因链的底部；调用方判为“其它”，整条原因链里没有原异常的内容。
         */
        RPC_EXCEPTION_WITH_EXECUTION_CAUSE(
                () -> new RpcException(RpcException.FORBIDDEN_EXCEPTION, "downstream refused",
                        new ExecutionException(new TimeoutException(SECRET))),
                failure -> {
                    assertThat(failure).isInstanceOf(RpcException.class);
                    assertThat(rootCause(failure)).isExactlyInstanceOf(RpcException.class).hasMessage("downstream refused");
                    assertThat(((RpcException) rootCause(failure)).getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION);
                    assertThat(DubboFailureClassifier.classify((RpcException) failure, false, false))
                            .isEqualTo(DubboFailureCategory.OTHER);
                    assertThat(stackTraceOf(failure)).doesNotContain(SECRET);
                }),

        /** 被抑制的异常（{@link ConcurrentModificationException}）不在白名单里。 */
        ILLEGAL_STATE_WITH_UNLISTED_SUPPRESSED(() -> {
            IllegalStateException failure = new IllegalStateException(SECRET);
            failure.addSuppressed(new ConcurrentModificationException(SECRET));
            return failure;
        }, ProviderExceptionTripleIntegrationTest::fixedSentence),

        SPRING(() -> new DataIntegrityViolationException(SECRET), ProviderExceptionTripleIntegrationTest::fixedSentence),

        ERROR(() -> new StackOverflowError(SECRET), ProviderExceptionTripleIntegrationTest::fixedSentence),

        /** 消息一取就抛错的业务异常：提供方记日志时 logback 要取消息。整形与记日志出错也照样回固定的话，不断连接。 */
        MESSAGE_THROWS(ExplodingMessage::new, ProviderExceptionTripleIntegrationTest::fixedSentence),

        /**
         * 带原因的“过载”状态（原因的类不在白名单里）：提供方发回的整形后同码、同描述、没有原因，在调用方原因链的底部；调用方仍判为
         * 过载、不重试，整条原因链里没有原异常的内容。描述前面的状态名是 Dubbo 3.3.8 经 gRPC 状态尾部传时加的（取的是异常的消息）。
         */
        STATUS_WITH_CAUSE(
                () -> TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED).withDescription("busy")
                        .withCause(new ExecutionException(new TimeoutException(SECRET))).asException(),
                failure -> {
                    assertThat(failure).isInstanceOf(RpcException.class);
                    assertThat(rootCause(failure)).isInstanceOfSatisfying(StatusRpcException.class, status -> {
                        assertThat(status.getStatus().code).isEqualTo(TriRpcStatus.Code.RESOURCE_EXHAUSTED);
                        assertThat(status.getStatus().description).isEqualTo("RESOURCE_EXHAUSTED : busy");
                    });
                    assertThat(DubboFailureClassifier.classify((RpcException) failure, false, false))
                            .isEqualTo(DubboFailureCategory.OVERLOADED);
                    assertThat(stackTraceOf(failure)).doesNotContain(SECRET);
                });

        private final Supplier<Throwable> failure;

        private final Consumer<Throwable> expectedAtTheCaller;

        Thrown(Supplier<Throwable> failure, Consumer<Throwable> expectedAtTheCaller) {
            this.failure = failure;
            this.expectedAtTheCaller = expectedAtTheCaller;
        }

        /** 在提供方方法里抛出（{@code Error} 与非受检异常原样抛出）。 */
        void throwIt() {
            Throwable thrown = failure.get();
            if (thrown instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) thrown;
        }
    }

    /** 消息一取就抛错的异常。 */
    private static final class ExplodingMessage extends RuntimeException {

        @Override
        public String getMessage() {
            throw new IllegalStateException("getMessage exploded");
        }
    }

    /** 测试提供方：key 为 {@link #HOLD} 的调用停在方法里，直到 {@link #release} 放行；key 是 {@link Thrown} 的名字时抛出它；按 key 记次数。 */
    private static final class HoldingProvider implements RetryProbeService {

        static final String HOLD = "hold";

        private final CountDownLatch entered = new CountDownLatch(HELD);

        private final CountDownLatch release = new CountDownLatch(1);

        private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

        @Override
        public String read(String key) {
            return handle("read", key);
        }

        @Override
        public String write(String key) {
            return handle("write", key);
        }

        @Override
        public CompletableFuture<String> readAsync(String key) {
            return CompletableFuture.completedFuture(handle("readAsync", key));
        }

        private int calls(String key) {
            AtomicInteger count = calls.get(key);
            return count == null ? 0 : count.get();
        }

        private String handle(String method, String key) {
            calls.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
            if (HOLD.equals(key)) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("10 秒内没有放行");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待放行时被中断", interrupted);
                }
            }
            for (Thrown thrown : Thrown.values()) {
                if (thrown.name().equals(key)) {
                    thrown.throwIt();
                }
            }
            return method + ":" + key;
        }
    }
}
