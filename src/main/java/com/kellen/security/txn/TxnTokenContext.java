package com.kellen.security.txn;

import java.util.Optional;

/**
 * 当前 Dubbo 调用验过的事务令牌（设计第三期“提供方：验证与授权”）。由提供方过滤器 {@code kellenTxnTokenProvider} 在核对通过后绑定、
 * 调用结束时恢复原值；只在提供方同步执行期间有值，业务代码只读（例如 user 的业务上下文接口按它的用户与租户计算，ai-memory 取发起方）。
 *
 * <p>与 {@link com.kellen.security.rpc.RpcCallerContext} 一样只在当前线程可见：新线程与线程池任务看不到，要用就在进入时取出。
 * 令牌只放在本请求的内存里，{@link VerifiedTxnToken#toString()} 不带原文。</p>
 */
public final class TxnTokenContext {

    private static final ThreadLocal<VerifiedTxnToken> CURRENT = new ThreadLocal<>();

    private TxnTokenContext() {
    }

    /**
     * 当前调用验过的事务令牌。
     *
     * @return 令牌；不在提供方调用里、接口不要求用户上下文、或核对没通过时为空
     */
    public static Optional<VerifiedTxnToken> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /**
     * 绑定一张验过的令牌，关闭时恢复原值（injvm 调用在调用方线程上执行，外层可能已有绑定）。只给提供方过滤器用。
     *
     * @param token 验过的令牌，可以为空（作用域内看不到外层的令牌）
     * @return 作用域
     */
    public static Scope bind(VerifiedTxnToken token) {
        VerifiedTxnToken previous = CURRENT.get();
        set(token);
        return () -> set(previous);
    }

    private static void set(VerifiedTxnToken token) {
        if (token == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(token);
        }
    }

    /**
     * 一次绑定的作用域。
     */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {

        @Override
        void close();
    }
}
