package com.kellen.security.http;

import com.kellen.security.identity.SecurityMode;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 内部 HTTP 安全策略的快照（同第一期 RPC 的做法）：判定读不可变的一份；配置刷新时整份重绑，校验通过才替换（删掉的路由与调用方
 * 立即失效），不通过就保留上一份、计 {@code fleet.http.identity.policy.updates{result=rejected}} 并记 ERROR（Envoy、Istio 拒收坏配置的
 * 做法）。启动模式不是 off 而策略不合法时启动失败，写明原因。
 */
public final class HttpSecurityPolicySource {

    private static final Logger log = LoggerFactory.getLogger(HttpSecurityPolicySource.class);

    private final AtomicReference<HttpSecurityPolicy> current;

    /**
     * @param initial     启动时绑定的策略
     * @param startupMode 本 JVM 的 HTTP 启动模式
     * @throws IllegalStateException 启动模式不是 off 而策略不合法
     */
    public HttpSecurityPolicySource(HttpSecurityPolicy initial, SecurityMode startupMode) {
        Objects.requireNonNull(initial, "initial");
        if (startupMode != SecurityMode.OFF) {
            try {
                initial.validate();
            } catch (IllegalArgumentException e) {
                throw invalid(e);
            }
        }
        this.current = new AtomicReference<>(initial);
    }

    /**
     * 从环境绑定初始策略。启动模式是 off 时绑不出来（例如模式写错）就用空策略并记 WARN，不影响启动。
     *
     * @param environment 环境
     * @param startupMode 本 JVM 的 HTTP 启动模式
     * @return 策略快照
     */
    public static HttpSecurityPolicySource fromEnvironment(Environment environment, SecurityMode startupMode) {
        HttpSecurityPolicy initial;
        try {
            initial = HttpSecurityPolicy.bind(environment);
        } catch (RuntimeException e) {
            if (startupMode != SecurityMode.OFF) {
                throw invalid(e);
            }
            log.warn("内部 HTTP 的安全策略（{}）绑定失败，启动模式是 off，先用空策略：{}", HttpSecurityPolicy.PREFIX, e.getMessage());
            initial = HttpSecurityPolicy.off();
        }
        return new HttpSecurityPolicySource(initial, startupMode);
    }

    /**
     * @return 当前策略
     */
    public HttpSecurityPolicy current() {
        return current.get();
    }

    /**
     * 换成新绑定的策略。
     *
     * @param binder 从当前环境绑出新策略；抛异常（例如模式写错）按无效处理
     * @return 是否已替换
     */
    public boolean update(Supplier<HttpSecurityPolicy> binder) {
        HttpSecurityPolicy next;
        try {
            next = binder.get();
            next.validate();
        } catch (RuntimeException e) {
            Metrics.globalRegistry.counter("fleet.http.identity.policy.updates", "result", "rejected").increment();
            log.error("内部 HTTP 的安全策略推送无效，继续用上一份：{}", e.getMessage());
            return false;
        }
        current.set(next);
        Metrics.globalRegistry.counter("fleet.http.identity.policy.updates", "result", "applied").increment();
        log.info("内部 HTTP 的安全策略已更新：模式 {}，{} 条具名路由", next.mode(), next.routes().size());
        return true;
    }

    private static IllegalStateException invalid(RuntimeException cause) {
        return new IllegalStateException("内部 HTTP 的安全策略（" + HttpSecurityPolicy.PREFIX + "）不合法：" + cause.getMessage(), cause);
    }
}
