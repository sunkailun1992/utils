package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.LocalRejection;
import com.kellen.security.rpc.RpcAccessReason;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.ServerExpectation;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.protocol.injvm.InjvmProtocol;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 消费方期望过滤器（公共 SPI {@code Filter}，按提供方实例执行，在选路之后、建连接客户端调用之前）：按策略表求本次调用期望的
 * 服务端身份，放在调用线程上给 {@link ServerIdentityClientStreamFactory} 建流前核对。
 *
 * <p>接口名取引用地址里的接口（泛化调用也是真实接口，不是 {@code GenericService}）。策略表里没有的接口：严格模式抛禁止访问，
 * 不建流、不发请求；宽松模式记“本该拒绝”，改为接受信任域内任意已认证身份。未安装或启动模式是 {@code off} 时直接放行。
 * injvm 调用不出进程，直接放行；不是 Triple 协议族（{@code tri}、{@code grpc}）的远程协议（如 {@code dubbo}）不经建流核对，两种模式
 * 都按 {@code NO_TLS} 拒绝。</p>
 *
 * <p>这里的拒绝都是本进程拒绝、请求没有发出，抛出前标上 {@link LocalRejection}，熔断不把它算成对方的失败。</p>
 */
@Activate(group = CommonConstants.CONSUMER, order = -20_000)
public class ServerExpectationFilter implements Filter {

    /**
     * Triple 协议族：调用都走 {@code TripleInvoker} 与 {@link ServerIdentityClientStreamFactory}，建流前核对服务端证书。{@code grpc} 是
     * {@code GrpcProtocol extends TripleProtocol}。
     */
    static final List<String> TRIPLE_PROTOCOLS = List.of(CommonConstants.TRIPLE, "grpc");

    /** Triple 调用端没配超时时的默认值（{@code TripleInvoker#doInvoke} 里写死的 3000 毫秒）。 */
    private static final long TRIPLE_DEFAULT_TIMEOUT_MILLIS = 3000;

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        URL url = invoker.getUrl();
        Optional<DubboIdentityBridge.Installed> installed = DubboIdentityBridge.forModel(url.getOrDefaultApplicationModel())
                .filter(candidate -> candidate.startupMode() != RpcSecurityMode.OFF);
        String service = url.getServiceInterface();
        if (installed.isEmpty()) {
            if (DubboIdentityBridge.missingWhileEnabled(url.getOrDefaultApplicationModel())) {
                RpcIdentityDecisions.record("consumer", service, "rejected", RpcAccessReason.IDENTITY_NOT_READY);
                LocalRejection.mark(invocation);
                throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                        "Server identity rejected: " + service + " " + RpcAccessReason.IDENTITY_NOT_READY);
            }
            return invoker.invoke(invocation);
        }
        if (InjvmProtocol.NAME.equals(url.getProtocol())) {
            // injvm 不出进程、没有服务端可核对；提供方那一侧记“放行（本地）”
            return invoker.invoke(invocation);
        }
        if (!TRIPLE_PROTOCOLS.contains(url.getProtocol())) {
            // 只有 Triple 协议族在建流前核对服务端证书（ServerIdentityClientStreamFactory）；别的远程协议核对不了，与明文连接一样两种模式都拒绝。
            // 没写协议的引用已由 IdentityFilterGuard 限定为 Triple 协议族，走到这里的是写明了别的协议的引用
            RpcIdentityDecisions.record("consumer", service, "rejected", RpcAccessReason.NO_TLS);
            LocalRejection.mark(invocation);
            throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                    "Server identity rejected: " + service + " " + RpcAccessReason.NO_TLS + "（协议 " + url.getProtocol() + "）");
        }
        ServerExpectation expectation;
        try {
            expectation = expectationFor(installed.get(), service);
        } catch (RpcException rejected) {
            LocalRejection.mark(invocation);
            throw rejected;
        }
        try (ServerExpectationHolder.Scope ignored = ServerExpectationHolder.enter(service, expectation, invocation,
                deadlineNanos(invoker, invocation))) {
            return invoker.invoke(invocation);
        }
    }

    /**
     * 本次调用的截止时刻，与 Triple 调用端算超时的口径相同（{@code RpcUtils#calculateTimeout}）：统一重试放了倒计时就取剩余时间，
     * 否则按方法超时（Triple 的默认 3 秒）。不调 {@code calculateTimeout} 本身，它会改写调用的附件。
     */
    static long deadlineNanos(Invoker<?> invoker, Invocation invocation) {
        long now = System.nanoTime();
        Object countdown = RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY);
        long remainingMillis = countdown instanceof TimeoutCountDown remaining ? remaining.timeRemaining(TimeUnit.MILLISECONDS)
                : RpcUtils.getTimeout(invoker.getUrl(), RpcUtils.getMethodName(invocation), RpcContext.getClientAttachment(),
                        invocation, TRIPLE_DEFAULT_TIMEOUT_MILLIS);
        return now + TimeUnit.MILLISECONDS.toNanos(Math.max(0, remainingMillis));
    }

    /**
     * 按策略表求一次调用期望的服务端身份；本过滤器与建流工厂（调用不经过过滤器链时）共用这一套规则。
     *
     * <p>策略表里没有的接口：严格模式记拒绝并抛禁止访问；宽松模式记“本该拒绝”，改为接受信任域内任意已认证身份。</p>
     *
     * @param installed 本应用已装好的身份
     * @param service 接口全名
     * @return 期望的服务端身份
     * @throws RpcException 严格模式下接口不在策略表里
     */
    static ServerExpectation expectationFor(DubboIdentityBridge.Installed installed, String service) {
        ServerExpectation expectation = installed.policy().expectedServer(service);
        if (!(expectation instanceof ServerExpectation.NotInPolicy)) {
            return expectation;
        }
        if (installed.effectiveMode() == RpcSecurityMode.STRICT) {
            RpcIdentityDecisions.record("consumer", service, "rejected", RpcAccessReason.INTERFACE_NOT_IN_POLICY);
            throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                    "Server identity rejected: " + service + " " + RpcAccessReason.INTERFACE_NOT_IN_POLICY);
        }
        RpcIdentityDecisions.record("consumer", service, "would_reject", RpcAccessReason.INTERFACE_NOT_IN_POLICY);
        return installed.policy().anyInTrustDomain();
    }
}
