package com.kellen.config.dubbo;

import com.kellen.resilience.AttemptPermit;
import org.apache.dubbo.rpc.Invocation;

/**
 * 熔断试探的名额归整次调用：试探状态只放一个请求，这个请求的尝试没发出去（或别的“不计”）时名额不还，留在调用对象上，统一重试的
 * 下一次尝试接着用；调用结束时由统一重试结算。这样试探期间别的调用立刻被拒，不会轮流拿走名额、各自重试到截止时间。
 *
 * <p>统一重试（{@link ConsumerRetryClusterFilter}）在同步调用开始时放上、结束时取下；熔断过滤器（{@link CircuitBreakerClusterFilter}）
 * 每次尝试前取走留着的名额，“不计”的试探尝试再留回来。没有统一重试（引用上配置去掉了它）时没人放，熔断过滤器照旧每次尝试结束就还名额。
 * 同步调用的重试与各次尝试在同一个线程上，不用加锁。标记放在调用对象的本地属性上（{@link Invocation#put}），不随请求发出。</p>
 *
 * @author 孙凯伦
 */
final class CallProbe {

    private static final Object KEY = new Object();

    /** 留着的试探许可；没有时为 {@code null}。 */
    private AttemptPermit held;

    private CallProbe() {
    }

    /**
     * 统一重试在同步调用开始时调。
     *
     * @param invocation 调用
     * @return 放在调用上的这一份
     */
    static CallProbe attach(Invocation invocation) {
        CallProbe probe = new CallProbe();
        invocation.put(KEY, probe);
        return probe;
    }

    /**
     * @param invocation 调用
     * @return 统一重试放上的那一份；没有统一重试时为 {@code null}
     */
    static CallProbe of(Invocation invocation) {
        return invocation.get(KEY) instanceof CallProbe probe ? probe : null;
    }

    /**
     * 熔断过滤器在尝试开始时取走留着的许可。这一轮试探已被别的结果结束（打开、关闭、换了配置）的，就地还掉，返回 {@code null}，
     * 这次尝试照常过熔断，不拿过期的名额绕过它。
     *
     * @return 接着用的试探许可；没有时为 {@code null}
     */
    AttemptPermit take() {
        AttemptPermit permit = held;
        held = null;
        if (permit != null && !permit.probing()) {
            permit.ignored();
            return null;
        }
        return permit;
    }

    /**
     * 熔断过滤器：这次尝试不计，许可正在试探的，留给下一次尝试；否则就地不计。
     *
     * @param permit 这次尝试的许可
     */
    void keepOrIgnore(AttemptPermit permit) {
        if (permit.probing()) {
            held = permit;
        } else {
            permit.ignored();
        }
    }

    /**
     * @param permit 这次尝试的许可
     * @return 这个许可正留给下一次尝试
     */
    boolean keeps(AttemptPermit permit) {
        return held == permit;
    }

    /**
     * 统一重试结算：整个调用等满了自己超时的一半以上仍没发出去时调。
     *
     * @return 留着的试探许可（交出后不再留着）；没有时为 {@code null}，由调用方另记一次没发出去的调用
     */
    AttemptPermit handOver() {
        AttemptPermit permit = held;
        held = null;
        return permit;
    }

    /**
     * 统一重试在调用结束时调：从调用上取下；还留着的许可不计（同一轮试探才还名额）。
     *
     * @param invocation 调用
     */
    void detach(Invocation invocation) {
        invocation.getAttributes().remove(KEY);
        AttemptPermit permit = handOver();
        if (permit != null) {
            permit.ignored();
        }
    }
}
