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
 * Dubbo 的序列化白名单（3.2 起缺省 STRICT）里，编码就失败；Dubbo 3.3.7 再写一次出错响应，同一个流写两遍结尾，Netty 发 GOAWAY 关掉整条
 * 连接，同一连接上的在途调用全部 {@code CANCELLED}。空结果的 {@code Optional.get()} 抛的 {@code NoSuchElementException} 就不在白名单里。
 * 所以离开提供方的异常只留三种一定传得过去的形状：</p>
 * <ul>
 *     <li>Triple 状态异常（{@link StatusRpcException}）：同一个状态码，描述原样；</li>
 *     <li>其他 {@link RpcException}（含子类）：{@code RpcException} 本类，同一个码，消息原样；</li>
 *     <li>其余一切（业务异常、JDK 异常、{@code Error}、受检异常）：{@link RuntimeException}，消息固定为
 *     {@code Internal error processing <接口简名>#<方法名>}。</li>
 * </ul>
 * <p>三种都不带原因、被抑制的异常和栈，描述与消息截到 1,024 字（同 Dubbo 写 Triple 状态消息头，{@link TriRpcStatus#limitSizeTo1KB}）。
 * 三个类都在 Dubbo 的缺省白名单里，状态异常的字段类型 {@code TriRpcStatus} 登记在 utils 的 {@code security/serialize.allowlist}。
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
 *
 * <p>原异常只记在提供方日志里，ERROR 一次，带完整原因链，写明接口、方法和调用方应用名。方法抛出的一律记（{@code ExceptionFilter}
 * 不记的受检异常与方法签名里声明的异常也记：它们现在也不再原样发出）。里层同步抛出、不带原因的 {@code RpcException} 是有意的拒绝，
 * 各自已有指标或日志，不记；带原因的（例如 Dubbo 调用方法本身失败，{@code Failed to invoke remote proxy method …}）是意外，记。
 * 其余意外都记。记日志时临时恢复 {@link ProviderTraceContextCapture} 在服务端 span 里记下的上下文，日志带上那个 span 的 trace_id、
 * span_id，与调用方是同一条链路；稍后才完成的结果在完成它的线程上记，同样恢复。异常在 span 外抛出时（例如 utils 的身份过滤器拒绝，
 * 那时还没有 span）没有可恢复的，照当前上下文记。</p>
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

    private static final StackTraceElement[] NO_STACK = new StackTraceElement[0];

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public ProviderExceptionFilter() {
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        Result result;
        try {
            result = invoker.invoke(invocation);
        } catch (Throwable thrown) {
            if (!(thrown instanceof RpcException) || thrown.getCause() != null) {
                inServerSpan(invocation, () -> log.error("提供方过滤器链抛出异常，调用方只收到整形后的异常：接口 {}，方法 {}，调用方 {}",
                        serviceName(invoker), RpcUtils.getMethodName(invocation), caller(invocation), thrown));
            }
            throw shape(thrown, invoker, invocation);
        }
        if (result instanceof AsyncRpcResult async) {
            // 结果在返回前完成时（同步方法都是）回调就在这里执行；之后才完成的，在完成它的线程上执行
            async.setResponseFuture(async.getResponseFuture()
                    .handle((completed, failure) -> shaped(completed, failure, invoker, invocation)));
        } else if (result.hasException()) {
            Throwable thrown = result.getException();
            logMethodException(thrown, invoker, invocation);
            result.setException(shape(thrown, invoker, invocation));
        }
        return result;
    }

    /**
     * 整形一个完成了的结果：带异常的就地换成整形后的；以异常完成的，改成正常完成、结果里带整形后的异常。
     *
     * @param completed  正常完成时的结果
     * @param failure    以异常完成时的异常
     * @param invoker    调用者
     * @param invocation 这次调用
     * @return 整形后的结果
     */
    private AppResponse shaped(AppResponse completed, Throwable failure, Invoker<?> invoker, Invocation invocation) {
        if (failure == null) {
            if (completed == null || !completed.hasException()) {
                return completed;
            }
            Throwable thrown = completed.getException();
            logMethodException(thrown, invoker, invocation);
            completed.setException(shape(thrown, invoker, invocation));
            return completed;
        }
        Throwable thrown = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
        inServerSpan(invocation, () -> log.error("提供方调用的结果以异常完成，调用方只收到整形后的异常：接口 {}，方法 {}，调用方 {}",
                serviceName(invoker), RpcUtils.getMethodName(invocation), caller(invocation), thrown));
        AppResponse response = new AppResponse(invocation);
        response.setException(shape(thrown, invoker, invocation));
        return response;
    }

    private static void logMethodException(Throwable thrown, Invoker<?> invoker, Invocation invocation) {
        inServerSpan(invocation, () -> log.error("提供方方法抛出异常，调用方只收到整形后的异常：接口 {}，方法 {}，调用方 {}",
                serviceName(invoker), RpcUtils.getMethodName(invocation), caller(invocation), thrown));
    }

    /**
     * 换成三种一定传得过去的形状之一，不带原因、被抑制的异常和栈。
     *
     * @param thrown     原异常
     * @param invoker    调用者
     * @param invocation 这次调用
     * @return 整形后的异常
     */
    static RuntimeException shape(Throwable thrown, Invoker<?> invoker, Invocation invocation) {
        RuntimeException shaped;
        if (thrown instanceof StatusRpcException status && status.getStatus() != null) {
            TriRpcStatus kept = TriRpcStatus.fromCode(status.getStatus().code);
            String description = status.getStatus().description;
            shaped = (description == null ? kept : kept.withDescription(TriRpcStatus.limitSizeTo1KB(description))).asException();
        } else if (thrown instanceof RpcException rpc) {
            String message = rpc.getMessage();
            shaped = new RpcException(rpc.getCode(), message == null ? null : TriRpcStatus.limitSizeTo1KB(message));
        } else {
            String service = serviceName(invoker);
            shaped = new RuntimeException(TriRpcStatus.limitSizeTo1KB("Internal error processing "
                    + service.substring(service.lastIndexOf('.') + 1) + "#" + RpcUtils.getMethodName(invocation)));
        }
        shaped.setStackTrace(NO_STACK);
        return shaped;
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
    private static String caller(Invocation invocation) {
        String caller = invocation.getAttachment(CommonConstants.REMOTE_APPLICATION_KEY);
        if (caller == null || caller.isEmpty()) {
            caller = RpcContext.getServiceContext().getRemoteApplicationName();
        }
        return caller == null || caller.isEmpty() ? "unknown" : caller;
    }

    /**
     * 在服务端 span 的上下文里记日志：临时恢复 {@link ProviderTraceContextCapture} 记下的上下文，记完恢复当前线程原来的。
     *
     * @param invocation 这次调用
     * @param logging    记日志
     */
    private static void inServerSpan(Invocation invocation, Runnable logging) {
        Context captured = ProviderTraceContextCapture.captured(invocation);
        if (captured == null) {
            logging.run();
            return;
        }
        try (Scope ignored = captured.makeCurrent()) {
            logging.run();
        }
    }
}
