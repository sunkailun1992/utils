package com.kellen.config.dubbo.tls;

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
import org.apache.dubbo.rpc.RpcException;

import java.util.Optional;

/**
 * 消费方期望过滤器（公共 SPI {@code Filter}，按提供方实例执行，在选路之后、建连接客户端调用之前）：按策略表求本次调用期望的
 * 服务端身份，放在调用线程上给 {@link ServerIdentityClientStreamFactory} 建流前核对。
 *
 * <p>接口名取引用地址里的接口（泛化调用也是真实接口，不是 {@code GenericService}）。策略表里没有的接口：严格模式抛禁止访问，
 * 不建流、不发请求；宽松模式记“本该拒绝”，改为接受信任域内任意已认证身份。未安装或启动模式是 {@code off} 时直接放行。</p>
 */
@Activate(group = CommonConstants.CONSUMER, order = -20_000)
public class ServerExpectationFilter implements Filter {

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        URL url = invoker.getUrl();
        Optional<DubboIdentityBridge.Installed> installed = DubboIdentityBridge.forModel(url.getOrDefaultApplicationModel())
                .filter(candidate -> candidate.startupMode() != RpcSecurityMode.OFF);
        String service = url.getServiceInterface();
        if (installed.isEmpty()) {
            if (DubboIdentityBridge.missingWhileEnabled(url.getOrDefaultApplicationModel())) {
                RpcIdentityDecisions.record("consumer", service, "rejected", RpcAccessReason.IDENTITY_NOT_READY);
                throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                        "Server identity rejected: " + service + " " + RpcAccessReason.IDENTITY_NOT_READY);
            }
            return invoker.invoke(invocation);
        }
        ServerExpectation expectation = installed.get().policy().expectedServer(service);
        if (expectation instanceof ServerExpectation.NotInPolicy) {
            if (installed.get().effectiveMode() == RpcSecurityMode.STRICT) {
                RpcIdentityDecisions.record("consumer", service, "rejected", RpcAccessReason.INTERFACE_NOT_IN_POLICY);
                throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                        "Server identity rejected: " + service + " " + RpcAccessReason.INTERFACE_NOT_IN_POLICY);
            }
            RpcIdentityDecisions.record("consumer", service, "would_reject", RpcAccessReason.INTERFACE_NOT_IN_POLICY);
            expectation = installed.get().policy().anyInTrustDomain();
        }
        try (ServerExpectationHolder.Scope ignored = ServerExpectationHolder.enter(service, expectation)) {
            return invoker.invoke(invocation);
        }
    }
}
