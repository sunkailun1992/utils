package com.kellen.security.rpc;

import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 服务间调用安全策略的快照：判定读的是一份不可变的副本，配置刷新时绑出新的一份，校验通过才整份替换，不通过就保留上一份并记
 * ERROR（Envoy、Istio 拒收坏配置的做法）。
 *
 * <p>不直接读 {@code @ConfigurationProperties} 那个 bean：Spring Cloud 重绑时先把它逐字段重置再绑定，并发读者会看到模式是 off、
 * 信任域为空的中间状态；绑定失败时它还会停在重置状态。</p>
 */
public final class RpcSecurityPolicySource implements Supplier<RpcSecurityProperties> {

    private static final Logger log = LoggerFactory.getLogger(RpcSecurityPolicySource.class);

    private final AtomicReference<RpcSecurityProperties> current;

    /**
     * @param initial 启动时绑定的策略（复制一份，不再读它）
     */
    public RpcSecurityPolicySource(RpcSecurityProperties initial) {
        this.current = new AtomicReference<>(copyOf(initial));
    }

    @Override
    public RpcSecurityProperties get() {
        return current.get();
    }

    /**
     * 换成新绑定的策略。
     *
     * @param binder 从当前环境绑出新策略；抛异常（例如模式写错）按无效处理
     * @return 是否已替换
     */
    public boolean update(Supplier<RpcSecurityProperties> binder) {
        RpcSecurityProperties next;
        try {
            next = copyOf(binder.get());
            validate(next);
        } catch (RuntimeException e) {
            Metrics.globalRegistry.counter("fleet.rpc.identity.policy.updates", "result", "rejected").increment();
            log.error("服务间调用的安全策略推送无效，继续用上一份：{}", e.getMessage());
            return false;
        }
        current.set(next);
        Metrics.globalRegistry.counter("fleet.rpc.identity.policy.updates", "result", "applied").increment();
        log.info("服务间调用的安全策略已更新：模式 {}，{} 个接口", next.getMode(), next.getServices().size());
        return true;
    }

    private static void validate(RpcSecurityProperties policy) {
        if (policy.getMode() == null) {
            throw new IllegalArgumentException("mode 未配置");
        }
        if (policy.getTrustDomain() == null || policy.getTrustDomain().isBlank()) {
            throw new IllegalArgumentException("trust-domain 未配置");
        }
        policy.getServices().forEach((name, rule) -> {
            if (rule.getProvider() == null || rule.getProvider().isBlank()) {
                throw new IllegalArgumentException(name + " 缺少 provider");
            }
            if (rule.getCallers().stream().anyMatch(caller -> caller == null || caller.isBlank())) {
                throw new IllegalArgumentException(name + " 的 callers 里有空值");
            }
        });
    }

    private static RpcSecurityProperties copyOf(RpcSecurityProperties source) {
        RpcSecurityProperties copy = new RpcSecurityProperties();
        copy.setMode(source.getMode());
        copy.setTrustDomain(source.getTrustDomain());
        Map<String, RpcSecurityProperties.ServiceRule> services = new LinkedHashMap<>();
        source.getServices().forEach((name, rule) -> {
            RpcSecurityProperties.ServiceRule copied = new RpcSecurityProperties.ServiceRule();
            copied.setProvider(rule.getProvider());
            copied.setCallers(rule.getCallers() == null ? List.of() : List.copyOf(rule.getCallers()));
            services.put(name, copied);
        });
        copy.setServices(services);
        return copy;
    }
}
