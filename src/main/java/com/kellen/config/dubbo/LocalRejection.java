package com.kellen.config.dubbo;

import org.apache.dubbo.rpc.Invocation;

/**
 * 本进程拒绝了这次尝试、请求没有发给对方：接口不在身份策略表里、取不到事务令牌、对方身份没核对上等。熔断不把它算成对方的失败
 * （{@link CircuitBreakerClusterFilter}）。
 *
 * <p>标记放在调用对象的本地属性上（{@link Invocation#put}），不进附件，不随请求发出；熔断过滤器在每次尝试前清掉，只管它所在的那次尝试。</p>
 *
 * @author 孙凯伦
 */
public final class LocalRejection {

    private static final Object MARK = new Object();

    private LocalRejection() {
    }

    /**
     * 在抛出本地拒绝之前调。
     *
     * @param invocation 被拒绝的调用
     */
    public static void mark(Invocation invocation) {
        invocation.put(MARK, Boolean.TRUE);
    }

    /**
     * @param invocation 调用
     * @return 这次尝试被本进程拒绝时为真
     */
    public static boolean isMarked(Invocation invocation) {
        return Boolean.TRUE.equals(invocation.get(MARK));
    }

    /**
     * 清掉标记：熔断过滤器在每次尝试前调。
     *
     * @param invocation 调用
     */
    static void clear(Invocation invocation) {
        invocation.getAttributes().remove(MARK);
    }
}
