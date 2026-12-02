package com.kellen.security.identity;

import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 测试用身份来源：手动换证书并通知订阅方，供 Dubbo 适配层的测试使用。
 */
public final class FakeIdentitySource implements WorkloadIdentitySource {

    private final TestPki pki;

    private final List<Consumer<WorkloadIdentity>> listeners = new CopyOnWriteArrayList<>();

    private volatile WorkloadIdentity current;

    private volatile RuntimeException failure;

    /**
     * 用 TestPki 签一份 24 小时的身份。
     *
     * @param pki     测试 PKI
     * @param service 服务名
     */
    public FakeIdentitySource(TestPki pki, String service) {
        this.pki = pki;
        this.current = issue(service);
    }

    /**
     * 换成新签的一份身份并通知订阅方。
     *
     * @param service 服务名
     * @return 新身份
     */
    public WorkloadIdentity rotate(String service) {
        current = issue(service);
        listeners.forEach(listener -> listener.accept(current));
        return current;
    }

    /**
     * 之后 {@link #current()} 抛这个异常，模拟身份不可用。
     *
     * @param error 异常
     */
    public void failWith(RuntimeException error) {
        failure = error;
    }

    @Override
    public WorkloadIdentity current() {
        if (failure != null) {
            throw failure;
        }
        return current;
    }

    @Override
    public AutoCloseable subscribe(Consumer<WorkloadIdentity> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    @Override
    public X509ExtendedKeyManager keyManager() {
        return new DynamicX509KeyManager(this::current);
    }

    @Override
    public X509ExtendedTrustManager trustManager() {
        return new DynamicX509TrustManager(this::current);
    }

    private WorkloadIdentity issue(String service) {
        TestPki.IssuedIdentity issued = pki.issue(service, Duration.ofHours(24));
        return new WorkloadIdentity(SpiffeId.forService("github-dev", service), issued.chain(), issued.privateKey(),
                List.of(pki.root()));
    }
}
