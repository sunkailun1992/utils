package com.kellen.traffic;

import java.util.function.Supplier;

/**
 * 当前 HTTP、RPC 或消息处理的灰度上下文：有值表示这是灰度请求。入口核对过凭据才写入，之后信任到处理结束。
 */
public final class CanaryContext {

    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    private CanaryContext() {
    }

    public static Snapshot get() {
        return CURRENT.get();
    }

    public static void set(Snapshot snapshot) {
        if (snapshot == null) {
            clear();
        } else {
            CURRENT.set(snapshot);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 只在同步执行 {@code action} 期间绑定到当前线程，结束后恢复原来的。
     *
     * @param snapshot 灰度上下文；null 表示按普通请求执行
     * @param action   要执行的动作
     * @param <T>      返回值类型
     * @return {@code action} 的返回值
     */
    public static <T> T callWith(Snapshot snapshot, Supplier<T> action) {
        Snapshot previous = get();
        set(snapshot);
        try {
            return action.get();
        } finally {
            set(previous);
        }
    }

    /**
     * 灰度上下文的一份快照，换线程时带着走。只有标签：每往下一跳都现签凭据（{@link CanaryPolicy#route}），不沿用收到的那张。
     *
     * @param tag 灰度标签
     */
    public record Snapshot(String tag) {
    }
}
