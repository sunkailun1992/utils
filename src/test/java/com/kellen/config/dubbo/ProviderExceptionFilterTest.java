package com.kellen.config.dubbo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.kellen.config.dubbo.tls.ServiceIdentityFilter;
import com.kellen.config.dubbo.tls.TxnTokenProviderFilter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.serialize.ObjectOutput;
import org.apache.dubbo.common.serialize.Serialization;
import org.apache.dubbo.common.utils.SerializeSecurityConfigurator;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.metrics.filter.MetricsProviderFilter;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.filter.EchoFilter;
import org.apache.dubbo.rpc.filter.ExceptionFilter;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 提供方异常的出口整形（设计补充“提供方异常的出口整形”）：离开提供方的异常只剩三种一定传得过去的形状，即状态异常（同码、描述原样）、
 * {@link RpcException} 本类（同码、消息原样）和一句固定的 {@link RuntimeException}；都不带原因、被抑制的异常和栈，描述与消息截到
 * 1,024 字。里层同步抛出、方法结果里带回、结果以异常完成，三条路都管；原异常只记在提供方日志里。
 *
 * <p>过滤器由 Dubbo 按 SPI 创建，用例从模块的扩展加载器取出同一个实例。服务群的服务端 span 由 OTel Java agent 的 Dubbo 过滤器开（顺序
 * −1，在整形里面），用例按它的做法在里层开一个 span，看整形记的日志是否带上它。</p>
 */
class ProviderExceptionFilterTest {

    /**
     * OTel Java agent 2.33.1（服务群锁定的版本）里 Dubbo 服务端过滤器 {@code OpenTelemetryServerFilter} 的顺序，从 agent 的字节码核对：
     * {@code @Activate(group = "provider", order = -1)}。
     */
    private static final int AGENT_SERVER_FILTER_ORDER = -1;

    /** 里层服务端 span 的标识（W3C Trace Context 规范里的示例值）。 */
    private static final SpanContext SERVER_SPAN = SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331",
            TraceFlags.getSampled(), TraceState.getDefault());

    /** 原异常的消息都带这个标记，调用方收到的异常里不应出现。 */
    private static final String SECRET = "row-42";

    private static final String FIXED_SENTENCE = "Internal error processing RetryProbeService#read";

    private static final String CALLER = "caller-app";

    /** 记下的日志，各带记它那一刻的 span：agent 正是在这一刻取当前上下文，把 trace_id、span_id 写进这条日志。 */
    private final List<Logged> logs = Collections.synchronizedList(new ArrayList<>());

    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            logs.add(new Logged(event, Span.current().getSpanContext()));
        }
    };

    private final Logger logger = (Logger) LoggerFactory.getLogger(ProviderExceptionFilter.class);

    private FrameworkModel framework;

    private ModuleModel module;

    @BeforeEach
    void newModel() {
        framework = new FrameworkModel();
        module = framework.newApplication().getDefaultModule();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void destroyModel() {
        logger.detachAppender(appender);
        framework.destroy();
    }

    /** 方法抛出的业务异常：调用方只拿到一句固定的话，不带原类名、原消息、原因、被抑制的异常和栈。 */
    @Test
    void businessExceptionsBecomeOneFixedSentence() {
        NoSuchElementException thrown = new NoSuchElementException(SECRET);
        thrown.initCause(new IllegalStateException(SECRET));
        thrown.addSuppressed(new IllegalArgumentException(SECRET));

        Result result = filter().invoke(method(returning(thrown)), invocation());

        assertFixedSentence(result.getException());
    }

    /** 带原因的“过载”状态：整形后同码、同描述，没有原因，调用方仍判为过载、不重试。 */
    @Test
    void statusKeepsItsCodeAndDescription() {
        StatusRpcException thrown = TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED).withDescription("busy")
                .withCause(new ExecutionException(new TimeoutException(SECRET))).asException();

        Throwable shaped = filter().invoke(method(returning(thrown)), invocation()).getException();

        assertThat(shaped).isExactlyInstanceOf(StatusRpcException.class).isNotSameAs(thrown).hasNoCause();
        TriRpcStatus status = ((StatusRpcException) shaped).getStatus();
        assertThat(status.code).isEqualTo(TriRpcStatus.Code.RESOURCE_EXHAUSTED);
        assertThat(status.description).isEqualTo("busy");
        assertThat(status.cause).isNull();
        assertStripped(shaped);
        assertThat(DubboFailureClassifier.classify((StatusRpcException) shaped, false, false))
                .isEqualTo(DubboFailureCategory.OVERLOADED);
    }

    /** {@link RpcException}（含子类）整形成 {@code RpcException} 本类：同码、同消息，没有原因。 */
    @Test
    void rpcExceptionKeepsItsCode() {
        RpcException thrown = new RpcException(RpcException.FORBIDDEN_EXCEPTION, "denied",
                new ExecutionException(new TimeoutException(SECRET)));
        RpcException subclass = new RpcException(RpcException.TIMEOUT_EXCEPTION, "slow downstream") {
        };

        Throwable shaped = filter().invoke(method(returning(thrown)), invocation()).getException();
        Throwable shapedSubclass = filter().invoke(method(returning(subclass)), invocation()).getException();

        assertThat(shaped).isExactlyInstanceOf(RpcException.class).hasMessage("denied").hasNoCause();
        assertThat(((RpcException) shaped).getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION);
        assertStripped(shaped);
        assertThat(shapedSubclass).isExactlyInstanceOf(RpcException.class).hasMessage("slow downstream");
        assertThat(((RpcException) shapedSubclass).getCode()).isEqualTo(RpcException.TIMEOUT_EXCEPTION);
    }

    /** 描述与消息截到 1,024 字；没有描述、没有消息的照旧没有。 */
    @Test
    void longMessagesAreCut() {
        String text = "x".repeat(5_000);

        Throwable status = filter().invoke(method(returning(TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                .withDescription(text).asException())), invocation()).getException();
        Throwable rpc = filter().invoke(method(returning(new RpcException(RpcException.FORBIDDEN_EXCEPTION, text))),
                invocation()).getException();
        Throwable bareStatus = filter().invoke(method(returning(TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                .asException())), invocation()).getException();
        Throwable bareRpc = filter().invoke(method(returning(new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                (String) null))), invocation()).getException();

        assertThat(((StatusRpcException) status).getStatus().description).isEqualTo(text.substring(0, 1024));
        assertThat(rpc.getMessage()).isEqualTo(text.substring(0, 1024));
        assertThat(((StatusRpcException) bareStatus).getStatus().description).isNull();
        assertThat(bareRpc.getMessage()).isNull();
    }

    /**
     * 三条路都整形：里层同步抛出（非 {@code RpcException} 与 {@code Error} 换成固定的话，{@code RpcException} 保留码）；结果里带异常
     * （真实链里结果都是 {@code AsyncRpcResult}，普通的 {@code AppResponse} 也照样整形）；结果以 {@code CompletionException} 完成，
     * 已完成的与稍后才完成的各一例，都变成正常完成、结果里带整形后的异常。
     */
    @Test
    void allThreePathsAreShaped() {
        assertThatThrownBy(() -> filter().invoke(method(throwing(new IllegalStateException(SECRET))), invocation()))
                .satisfies(ProviderExceptionFilterTest::assertFixedSentence);
        assertThatThrownBy(() -> filter().invoke(method(ignored -> {
            throw new StackOverflowError(SECRET);
        }), invocation())).satisfies(ProviderExceptionFilterTest::assertFixedSentence);
        assertThatThrownBy(() -> filter().invoke(method(throwing(new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                "denied", new ExecutionException(new TimeoutException(SECRET))))), invocation()))
                .isExactlyInstanceOf(RpcException.class).hasMessage("denied").hasNoCause()
                .satisfies(failure -> assertThat(((RpcException) failure).getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));

        assertFixedSentence(filter().invoke(method(returning(new UnsupportedOperationException(SECRET))), invocation())
                .getException());
        assertFixedSentence(filter().invoke(method(invocation -> {
            AppResponse plain = new AppResponse(invocation);
            plain.setException(new UnsupportedOperationException(SECRET));
            return plain;
        }), invocation()).getException());

        Result failedEarly = filter().invoke(method(invocation -> new AsyncRpcResult(
                CompletableFuture.failedFuture(new CompletionException(new NoSuchElementException(SECRET))), invocation)),
                invocation());
        assertCompletedNormallyWithTheFixedSentence(failedEarly);

        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        Result failedLater = filter().invoke(method(invocation -> new AsyncRpcResult(pending, invocation)), invocation());
        pending.completeExceptionally(new CompletionException(new NoSuchElementException(SECRET)));
        assertCompletedNormallyWithTheFixedSentence(failedLater);
    }

    /** 成功的结果原样放过，不记日志。 */
    @Test
    void successfulResultsPassThrough() {
        Result result = filter().invoke(method(invocation -> AsyncRpcResult.newDefaultAsyncResult("read:key", invocation)),
                invocation());

        assertThat(result.hasException()).isFalse();
        assertThat(result.getValue()).isEqualTo("read:key");
        assertThat(logs).isEmpty();
    }

    /**
     * 三种形状用 Dubbo 的 hessian2 在 STRICT（Dubbo 3.2 起缺省）下都能序列化，状态异常靠 utils 白名单里的 {@code TriRpcStatus}；
     * 没整形的 {@code NoSuchElementException} 作对照，不在白名单里，序列化报错。
     */
    @Test
    void theShapesSerializeUnderStrict() {
        Throwable business = filter().invoke(method(returning(new NoSuchElementException(SECRET))), invocation()).getException();
        Throwable rpc = filter().invoke(method(returning(new RpcException(RpcException.FORBIDDEN_EXCEPTION, "denied",
                new ExecutionException(new TimeoutException(SECRET))))), invocation()).getException();
        Throwable status = filter().invoke(method(returning(TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                .withDescription("busy").withCause(new ExecutionException(SECRET, null)).asException())), invocation())
                .getException();

        for (Throwable shaped : List.of(business, rpc, status)) {
            assertThatCode(() -> serialize(shaped)).as(shaped.getClass().getName()).doesNotThrowAnyException();
        }
        assertThatThrownBy(() -> serialize(new NoSuchElementException(SECRET)))
                .hasStackTraceContaining("java.util.NoSuchElementException is not in allow list");
    }

    /**
     * 方法抛出的：一行 ERROR，写明接口、方法和调用方，带原异常（类、消息与栈）。里层同步抛出的不带原因的 {@code RpcException}
     * 是有意的拒绝（各自已有指标或日志），不记。
     */
    @Test
    void methodExceptionsAreLoggedOnce() {
        NoSuchElementException thrown = new NoSuchElementException(SECRET);

        filter().invoke(method(returning(thrown)), invocation());

        assertThat(errors()).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains(RetryProbeService.class.getName(), "read", CALLER);
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(NoSuchElementException.class.getName());
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo(SECRET);
            assertThat(event.getThrowableProxy().getStackTraceElementProxyArray()).isNotEmpty();
        });

        logs.clear();
        assertThatThrownBy(() -> filter().invoke(method(throwing(new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                "denied"))), invocation())).isInstanceOf(RpcException.class);
        assertThatThrownBy(() -> filter().invoke(method(throwing(TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                .withDescription("busy").asException())), invocation())).isInstanceOf(StatusRpcException.class);

        assertThat(errors()).isEmpty();
    }

    /**
     * 其余意外各记一行 ERROR，带原异常：里层同步抛出的非 {@code RpcException}；里层抛出的带原因的 {@code RpcException}（如 Dubbo
     * 调用方法本身失败）；结果以异常完成的，记的是剥掉 {@code CompletionException} 的原因。
     */
    @Test
    void surprisesAreLoggedOnce() {
        assertThatThrownBy(() -> filter().invoke(method(throwing(new IllegalStateException(SECRET))), invocation()));
        assertThatThrownBy(() -> filter().invoke(method(throwing(new RpcException("Failed to invoke remote proxy method read",
                new IllegalArgumentException(SECRET)))), invocation()));
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        filter().invoke(method(invocation -> new AsyncRpcResult(pending, invocation)), invocation());
        pending.completeExceptionally(new CompletionException(new NoSuchElementException(SECRET)));

        assertThat(errors()).extracting(event -> event.getThrowableProxy().getClassName()).containsExactly(
                IllegalStateException.class.getName(), RpcException.class.getName(), NoSuchElementException.class.getName());
        assertThat(errors()).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .contains(RetryProbeService.class.getName(), "read", CALLER));
    }

    /**
     * 整形与记日志自己出错，也不能让原异常或 {@code ExecutionException} 传出去（后者不在白名单里，Dubbo 3.3.7 会断开整条连接）。
     * 用消息一取就抛错的异常：logback 记日志时要取消息。三条路仍回整形后的形状，日志退一步只记原异常的类；取不到消息的
     * {@code RpcException} 回那句固定的话。
     */
    @Test
    void aFailureWhileLoggingStillShapes() {
        assertCompletedNormallyWithTheFixedSentence(filter().invoke(method(returning(new ExplodingMessage())), invocation()));
        assertThatThrownBy(() -> filter().invoke(method(throwing(new ExplodingMessage())), invocation()))
                .satisfies(ProviderExceptionFilterTest::assertFixedSentence);
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        Result later = filter().invoke(method(invocation -> new AsyncRpcResult(pending, invocation)), invocation());
        pending.completeExceptionally(new ExplodingMessage());
        assertCompletedNormallyWithTheFixedSentence(later);
        assertCompletedNormallyWithTheFixedSentence(filter().invoke(method(returning(new ExplodingRpcMessage())), invocation()));

        assertThat(errors()).hasSize(4).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).contains(RetryProbeService.class.getName(), "read", CALLER);
            assertThat(event.getFormattedMessage()).containsAnyOf(ExplodingMessage.class.getName(),
                    ExplodingRpcMessage.class.getName());
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    /**
     * 完成回调整个兜底：整形之外的步骤出错（这里是结果对象一问有没有异常就抛错）时，回调也不以异常完成，换成带固定那句话的新结果；
     * 普通的 {@code AppResponse} 同样。出错的经过各记一行 ERROR。
     */
    @Test
    void aResultThatFailsWhenReadIsStillShaped() {
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        Result later = filter().invoke(method(invocation -> new AsyncRpcResult(pending, invocation)), invocation());
        pending.complete(new UnreadableResponse());
        assertCompletedNormallyWithTheFixedSentence(later);
        assertFixedSentence(filter().invoke(method(invocation -> new UnreadableResponse()), invocation()).getException());

        assertThat(errors()).hasSize(2).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).contains(RetryProbeService.class.getName(), "read", CALLER);
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
        });
    }

    /**
     * 调用方应用名先取附件（Triple 服务端从请求头放进去），没有时退回线程上的 Dubbo 服务上下文。稍后才完成的结果在别的线程上记日志，
     * 那时线程上的服务上下文是别的调用的；接口、方法与调用方在调用进来时就取好，日志写的仍是这次调用的。
     */
    @Test
    void aLaterCompletionLogsTheCallersOwnLabels() throws Exception {
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        RpcContext.getServiceContext().setRemoteApplicationName("caller-in-context");
        try {
            filter().invoke(method(invocation -> new AsyncRpcResult(pending, invocation)), invocationWithoutCaller());
        } finally {
            RpcContext.removeServiceContext();
        }
        ExecutorService completing = Executors.newSingleThreadExecutor();
        try {
            completing.submit(() -> {
                RpcContext.getServiceContext().setRemoteApplicationName("another-call");
                try {
                    pending.completeExceptionally(new NoSuchElementException(SECRET));
                } finally {
                    RpcContext.removeServiceContext();
                }
            }).get();
        } finally {
            completing.shutdownNow();
        }

        assertThat(errors()).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("caller-in-context").doesNotContain("another-call"));
    }

    /**
     * 服务端 span 由 agent 的过滤器在里层开，里层一返回就关掉作用域；整形记日志时它已不是当前上下文。记下上下文的过滤器（在 span 里）
     * 把它存进这次调用，整形记日志时恢复：方法抛出的、里层同步抛出的、稍后在别的线程上以异常完成的，三条日志都带这个 span，记完各自
     * 恢复原来的上下文。在 span 外抛出的（例如 utils 的身份过滤器拒绝时还没有 span）没有可恢复的，照当前上下文记。
     */
    @Test
    void logsCarryTheServerSpan() throws Exception {
        filter().invoke(inServerSpan(captured(method(returning(new NoSuchElementException(SECRET))))), invocation());
        assertThatThrownBy(() -> filter().invoke(inServerSpan(captured(method(throwing(new IllegalStateException(SECRET))))),
                invocation()));
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        filter().invoke(inServerSpan(captured(method(invocation -> new AsyncRpcResult(pending, invocation)))), invocation());
        ExecutorService completing = Executors.newSingleThreadExecutor();
        try {
            SpanContext afterwards = completing.submit(() -> {
                pending.completeExceptionally(new CompletionException(new NoSuchElementException(SECRET)));
                return Span.current().getSpanContext();
            }).get();
            assertThat(afterwards.isValid()).as("完成结果的线程记完日志恢复原来的上下文").isFalse();
        } finally {
            completing.shutdownNow();
        }
        assertThatThrownBy(() -> filter().invoke(method(throwing(new IllegalStateException(SECRET))), invocation()));

        assertThat(errorSpans()).containsExactly(SERVER_SPAN, SERVER_SPAN, SERVER_SPAN, SpanContext.getInvalid());
        assertThat(Span.current().getSpanContext().isValid()).as("调用线程记完日志恢复原来的上下文").isFalse();
    }

    /**
     * 按 {@link ExceptionFilterExclusion} 处理过的服务配置取提供方链：整形在 Dubbo 的指标里面、在其余过滤器（Echo、utils 的身份、
     * 并发上限、事务令牌）外面；记下上下文的在 utils 的并发上限与事务令牌之间。agent 的服务端过滤器不在用例的类路径上，按顺序值核对：
     * 整形在它外面，记下上下文的在它里面。链里没有 Dubbo 的 {@code ExceptionFilter}；不处理时它确实在，避免空过。调用方链里两个都没有。
     */
    @Test
    void itIsOutermostAndDubbosExceptionFilterIsGone() {
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(module);
        new ExceptionFilterExclusion().postProcessServiceConfig(service);

        List<Filter> provider = providerFilters(service.getFilter());

        assertThat(provider).extracting(filter -> filter.getClass().getSimpleName()).containsSubsequence(
                MetricsProviderFilter.class.getSimpleName(), ProviderExceptionFilter.class.getSimpleName(),
                EchoFilter.class.getSimpleName(), ServiceIdentityFilter.class.getSimpleName(),
                ProviderLimitFilter.class.getSimpleName(), ProviderTraceContextCapture.class.getSimpleName(),
                TxnTokenProviderFilter.class.getSimpleName());
        assertThat(ProviderExceptionFilter.class.getAnnotation(Activate.class).order()).isLessThan(AGENT_SERVER_FILTER_ORDER);
        assertThat(ProviderTraceContextCapture.class.getAnnotation(Activate.class).order())
                .isGreaterThan(AGENT_SERVER_FILTER_ORDER);
        assertThat(provider).noneMatch(ExceptionFilter.class::isInstance);
        assertThat(providerFilters(null)).hasAtLeastOneElementOfType(ExceptionFilter.class);
        assertThat(module.getExtensionLoader(Filter.class).getActivateExtension(url(),
                CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER))
                .noneMatch(filter -> filter instanceof ProviderExceptionFilter || filter instanceof ProviderTraceContextCapture);
    }

    private static void assertFixedSentence(Throwable shaped) {
        assertThat(shaped).isExactlyInstanceOf(RuntimeException.class).hasMessage(FIXED_SENTENCE).hasNoCause();
        assertThat(shaped.toString()).doesNotContain(SECRET);
        assertStripped(shaped);
    }

    private static void assertStripped(Throwable shaped) {
        assertThat(shaped.getSuppressed()).isEmpty();
        assertThat(shaped.getStackTrace()).isEmpty();
    }

    private static void assertCompletedNormallyWithTheFixedSentence(Result result) {
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        assertThat(future).isCompleted();
        assertThat(future.isCompletedExceptionally()).isFalse();
        assertFixedSentence(future.join().getException());
    }

    private List<ILoggingEvent> errors() {
        return errorLogs().stream().map(Logged::event).toList();
    }

    private List<SpanContext> errorSpans() {
        return errorLogs().stream().map(Logged::span).toList();
    }

    private List<Logged> errorLogs() {
        synchronized (logs) {
            return logs.stream().filter(logged -> logged.event().getLevel() == Level.ERROR).toList();
        }
    }

    /** 模块里 Dubbo 创建的那个实例，提供方链用的就是它。 */
    private ProviderExceptionFilter filter() {
        return (ProviderExceptionFilter) module.getExtensionLoader(Filter.class).getExtension("kellenProviderException");
    }

    /** {@link RetryProbeService#read} 的一次调用，带调用方应用名（Triple 服务端从请求头放进附件）。 */
    private static RpcInvocation invocation() {
        RpcInvocation invocation = invocationWithoutCaller();
        invocation.setAttachment(CommonConstants.REMOTE_APPLICATION_KEY, CALLER);
        return invocation;
    }

    /** {@link RetryProbeService#read} 的一次调用，附件里没有调用方应用名。 */
    private static RpcInvocation invocationWithoutCaller() {
        return new RpcInvocation(null, "read", RetryProbeService.class.getName(), RetryProbeService.class.getName(),
                new Class<?>[] {String.class}, new Object[] {"key"});
    }

    private static Function<Invocation, Result> returning(Throwable failure) {
        return invocation -> AsyncRpcResult.newDefaultAsyncResult(failure, invocation);
    }

    private static Function<Invocation, Result> throwing(RuntimeException failure) {
        return ignored -> {
            throw failure;
        };
    }

    private ProbeInvoker method(Function<Invocation, Result> behaviour) {
        return new ProbeInvoker(url(), behaviour);
    }

    /**
     * 照 agent 的 Dubbo 服务端过滤器做：开 span 设为当前上下文再调里层，里层返回或抛出就关掉作用域（服务端的 span 随即结束）。
     *
     * @param next 里层
     * @return 包了一层服务端 span 的调用者
     */
    private static ProbeInvoker inServerSpan(Invoker<RetryProbeService> next) {
        return new ProbeInvoker(next.getUrl(), invocation -> {
            try (Scope ignored = Context.root().with(Span.wrap(SERVER_SPAN)).makeCurrent()) {
                return next.invoke(invocation);
            }
        });
    }

    /**
     * @param next 里层
     * @return 先经过记下上下文的过滤器（模块里 Dubbo 按 SPI 创建的那个实例）再到里层的调用者
     */
    private ProbeInvoker captured(Invoker<RetryProbeService> next) {
        Filter capture = module.getExtensionLoader(Filter.class).getExtension("kellenProviderTraceContextCapture");
        return new ProbeInvoker(next.getUrl(), invocation -> capture.invoke(next, invocation));
    }

    private URL url() {
        return URL.valueOf("tri://provider.test:31001/" + RetryProbeService.class.getName() + "?interface="
                + RetryProbeService.class.getName()).setScopeModel(module);
    }

    private List<Filter> providerFilters(String filter) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put("side", "provider");
        parameters.put("interface", RetryProbeService.class.getName());
        if (filter != null) {
            parameters.put(CommonConstants.SERVICE_FILTER_KEY, filter);
        }
        URL provider = new URL("tri", "provider.test", 31001, RetryProbeService.class.getName(), parameters)
                .setScopeModel(module);
        return module.getExtensionLoader(Filter.class)
                .getActivateExtension(provider, CommonConstants.SERVICE_FILTER_KEY, CommonConstants.PROVIDER);
    }

    /** 用 Dubbo 的 hessian2 序列化：白名单按模块加载（含 utils 的 {@code security/serialize.allowlist}），缺省 STRICT。 */
    private void serialize(Object value) throws IOException {
        module.getBeanFactory().getOrRegisterBean(SerializeSecurityConfigurator.class);
        Serialization hessian2 = module.getExtensionLoader(Serialization.class).getExtension("hessian2");
        ObjectOutput output = hessian2.serialize(url(), new ByteArrayOutputStream());
        output.writeObject(value);
        output.flushBuffer();
    }

    /** 消息一取就抛错的异常。 */
    private static final class ExplodingMessage extends RuntimeException {

        @Override
        public String getMessage() {
            throw new IllegalStateException("getMessage exploded");
        }
    }

    /** 消息一取就抛错的 {@link RpcException}。 */
    private static final class ExplodingRpcMessage extends RpcException {

        ExplodingRpcMessage() {
            super(RpcException.FORBIDDEN_EXCEPTION);
        }

        @Override
        public String getMessage() {
            throw new IllegalStateException("getMessage exploded");
        }
    }

    /** 一问有没有异常就抛错的结果。 */
    private static final class UnreadableResponse extends AppResponse {

        @Override
        public boolean hasException() {
            throw new IllegalStateException("unreadable");
        }
    }

    /**
     * 一条日志与记它那一刻的 span。
     *
     * @param event 日志
     * @param span  记日志那一刻当前上下文里的 span，没有时为无效的标识
     */
    private record Logged(ILoggingEvent event, SpanContext span) {
    }

    /** {@link RetryProbeService} 的提供方端调用者：每次调用交给给定的行为。 */
    private static final class ProbeInvoker implements Invoker<RetryProbeService> {

        private final URL url;

        private final Function<Invocation, Result> behaviour;

        ProbeInvoker(URL url, Function<Invocation, Result> behaviour) {
            this.url = url;
            this.behaviour = behaviour;
        }

        @Override
        public Class<RetryProbeService> getInterface() {
            return RetryProbeService.class;
        }

        @Override
        public Result invoke(Invocation invocation) {
            return behaviour.apply(invocation);
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void destroy() {
        }
    }
}
