package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.tls.patch.TriplePeerCertificatesPatch;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.CallerDecision;
import com.kellen.security.rpc.RpcAccessReason;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;

import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * 提供方服务身份过滤器（公共 SPI {@code Filter}）：从 TLS 握手验过的对端证书得知调用方是谁，按策略表的白名单放行。
 *
 * <p>排在现有上下文透传过滤器之前（order {@code -20_000}）：没通过认证的调用不会绑定租户、数据源与事务号。未安装或启动模式是
 * {@code off} 时直接放行。严格模式拒绝时抛禁止访问（统一重试归为不可重试）；宽松模式只记“本该拒绝”。
 */
@Activate(group = CommonConstants.PROVIDER, order = -20_000)
public class ServiceIdentityFilter implements Filter {

    private final BiFunction<String, InetSocketAddress, Optional<List<X509Certificate>>> peerChains;

    /**
     * Dubbo 按 SPI 创建，对端证书经过渡补丁 2 读取。
     */
    public ServiceIdentityFilter() {
        this(TriplePeerCertificatesPatch::peerChain);
    }

    ServiceIdentityFilter(BiFunction<String, InetSocketAddress, Optional<List<X509Certificate>>> peerChains) {
        this.peerChains = peerChains;
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        URL url = invoker.getUrl();
        Optional<DubboIdentityBridge.Installed> installed = DubboIdentityBridge.forModel(url.getOrDefaultApplicationModel())
                .filter(candidate -> candidate.startupMode() != RpcSecurityMode.OFF);
        String service = url.getServiceInterface();
        if (installed.isEmpty()) {
            if (DubboIdentityBridge.missingWhileEnabled(url.getOrDefaultApplicationModel())) {
                RpcIdentityDecisions.record("provider", service, "rejected", RpcAccessReason.IDENTITY_NOT_READY);
                throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                        "Service identity rejected: " + service + " " + RpcAccessReason.IDENTITY_NOT_READY);
            }
            return invoker.invoke(invocation);
        }
        Optional<SpiffeId> peer = peerChains.apply(url.getAddress(), RpcContext.getServiceContext().getRemoteAddress())
                .flatMap(chain -> SpiffeId.fromCertificate(chain.get(0)));
        CallerDecision decision = installed.get().policy().checkCaller(service, peer);
        if (decision.allowed()) {
            RpcIdentityDecisions.record("provider", service, "allowed", RpcAccessReason.ALLOWED, peer);
        } else if (installed.get().effectiveMode() == RpcSecurityMode.STRICT) {
            RpcIdentityDecisions.record("provider", service, "rejected", decision.reason(), peer);
            throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                    "Service identity rejected: " + service + " " + decision.reason());
        } else {
            RpcIdentityDecisions.record("provider", service, "would_reject", decision.reason(), peer);
        }
        try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(peer.orElse(null))) {
            return invoker.invoke(invocation);
        }
    }
}
