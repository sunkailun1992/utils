package com.kellen.security.oauth2;

import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenSession;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * 假的 user 业务上下文接口（第三期）：返回登记的签名业务上下文，并记下每次调用时线程上绑定的事务令牌会话。
 */
public final class StubUserContextRpcService implements UserContextRpcService {

    private final List<Optional<TxnTokenSession>> boundSessions = new CopyOnWriteArrayList<>();

    private volatile Supplier<SignedSecurityContext> answer = () -> {
        throw new IllegalStateException("没有登记应答");
    };

    /**
     * 之后的调用都返回它。
     *
     * @param result 签名的业务上下文
     */
    public void answer(SignedSecurityContext result) {
        this.answer = () -> result;
    }

    /**
     * 之后的调用都抛出该异常（模拟 RPC 故障）。
     *
     * @param failure 异常
     */
    public void failWith(RuntimeException failure) {
        this.answer = () -> {
            throw failure;
        };
    }

    /**
     * 每次调用时线程上绑定的会话。
     *
     * @return 按调用顺序
     */
    public List<Optional<TxnTokenSession>> boundSessions() {
        return List.copyOf(boundSessions);
    }

    @Override
    public SignedSecurityContext current() {
        boundSessions.add(TxnTokenBinding.current());
        return answer.get();
    }
}
