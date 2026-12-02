package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;

import java.util.Optional;

/**
 * 当前 Dubbo 调用的调用方服务身份，来自 TLS 握手验过的对端证书。只在提供方同步执行期间有值，业务代码可以读。
 */
public final class RpcCallerContext {

    private static final ThreadLocal<SpiffeId> CURRENT = new ThreadLocal<>();

    private RpcCallerContext() {
    }

    /**
     * 当前调用方的身份。
     *
     * @return 调用方身份；不在提供方调用里、或对端没有身份时为空
     */
    public static Optional<SpiffeId> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /**
     * 进入一次调用，关闭时恢复原值。只给服务身份过滤器用。
     *
     * @param caller 调用方身份，可以为空
     * @return 作用域
     */
    public static Scope enter(SpiffeId caller) {
        SpiffeId previous = CURRENT.get();
        set(caller);
        return () -> set(previous);
    }

    private static void set(SpiffeId caller) {
        if (caller == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(caller);
        }
    }

    /**
     * 调用方身份的作用域。
     */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {

        @Override
        void close();
    }
}
