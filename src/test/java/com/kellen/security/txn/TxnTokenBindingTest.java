package com.kellen.security.txn;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 事务令牌会话的线程绑定（设计第三期“调用方”；ai、ai-agent 的响应式流在绑定用户的同一处绑定会话）：作用域可以嵌套，关闭时恢复
 * 之前的绑定；只在绑定它的线程上可见。
 */
class TxnTokenBindingTest {

    private final TxnTokenSession first = session();

    private final TxnTokenSession second = session();

    @Test
    void nestedScopesRestoreThePreviousBinding() {
        try (TxnTokenBinding.Scope outer = TxnTokenBinding.bind(first)) {
            try (TxnTokenBinding.Scope inner = TxnTokenBinding.bind(second)) {
                assertThat(TxnTokenBinding.current()).containsSame(second);
            }
            assertThat(TxnTokenBinding.current()).containsSame(first);
        }
    }

    @Test
    void nothingIsLeftOnTheThreadAfterTheScopeCloses() {
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(first)) {
            assertThat(TxnTokenBinding.current()).isPresent();
        }

        assertThat(TxnTokenBinding.current()).isEmpty();
    }

    /** 绑定空值：作用域内看不到外层的会话，关闭后外层的回来。 */
    @Test
    void bindingNothingHidesTheOuterSessionInsideTheScope() {
        try (TxnTokenBinding.Scope outer = TxnTokenBinding.bind(first)) {
            try (TxnTokenBinding.Scope inner = TxnTokenBinding.bind(null)) {
                assertThat(TxnTokenBinding.current()).isEmpty();
            }
            assertThat(TxnTokenBinding.current()).containsSame(first);
        }
    }

    /** 作用域关第二次不再动：不会把后来的绑定换回它记下的那个。 */
    @Test
    void closingAScopeTwiceDoesNotDisturbALaterBinding() {
        try (TxnTokenBinding.Scope outer = TxnTokenBinding.bind(first)) {
            TxnTokenBinding.Scope inner = TxnTokenBinding.bind(second);
            inner.close();
            try (TxnTokenBinding.Scope later = TxnTokenBinding.bind(second)) {
                inner.close();

                assertThat(TxnTokenBinding.current()).containsSame(second);
            }
        }
    }

    @Test
    void otherThreadsDoNotSeeTheBinding() throws Exception {
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(first);
             ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Optional<TxnTokenSession> seen = pool.submit(TxnTokenBinding::current).get(10, TimeUnit.SECONDS);

            assertThat(seen).isEmpty();
        }
    }

    private static TxnTokenSession session() {
        return TxnTokenSession.acquiring(new TxnTokenRequest("subject-access-token", null, null, "https", null),
                request -> "unused");
    }
}
