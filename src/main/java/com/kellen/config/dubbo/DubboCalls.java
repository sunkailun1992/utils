package com.kellen.config.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcContextAttachment;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.directory.AbstractDirectory;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * 调用端集群过滤器（统一重试、熔断、并发上限）共用的几件事：从结果里取失败、目录复查、这个调用自己的超时、泳道和“过载”异常。
 *
 * @author 孙凯伦
 */
final class DubboCalls {

    /**
     * 没有灰度标签的调用所在的泳道。
     */
    static final String STABLE_LANE = "stable";

    private static final String TRIPLE_PROTOCOL = "tri";

    /**
     * Triple 调用端在方法与引用都没配超时时自己用的缺省超时，见 {@code TripleInvoker#invokeUnary}。
     */
    private static final long TRIPLE_DEFAULT_TIMEOUT_MILLIS = 3000;

    /**
     * 调用对象本地属性的键：这个调用自己的超时，第一次算出后记下。
     */
    private static final Object OWN_TIMEOUT = new Object();

    private DubboCalls() {
    }

    /**
     * 取出同步调用结果里带回的框架失败。
     *
     * <p>Triple 请求发出后的失败（对端复位为 CANCELLED、服务端返回非 OK 状态）不从调用里抛出：
     * {@code UnaryClientCallListener} 把状态异常写进结果，调用端 {@code RpcExceptionFilter} 在结果监听里重抛，
     * 结果的 future 于是以异常结束，要到代理层取值时才抛。这里在同步调用返回后先取一次。</p>
     *
     * @param result 一次尝试的结果
     * @return 结果里的 {@link RpcException}；成功或业务异常（不是 {@link RpcException}）返回 {@code null}
     */
    static RpcException failureIn(Result result) {
        if (result instanceof AsyncRpcResult async && async.getResponseFuture().isCompletedExceptionally()) {
            // 直接取 future 的原因，不经 AsyncRpcResult#getAppResponse：那里会为同一次失败再记一条 ERROR。
            CompletableFuture<AppResponse> future = async.getResponseFuture();
            Throwable cause = future.isCancelled() ? new CancellationException("结果已被取消") : future.exceptionNow();
            return cause instanceof RpcException failure ? failure : new RpcException(cause);
        }
        if (!result.hasException()) {
            return null;
        }
        return result.getException() instanceof RpcException failure ? failure : null;
    }

    /**
     * @param invoker 集群调用端
     * @return 目录里有提供方正暂时被移出可用列表、等待复查时为真（{@code AbstractDirectory#addInvalidateInvoker}）
     */
    static boolean awaitingRecheck(Invoker<?> invoker) {
        return invoker instanceof ClusterInvoker<?> cluster
                && cluster.getDirectory() instanceof AbstractDirectory<?> directory
                && !directory.getInvokersToReconnect().isEmpty();
    }

    /**
     * 这个调用自己的超时，不看上游剩多少：调用上下文附件、调用对象附件或 URL（方法级或服务级）里配的超时，取值顺序同
     * {@code RpcUtils#getTimeout}；都没配时 Triple 引用按 Triple 调用端自己的 3000 毫秒，其余协议按 Dubbo 的通用缺省。
     *
     * <p>第一次算出后记在调用对象的本地属性上，同一个调用之后都用它：Triple 调用端每次尝试都把剩余时间写回调用对象的
     * {@code timeout} 附件（{@code TripleInvoker#invokeUnary}），重试时再按附件算，得到的是上一次尝试剩下的时间。</p>
     *
     * @param invoker    集群调用端
     * @param invocation 调用
     * @return 毫秒
     */
    static long ownTimeoutMillis(Invoker<?> invoker, Invocation invocation) {
        if (invocation.get(OWN_TIMEOUT) instanceof Long known) {
            return known;
        }
        URL url = invoker.getUrl();
        RpcContextAttachment attachments = RpcContext.getClientAttachment();
        String method = RpcUtils.getMethodName(invocation);
        long own = timeoutConfigured(url, method, attachments, invocation)
                ? RpcUtils.getTimeout(url, method, attachments, invocation, CommonConstants.DEFAULT_TIMEOUT)
                : defaultTimeout(invoker);
        invocation.put(OWN_TIMEOUT, own);
        return own;
    }

    /**
     * @param invocation 调用
     * @return 灰度过滤器写在调用对象上的标签（{@code dubbo.tag} 附件），没有或空白即 {@value #STABLE_LANE}
     */
    static String lane(Invocation invocation) {
        String tag = invocation.getAttachment(CommonConstants.TAG_KEY);
        return StringUtils.isBlank(tag) ? STABLE_LANE : tag;
    }

    /**
     * 本进程因熔断打开或并发满了拒绝、没有发出的调用交给调用方的异常：Triple 状态 {@code RESOURCE_EXHAUSTED}，与提供方说自己过载时
     * 调用方收到的一样，统一重试归为 {@link DubboFailureCategory#OVERLOADED}、不再重试。
     *
     * @param description 说明，写进异常消息
     * @return 状态异常
     */
    static RpcException overloaded(String description) {
        return TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED).withDescription(description).asException();
    }

    /**
     * @return 调用上下文附件、调用对象附件或 URL（方法级或服务级）里配了超时时为真，取值顺序同 {@code RpcUtils#getTimeout}
     */
    private static boolean timeoutConfigured(URL url, String method, RpcContextAttachment attachments, Invocation invocation) {
        return attachments.getObjectAttachment(CommonConstants.TIMEOUT_KEY) != null
                || invocation.getObjectAttachment(CommonConstants.TIMEOUT_KEY) != null
                || StringUtils.isNotEmpty(url.getMethodParameter(method, CommonConstants.TIMEOUT_KEY));
    }

    /**
     * 方法与引用都没配超时时的缺省：Triple 调用端自己按 3000 毫秒（{@code TripleInvoker#invokeUnary}），其余协议按 Dubbo 的通用缺省。
     */
    private static long defaultTimeout(Invoker<?> invoker) {
        if (invoker instanceof ClusterInvoker<?> cluster) {
            for (Invoker<?> provider : cluster.getDirectory().getAllInvokers()) {
                if (TRIPLE_PROTOCOL.equals(provider.getUrl().getProtocol())) {
                    return TRIPLE_DEFAULT_TIMEOUT_MILLIS;
                }
            }
        }
        return CommonConstants.DEFAULT_TIMEOUT;
    }
}
