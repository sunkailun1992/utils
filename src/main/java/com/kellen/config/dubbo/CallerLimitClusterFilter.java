package com.kellen.config.dubbo;

import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.ConcurrencyPermit;
import com.kellen.resilience.FleetResilience;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.Objects;

/**
 * Dubbo 调用端集群层过滤器：调用方并发上限。对一个接口、一个泳道同时在途的同步调用数有上限（默认 50），满了新调用不排队，
 * 立刻以“过载”（{@code RESOURCE_EXHAUSTED}）失败，请求不发出，统一重试也不再重试。
 *
 * <p>排在统一重试（{@link ConsumerRetryClusterFilter}）之外：一个调用连同它的重试只占一个名额，名额在调用结束时还回去，
 * 不管成功、结果里带回失败还是抛出异常。泳道是灰度过滤器写在调用对象上的标签，没有标签即 {@code stable}。</p>
 *
 * <p>只管同步调用，异步调用原样下传（判断方法与统一重试相同）。计数与开关在 {@link FleetResilience}：{@code off} 档不计数，
 * {@code observe} 档超出只记不拒。不在 Spring 里（Dubbo 没注入 {@code fleetResilience}）时按 {@code off} 处理。</p>
 *
 * @author 孙凯伦
 */
@Activate(group = CommonConstants.CONSUMER, order = 90_000)
public class CallerLimitClusterFilter implements ClusterFilter {

    private volatile FleetResilience fleetResilience = FleetResilience.disabled();

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public CallerLimitClusterFilter() {
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code fleetResilience}）；不在 Spring 里时不注入，按 {@code off} 处理。
     *
     * @param fleetResilience 熔断与并发计数
     */
    public void setFleetResilience(FleetResilience fleetResilience) {
        this.fleetResilience = Objects.requireNonNull(fleetResilience, "fleetResilience");
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        if (RpcUtils.getInvokeMode(invoker.getUrl(), invocation) != InvokeMode.SYNC) {
            return invoker.invoke(invocation);
        }
        ConcurrencyPermit permit;
        try {
            permit = fleetResilience.enterCall(invoker.getUrl().getServiceInterface(), DubboCalls.lane(invocation));
        } catch (CallRejectedException rejected) {
            throw DubboCalls.overloaded(rejected.getMessage());
        }
        try (permit) {
            return invoker.invoke(invocation);
        }
    }
}
