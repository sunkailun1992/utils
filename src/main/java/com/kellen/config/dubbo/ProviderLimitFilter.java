package com.kellen.config.dubbo;

import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.ConcurrencyPermit;
import com.kellen.resilience.FleetResilience;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;

import java.util.Objects;

/**
 * Dubbo 提供方过滤器：提供方并发上限。整个进程同时在处理的请求数有上限（默认 32），不分接口，因为争的是同一个数据库连接池；
 * 满了新请求不排队，立刻以“过载”（{@code RESOURCE_EXHAUSTED}）失败、不进业务方法，调用方的统一重试把它归为过载，不再重试。
 *
 * <p>名额在结果完成时归还（{@link Result#whenCompleteWithContext}），不是方法返回时：异步方法返回还没完成的结果时，名额一直占到它完成；
 * 下一层直接抛异常时在这里归还。</p>
 *
 * <p>顺序 {@code -15_000}：在服务身份校验（{@code -20_000}）之后，没通过校验的请求不占名额；在上下文传递（{@code 0}）与事务令牌
 * （{@code 100}）之前，拒绝的代价最小。不用 Dubbo 自带的 {@code executes}：它回的 {@code LIMIT_EXCEEDED} 在 Dubbo 3.3.8 里映射成
 * {@code UNAVAILABLE}（{@code TriRpcStatus#dubboCodeToTriCode}），说的是“暂不可用、可以重试”，不是“过载、别重试”。</p>
 *
 * <p>拒绝抛出的状态异常，Dubbo 3.3.8 起经 gRPC 状态尾部回给调用方。还在用 3.3.7 的一方（滚动升级、退回旧版时）会把它整个序列化，
 * 其中的 {@code TriRpcStatus} 登记在 utils 的 {@code security/serialize.allowlist}：缺了它，调用方只看到 {@code UNKNOWN}，还可能
 * 断开整条连接。</p>
 *
 * <p>计数与开关在 {@link FleetResilience}：{@code off} 档不计数，{@code observe} 档超出只记不拒。不在 Spring 里（Dubbo 没注入
 * {@code fleetResilience}）时按 {@code off} 处理。</p>
 *
 * @author 孙凯伦
 */
@Activate(group = CommonConstants.PROVIDER, order = -15_000)
public class ProviderLimitFilter implements Filter {

    private volatile FleetResilience fleetResilience = FleetResilience.disabled();

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public ProviderLimitFilter() {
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
        ConcurrencyPermit permit;
        try {
            permit = fleetResilience.enterRequest();
        } catch (CallRejectedException rejected) {
            throw DubboCalls.overloaded(rejected.getMessage());
        }
        Result result;
        try {
            result = invoker.invoke(invocation);
        } catch (Throwable failure) {
            // 不只非受检异常：下一层可能不声明就抛出受检异常（Kotlin、Lombok @SneakyThrows），名额同样要还
            permit.close();
            throw failure;
        }
        return result.whenCompleteWithContext((ignored, failure) -> permit.close());
    }
}
