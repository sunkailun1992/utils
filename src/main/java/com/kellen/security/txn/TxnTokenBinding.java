package com.kellen.security.txn;

import java.util.Optional;

/**
 * 把外部请求的事务令牌会话绑在处理它的线程上（设计第三期“调用方”）：入口在处理请求时绑定，Dubbo 消费方过滤器按线程取。
 *
 * <p>作用域可以嵌套，{@link Scope#close()} 恢复之前的绑定；只在绑定它的线程上可见。响应式流在绑定用户的同一处绑定会话。</p>
 */
public final class TxnTokenBinding {

    private static final ThreadLocal<TxnTokenSession> CURRENT = new ThreadLocal<>();

    private TxnTokenBinding() {
    }

    /**
     * 在当前线程上绑定会话，直到返回的作用域关闭。
     *
     * @param session 会话；为空时作用域内看不到外层的会话
     * @return 作用域，关闭时恢复之前的绑定
     */
    public static Scope bind(TxnTokenSession session) {
        Scope scope = new Scope(CURRENT.get());
        set(session);
        return scope;
    }

    /**
     * 当前线程上绑定的会话。
     *
     * @return 会话；没有绑定时为空
     */
    public static Optional<TxnTokenSession> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    private static void set(TxnTokenSession session) {
        if (session == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(session);
        }
    }

    /**
     * 一次绑定的作用域。
     */
    public static final class Scope implements AutoCloseable {

        private final TxnTokenSession previous;

        private boolean closed;

        private Scope(TxnTokenSession previous) {
            this.previous = previous;
        }

        /**
         * 恢复绑定之前的会话；关第二次不再动。
         */
        @Override
        public void close() {
            if (!closed) {
                closed = true;
                set(previous);
            }
        }
    }
}
