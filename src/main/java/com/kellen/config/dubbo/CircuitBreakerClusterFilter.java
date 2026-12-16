package com.kellen.config.dubbo;

import com.kellen.resilience.AttemptPermit;
import com.kellen.resilience.CallRejectedException;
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
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Dubbo 调用端集群层过滤器：按“接口 + 泳道”熔断。排在调用端集群过滤器链的最内层、统一重试（{@link ConsumerRetryClusterFilter}）之内，
 * 每次尝试先过熔断：打开时这次尝试立刻以“过载”（{@code RESOURCE_EXHAUSTED}）失败、请求不发出，统一重试不再重试；放行的尝试结束后
 * 按下列规则登记一次结果。
 *
 * <p>一次尝试怎么记（类别见 {@link DubboFailureClassifier}）：</p>
 * <ul>
 *     <li>成功：正常返回、业务异常，以及 {@code OTHER}（对方答了，如没有权限、参数不对）。</li>
 *     <li>失败 {@code disconnected}：{@code SENT_TRANSIENT}，发出后连接断开、对方暂不可用。</li>
 *     <li>失败 {@code timeout}：{@code TIMEOUT}，且这次尝试实际等了自己超时的一半以上。</li>
 *     <li>失败 {@code overloaded}：{@code OVERLOADED}，对方说自己过载。</li>
 *     <li>不计：{@code TIMEOUT} 不到一半（上游给的时间不够、前几次尝试用掉了大半）；{@code UNPROCESSED}、
 *     {@code NO_WAITABLE_PROVIDER}（没发出去、没有可用实例）；本进程拒绝（{@link LocalRejection}）；抛出的不是 {@link RpcException}。</li>
 * </ul>
 *
 * <p>“自己的超时”是这个调用自己配的超时（{@link DubboCalls#ownTimeoutMillis}），不是上游剩下的时间：上游只剩一点时间时超时，
 * 是上游的时间用完了，不算对方的失败。整个调用等满了仍没发出去，由统一重试记一次失败（{@link FleetResilience#recordUnsentCall}）。</p>
 *
 * <p>只管同步调用，异步调用原样下传（判断方法与统一重试相同）。开关与阈值在 {@link FleetResilience}；不在 Spring 里（Dubbo 没注入
 * {@code fleetResilience}）时按 {@code off} 处理，什么也不记、不拒。</p>
 *
 * @author 孙凯伦
 */
@Activate(group = CommonConstants.CONSUMER, order = 110_000)
public class CircuitBreakerClusterFilter implements ClusterFilter {

    private volatile FleetResilience fleetResilience = FleetResilience.disabled();

    private volatile LongSupplier nanoTime = System::nanoTime;

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public CircuitBreakerClusterFilter() {
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code fleetResilience}）；不在 Spring 里时不注入，按 {@code off} 处理。
     *
     * @param fleetResilience 熔断与并发计数
     */
    public void setFleetResilience(FleetResilience fleetResilience) {
        this.fleetResilience = Objects.requireNonNull(fleetResilience, "fleetResilience");
    }

    /**
     * 测试用：换掉量一次尝试等了多久的时钟。方法名不以 {@code set} 开头，Dubbo 不会拿它注入。
     *
     * @param clock 纳秒时钟
     */
    void useClock(LongSupplier clock) {
        this.nanoTime = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        if (RpcUtils.getInvokeMode(invoker.getUrl(), invocation) != InvokeMode.SYNC) {
            return invoker.invoke(invocation);
        }
        LocalRejection.clear(invocation);
        long ownTimeoutMillis = DubboCalls.ownTimeoutMillis(invoker, invocation);
        AttemptPermit permit;
        try {
            permit = fleetResilience.enterAttempt(invoker.getUrl().getServiceInterface(), DubboCalls.lane(invocation));
        } catch (CallRejectedException rejected) {
            throw DubboCalls.overloaded(rejected.getMessage());
        }
        LongSupplier clock = nanoTime;
        long started = clock.getAsLong();
        try {
            Result result = invoker.invoke(invocation);
            record(permit, invocation, DubboCalls.failureIn(result), clock.getAsLong() - started, ownTimeoutMillis);
            return result;
        } catch (RpcException failure) {
            record(permit, invocation, failure, clock.getAsLong() - started, ownTimeoutMillis);
            throw failure;
        } finally {
            // 前面已登记的不受影响（许可只认第一次）；抛出的不是 RpcException 时走到这里，不计。
            permit.ignored();
        }
    }

    private static void record(AttemptPermit permit, Invocation invocation, RpcException failure, long elapsedNanos,
                               long ownTimeoutMillis) {
        if (failure == null) {
            permit.succeeded();
            return;
        }
        if (LocalRejection.isMarked(invocation)) {
            permit.ignored();
            return;
        }
        DubboFailureCategory category = DubboFailureClassifier.classify(failure, UnprocessedRequestFilter.isMarkedNotSent(invocation),
                false);
        switch (category) {
            case SENT_TRANSIENT -> permit.failed("disconnected");
            case OVERLOADED -> permit.failed("overloaded");
            case TIMEOUT -> {
                if (TimeUnit.NANOSECONDS.toMillis(elapsedNanos) * 2 >= ownTimeoutMillis) {
                    permit.failed("timeout");
                } else {
                    permit.ignored();
                }
            }
            case OTHER -> permit.succeeded();
            case UNPROCESSED, NO_WAITABLE_PROVIDER -> permit.ignored();
        }
    }
}
