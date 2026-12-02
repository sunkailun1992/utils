package com.kellen.config.dubbo.tls;

import com.kellen.security.rpc.ServerExpectation;

import java.util.Optional;

/**
 * 消费方本次调用期望的服务端身份：{@link ServerExpectationFilter} 放在发起调用的线程上，{@link ServerIdentityClientStreamFactory}
 * 建流时取用。Triple 在发起调用的线程上同步建流（{@code TripleClientCall#start}），线程变量能带过去；守护测试核对同步、
 * 异步与服务端流三种调用。
 */
final class ServerExpectationHolder {

    private static final ThreadLocal<Pending> CURRENT = new ThreadLocal<>();

    private ServerExpectationHolder() {
    }

    /**
     * 放上本次调用的期望。
     *
     * @param interfaceName 接口全名（记指标用：一条连接由同一应用到同一地址的所有接口共用，连接上看不出是哪个接口）
     * @param expectation   期望的服务端身份
     * @return 关闭时还原之前的值，嵌套调用不清掉外层的期望
     */
    static Scope enter(String interfaceName, ServerExpectation expectation) {
        Pending previous = CURRENT.get();
        CURRENT.set(new Pending(interfaceName, expectation));
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /**
     * @return 当前线程上本次调用的接口与期望
     */
    static Optional<Pending> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /**
     * @return 当前线程上的期望
     */
    static Optional<ServerExpectation> get() {
        return current().map(Pending::expectation);
    }

    /**
     * 本次调用的接口与期望。
     *
     * @param interfaceName 接口全名
     * @param expectation   期望的服务端身份
     */
    record Pending(String interfaceName, ServerExpectation expectation) {
    }

    /**
     * 期望在线程上的范围。
     */
    interface Scope extends AutoCloseable {

        @Override
        void close();
    }
}
