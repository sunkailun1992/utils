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

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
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
 *     {@code NO_WAITABLE_PROVIDER}（没发出去、没有可用实例）；本进程拒绝（{@link LocalRejection}）；调用方自己的线程被中断；
 *     抛出的不是 {@link RpcException}。</li>
 * </ul>
 *
 * <p>“自己的超时”是这个调用自己配的超时（{@link DubboCalls#ownTimeoutMillis}），不是上游剩下的时间：上游只剩一点时间时超时，
 * 是上游的时间用完了，不算对方的失败。整个调用等满了仍没发出去，由统一重试记一次失败（{@link FleetResilience#recordUnsentCall}）。</p>
 *
 * <p>试探的名额归整次调用（{@link CallProbe}）：在统一重试之下，不计的试探尝试不还名额，下一次尝试接着用，不再重新过熔断；调用结束时由
 * 统一重试收尾——等满自己超时的一半以上仍没发出去，在当前的熔断器上记一次 {@code unsent} 失败（这一轮试探就此结束），否则还回名额。
 * 试探期间别的调用因此立刻被拒。</p>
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
        CallProbe callProbe = CallProbe.of(invocation);
        AttemptPermit permit = callProbe == null ? null : callProbe.take();
        if (permit == null) {
            try {
                permit = fleetResilience.enterAttempt(invoker.getUrl().getServiceInterface(), DubboCalls.lane(invocation));
            } catch (CallRejectedException rejected) {
                throw DubboCalls.overloaded(rejected.getMessage());
            }
        }
        LongSupplier clock = nanoTime;
        long started = clock.getAsLong();
        try {
            Result result = invoker.invoke(invocation);
            record(permit, callProbe, invocation, DubboCalls.failureIn(result), clock.getAsLong() - started, ownTimeoutMillis);
            return result;
        } catch (RpcException failure) {
            record(permit, callProbe, invocation, failure, clock.getAsLong() - started, ownTimeoutMillis);
            throw failure;
        } finally {
            // 前面已登记的不受影响（许可只认第一次）；抛出的不是 RpcException 时走到这里，不计。留给下一次尝试的试探许可不动。
            if (callProbe == null || !callProbe.keeps(permit)) {
                permit.ignored();
            }
        }
    }

    private static void record(AttemptPermit permit, CallProbe callProbe, Invocation invocation, RpcException failure,
                               long elapsedNanos, long ownTimeoutMillis) {
        if (failure == null) {
            permit.succeeded();
            return;
        }
        if (LocalRejection.isMarked(invocation) || interruptedCaller(failure)) {
            notCounted(permit, callProbe);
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
                    notCounted(permit, callProbe);
                }
            }
            case OTHER -> permit.succeeded();
            case UNPROCESSED, NO_WAITABLE_PROVIDER -> notCounted(permit, callProbe);
        }
    }

    /**
     * 调用方自己的线程被中断（停机、上层取消）：Dubbo 等结果时被中断，补回中断标记后抛出以 {@link InterruptedException} 为原因的
     * {@link RpcException}。对方转回来的异常也可能带着它，所以还要本线程确实处于中断状态。
     */
    private static boolean interruptedCaller(RpcException failure) {
        if (!Thread.currentThread().isInterrupted()) {
            return false;
        }
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    /**
     * 不计：在统一重试之下、正在试探的许可留给同一调用的下一次尝试（调用结束时由统一重试收尾），其余就地不计。
     */
    private static void notCounted(AttemptPermit permit, CallProbe callProbe) {
        if (callProbe != null) {
            callProbe.keepOrIgnore(permit);
        } else {
            permit.ignored();
        }
    }
}
