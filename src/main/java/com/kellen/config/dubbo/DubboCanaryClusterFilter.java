package com.kellen.config.dubbo;

import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryRoute;
import com.kellen.traffic.CanaryRules;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Constants;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dubbo 调用端的灰度选路，在 Dubbo 复制上下文附件之后、选择服务实例之前执行，对所有引用生效。
 *
 * <p>灰度请求（{@link CanaryContext} 里有标记）按策略表找到接口的提供方服务，再问 {@link CanaryPolicy}：它有灰度实例就加标签并要求
 * 只选同标签的实例，没起来就报错、不回落；它没有灰度实例就照普通请求选正常实例。两种都带一张现签给它的凭据，标记才能继续往下传。
 * 普通请求不加标签，Dubbo 的标签路由只给它没有标签的实例。所选实例由 {@link DubboCanaryProviderGuard} 在发出前再核对一次。</p>
 *
 * <p>Dubbo 框架自带的接口（元数据等）不参与。不在 Spring 里（Dubbo 没有注入）时按没有灰度处理。</p>
 */
@Activate(group = CommonConstants.CONSUMER, order = -10000)
public class DubboCanaryClusterFilter implements ClusterFilter {

    /**
     * 调用对象本地属性的键：这次调用的去向（{@link RoutingAttempt}）。
     */
    static final Object ROUTING_ATTEMPT = new Object();

    private volatile CanaryPolicy canaryPolicy = new CanaryPolicy(CanaryRules.off(""));

    private volatile RpcAccessPolicy rpcAccessPolicy = new RpcAccessPolicy(RpcSecurityProperties::new);

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public DubboCanaryClusterFilter() {
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code canaryPolicy}）。
     *
     * @param canaryPolicy 灰度规则
     */
    public void setCanaryPolicy(CanaryPolicy canaryPolicy) {
        this.canaryPolicy = Objects.requireNonNull(canaryPolicy, "canaryPolicy");
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code rpcAccessPolicy}）。
     *
     * @param rpcAccessPolicy 服务间调用的策略表，用来查接口由哪个服务提供
     */
    public void setRpcAccessPolicy(RpcAccessPolicy rpcAccessPolicy) {
        this.rpcAccessPolicy = Objects.requireNonNull(rpcAccessPolicy, "rpcAccessPolicy");
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        // Dubbo 会把入站调用的附件自动带到出站：上一跳的凭据不是签给下一跳的，先去掉。
        invocation.getObjectAttachments().remove(CanaryGrant.ATTACHMENT);
        String interfaceName = invoker.getUrl().getServiceInterface();
        if (RpcAccessPolicy.isFrameworkInterface(interfaceName)) {
            return invoker.invoke(invocation);
        }
        CanaryContext.Snapshot canary = CanaryContext.get();
        CanaryRoute route = canary == null ? null : route(interfaceName, canary);
        RoutingAttempt attempt = new RoutingAttempt(route == null ? null : route.tag());
        invocation.put(ROUTING_ATTEMPT, attempt);
        if (route != null && route.canary()) {
            invocation.setAttachment(CommonConstants.TAG_KEY, route.tag());
            invocation.setAttachment(Constants.FORCE_USE_TAG, "true");
        }
        if (route != null && route.token() != null) {
            invocation.setAttachment(CanaryGrant.ATTACHMENT, route.token());
        }
        try {
            return invoker.invoke(invocation);
        } catch (RuntimeException failure) {
            attempt.recordFailure(failure);
            throw failure;
        }
    }

    /**
     * 灰度请求调用这个接口的去向。策略表里没有的接口不知道由哪个服务提供，凭据没法签，报错而不是当普通请求发出去。
     */
    private CanaryRoute route(String interfaceName, CanaryContext.Snapshot canary) {
        String provider = rpcAccessPolicy.providerOf(interfaceName).orElseThrow(() -> {
            TrafficRouteObservation.record("dubbo_consumer", CanaryRules.CANARY_LANE, "rejected");
            return new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                    "Canary call rejected: " + interfaceName + " is not in the RPC policy, its provider is unknown");
        });
        return canaryPolicy.route(provider, canary);
    }

    /**
     * 一次调用的去向与它的观测记录：连同重试只记第一次的结果。
     */
    static final class RoutingAttempt {

        /**
         * 去灰度实例时的标签；去正常实例时为 {@code null}。
         */
        final String tag;

        /**
         * 所选实例与去向不符，被 {@link DubboCanaryProviderGuard} 拦下。
         */
        volatile boolean rejected;

        private final AtomicBoolean recorded = new AtomicBoolean();

        RoutingAttempt(String tag) {
            this.tag = tag;
        }

        void recordFailure(RuntimeException failure) {
            if (rejected) {
                record("rejected");
            } else if (failure instanceof RpcException rpcFailure && rpcFailure.isNoInvokerAvailableAfterFilter()) {
                record("unavailable");
            } else {
                record("failed");
            }
        }

        void record(String decision) {
            if (recorded.compareAndSet(false, true)) {
                TrafficRouteObservation.record("dubbo_consumer",
                        tag == null ? CanaryRules.STABLE_LANE : CanaryRules.CANARY_LANE, decision);
            }
        }
    }
}
