package com.kellen.config.dubbo;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.concurrent.CompletionException;

/**
 * Dubbo 提供方过滤器：出口异常整形，替换 Dubbo 自带的 {@code ExceptionFilter}（设计补充“提供方异常的出口整形”）。
 *
 * <p>Triple 用 Java 接口时，提供方抛出的异常整个用 hessian2 序列化给调用方，连同原因、被抑制的异常和各个字段。对象图里只要有一个类不在
 * Dubbo 的序列化白名单（3.2 起缺省 STRICT）里，编码就失败；Dubbo 再写一次出错响应，同一个流写两遍结尾，Netty 发 GOAWAY 关掉整条
 * 连接，同一连接上的在途调用一起失败（3.3.7 查明；3.3.8 实测整条连接仍会断开，在途调用报 {@code UNAVAILABLE}）。空结果的
 * {@code Optional.get()} 抛的 {@code NoSuchElementException} 就不在白名单里。
 * 所以经过提供方过滤器链出去的异常只留三种一定传得过去的形状：</p>
 * <ul>
 *     <li>Triple 状态异常（{@link StatusRpcException}）：同一个状态码，描述原样。Dubbo 3.3.8 起把它写进 gRPC 状态尾部，调用方读到的描述
 *     前面多一截状态名（{@code RESOURCE_EXHAUSTED : busy}）；</li>
 *     <li>其他 {@link RpcException}（含子类）：{@code RpcException} 本类，同一个码，消息原样；</li>
 *     <li>其余一切（业务异常、JDK 异常、{@code Error}、受检异常）：{@link RuntimeException}，消息固定为
 *     {@code Internal error processing <接口简名>#<方法名>}。</li>
 * </ul>
 * <p>三种都不带原因、被抑制的异常和栈，描述与消息截到 1,024 字（同 Dubbo 写 Triple 状态消息头，{@link TriRpcStatus#limitSizeTo1KB}）。
 * 三个类都在 Dubbo 的缺省白名单里；状态异常 3.3.8 起不再序列化，还在用 3.3.7 的提供方仍会，它的字段类型 {@code TriRpcStatus}
 * 登记在 utils 的 {@code security/serialize.allowlist}。
 * {@code RpcException} 与状态异常是框架或 utils 过滤器有意给出的结果，保留码与消息，相当于 gRPC 显式回的状态；调用方的熔断与重试只看
 * 类别和码，判法不变，“过载”原样穿过一跳。</p>
 *
 * <p>三条路都管：</p>
 * <ol>
 *     <li>里层同步抛出：utils 的身份、并发上限、事务令牌过滤器都这样拒绝；</li>
 *     <li>方法抛出的：Dubbo 放在结果里返回；</li>
 *     <li>结果以异常完成：例如里层过滤器的完成回调抛错，{@code CompletableFuture} 把它包成不在白名单里的 {@code CompletionException}。
 *     改成正常完成、结果里带整形后的异常，Triple 服务端照常按结果里的异常回。</li>
 * </ol>
 * <p>整形与记日志自己出错，也不让异常原样出去：读原异常出错（例如取消息就抛错）时回固定的那句话；记日志出错时退一步只记类名；完成回调
 * 整个兜底，哪一步出错都换成带固定那句话的新结果，回调本身不以异常完成。本进程内（injvm）的调用也经过提供方链，同样整形。不经过
 * 提供方过滤器链的不归这里管：Triple 在链外回的错（请求解码失败、找不到服务或方法）与流式调用的 {@code onError}。</p>
 *
 * <p>原异常只记在提供方日志里，ERROR 一次，带完整原因链，写明接口、方法和调用方应用名。方法抛出的一律记（{@code ExceptionFilter}
 * 不记的受检异常与方法签名里声明的异常也记：它们现在也不再原样发出）。里层同步抛出、不带原因的 {@code RpcException} 是有意的拒绝，
 * 各自已有指标或日志，不记；带原因的（例如 Dubbo 调用方法本身失败，{@code Failed to invoke remote proxy method …}）是意外，记。
 * 其余意外都记。接口、方法与调用方在调用进来时取好：稍后才完成的结果在完成它的线程上记，那时线程上的 Dubbo 服务上下文是别的调用的。
 * 记日志时临时恢复 {@link ProviderTraceContextCapture} 在服务端 span 里记下的上下文，日志带上那个 span 的 trace_id、span_id，与调用方
 * 是同一条链路。span 外的过滤器抛出意外异常时（那时还没有 span）没有可恢复的，照当前上下文记。</p>
 *
 * <p>顺序 {@code -200_000}：在 Dubbo 的 Echo（{@code -110_000}）、ClassLoader（{@code -30_000}）、Generic（{@code -20_000}）、utils 的
 * 身份（{@code -20_000}）与并发上限（{@code -15_000}）、OTel Java agent 的服务端 span（{@code -1}）、utils 的上下文（{@code 0}）与事务令牌
 * （{@code 100}）外面；在 Dubbo 的上下文、性能剖析、链路观测（{@code MIN_VALUE + 50}，Micrometer 1.17.3 上不生效）与指标
 * （{@code MIN_VALUE + 100}）里面，它们正常不抛异常。agent 的 span 因此看到的是原异常（服务群的 agent 配置不发异常事件）。Dubbo 自带的
 * {@code ExceptionFilter} 由 {@link ExceptionFilterExclusion} 从每个服务的链里去掉。过滤器回调（{@code Filter.Listener}）在整条链返回
 * 之后才执行，回调里抛出的不经整形；utils 的提供方过滤器都不用回调，用的是结果的完成阶段，在整形里面。</p>
 *
 * @author 孙凯伦
 */
@Slf4j
@Activate(group = CommonConstants.PROVIDER, order = -200_000)
public class ProviderExceptionFilter implements Filter {

    private static final String CHAIN_THREW = "提供方过滤器链抛出异常，调用方只收到整形后的异常：接口 {}，方法 {}，调用方 {}";

    private static final String METHOD_THREW = "提供方方法抛出异常，调用方只收到整形后的异常：接口 {}，方法 {}，调用方 {}";

    private static final String COMPLETED_EXCEPTIONALLY = "提供方调用的结果以异常完成，调用方只收到整形后的异常：接口 {}，方法 {}，调用方 {}";

    private static final String SHAPING_FAILED = "提供方整形结果时出错，调用方只收到固定的一句话：接口 {}，方法 {}，调用方 {}";

    private static final String LOGGING_FAILED = "提供方记异常日志时出错，只记两者的类：接口 {}，方法 {}，调用方 {}，原异常 {}，记日志时的异常 {}";

    private static final StackTraceElement[] NO_STACK = new StackTraceElement[0];

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public ProviderExceptionFilter() {
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        Call call = Call.of(invoker, invocation);
        Result result;
        try {
            result = invoker.invoke(invocation);
        } catch (Throwable thrown) {
            RuntimeException shaped = call.shape(thrown);
            if (!rejectedOnPurpose(thrown)) {
                call.logError(CHAIN_THREW, thrown);
            }
            throw shaped;
        }
        if (result instanceof AsyncRpcResult async) {
            // 结果在返回前完成时（同步方法都是）回调就在这里执行；之后才完成的，在完成它的线程上执行
            async.setResponseFuture(async.getResponseFuture().handle(call::shaped));
            return async;
        }
        // 真实的链里结果都是 AsyncRpcResult；Dubbo 的另一种结果 AppResponse 也照样整形
        return result instanceof AppResponse plain ? call.shaped(plain, null) : result;
    }

    /**
     * @param thrown 里层同步抛出的异常
     * @return 是不是有意的拒绝：不带原因的 {@link RpcException}，utils 的身份、并发上限、事务令牌过滤器都这样拒绝，各自已有指标或日志
     */
    private static boolean rejectedOnPurpose(Throwable thrown) {
        return thrown instanceof RpcException && thrown.getCause() == null;
    }

    /**
     * @param invoker 调用者
     * @return 服务的接口名：取服务 URL 上的接口（通用调用的提供方实现的是 {@code GenericService}），没有时取调用者的接口
     */
    private static String serviceName(Invoker<?> invoker) {
        URL url = invoker.getUrl();
        String name = url == null ? null : url.getServiceInterface();
        if (name == null || name.isEmpty()) {
            Class<?> type = invoker.getInterface();
            name = type == null ? "unknown" : type.getName();
        }
        return name;
    }

    /**
     * @param invocation 这次调用
     * @return 调用方应用名：Triple 服务端从请求头放进附件，Dubbo 的上下文过滤器再放进服务上下文；都没有时为 {@code unknown}
     */
    private static String callerName(Invocation invocation) {
        String caller = invocation.getAttachment(CommonConstants.REMOTE_APPLICATION_KEY);
        if (caller == null || caller.isEmpty()) {
            caller = RpcContext.getServiceContext().getRemoteApplicationName();
        }
        return caller == null || caller.isEmpty() ? "unknown" : caller;
    }

    private static <T extends Throwable> T stripped(T shaped) {
        shaped.setStackTrace(NO_STACK);
        return shaped;
    }

    /**
     * 这次调用：调用进来时取好的接口、方法与调用方，和调用本身（记日志时从中取服务端 span 的上下文，新建结果时用）。
     *
     * @param invocation 这次调用
     * @param service    接口名
     * @param method     方法名（通用调用取实际调用的方法）
     * @param caller     调用方应用名
     */
    private record Call(Invocation invocation, String service, String method, String caller) {

        static Call of(Invoker<?> invoker, Invocation invocation) {
            return new Call(invocation, serviceName(invoker), RpcUtils.getMethodName(invocation), callerName(invocation));
        }

        /**
         * 整形一个完成了的结果：带异常的就地换成整形后的；以异常完成的，改成正常完成、结果里带整形后的异常。整个兜底：哪一步出错都
         * 换成带固定那句话的新结果，自己不抛（完成回调以异常完成时，Triple 回的是没整形的状态）。
         *
         * @param completed 正常完成时的结果
         * @param failure   以异常完成时的异常
         * @return 整形后的结果
         */
        AppResponse shaped(AppResponse completed, Throwable failure) {
            try {
                if (failure == null) {
                    if (completed != null && completed.hasException()) {
                        Throwable thrown = completed.getException();
                        completed.setException(shape(thrown));
                        logError(METHOD_THREW, thrown);
                    }
                    return completed;
                }
                Throwable thrown = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
                AppResponse response = new AppResponse(invocation);
                response.setException(shape(thrown));
                logError(COMPLETED_EXCEPTIONALLY, thrown);
                return response;
            } catch (Throwable unexpected) {
                AppResponse response = new AppResponse(invocation);
                response.setException(internalError());
                logError(SHAPING_FAILED, unexpected);
                return response;
            }
        }

        /**
         * 换成三种一定传得过去的形状之一，不带原因、被抑制的异常和栈。读原异常出错（例如取消息就抛错）时回固定的那句话。
         *
         * @param thrown 原异常
         * @return 整形后的异常
         */
        RuntimeException shape(Throwable thrown) {
            try {
                return kept(thrown);
            } catch (Throwable unreadable) {
                return internalError();
            }
        }

        private RuntimeException kept(Throwable thrown) {
            if (thrown instanceof StatusRpcException status && status.getStatus() != null) {
                TriRpcStatus kept = TriRpcStatus.fromCode(status.getStatus().code);
                String description = status.getStatus().description;
                return stripped((description == null ? kept : kept.withDescription(TriRpcStatus.limitSizeTo1KB(description)))
                        .asException());
            }
            if (thrown instanceof RpcException rpc) {
                String message = rpc.getMessage();
                return stripped(new RpcException(rpc.getCode(), message == null ? null : TriRpcStatus.limitSizeTo1KB(message)));
            }
            return internalError();
        }

        /**
         * @return 固定的那句话 {@code Internal error processing <接口简名>#<方法名>}，截到 1,024 字
         */
        private RuntimeException internalError() {
            return stripped(new RuntimeException(TriRpcStatus.limitSizeTo1KB(
                    "Internal error processing " + service.substring(service.lastIndexOf('.') + 1) + "#" + method)));
        }

        /**
         * 记一行 ERROR，带原异常，在服务端 span 的上下文里：临时恢复 {@link ProviderTraceContextCapture} 记下的上下文，记完恢复当前线程
         * 原来的。记不下来时（例如原异常取消息就抛错，logback 要取）退一步只记两者的类；仍记不下来就不记：出口不能因为记日志抛出。
         *
         * @param pattern 日志模板，占位依次是接口、方法、调用方
         * @param thrown  原异常
         */
        void logError(String pattern, Throwable thrown) {
            try {
                Context captured = ProviderTraceContextCapture.captured(invocation);
                try (Scope ignored = captured == null ? Scope.noop() : captured.makeCurrent()) {
                    try {
                        log.error(pattern, service, method, caller, thrown);
                    } catch (Throwable loggingFailure) {
                        log.error(LOGGING_FAILED, service, method, caller, thrown.getClass().getName(),
                                loggingFailure.getClass().getName());
                    }
                }
            } catch (Throwable stillFailing) {
                // 退一步也记不下来，不再记
            }
        }
    }
}
