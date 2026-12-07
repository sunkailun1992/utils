package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.txn.TxnTokens;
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
 * <p>策略不注册成 {@code @ConfigurationProperties} bean，只由本快照从环境绑定：Spring Cloud 重绑那类 bean 时先逐字段重置再绑定，
 * 并发读者会看到模式是 off、信任域为空的中间状态；一次写错的推送（例如模式拼错）还会在重绑时抛错，中断整次刷新，其余配置也不生效。</p>
 */
public final class RpcSecurityPolicySource implements Supplier<RpcSecurityProperties> {

    private static final Logger log = LoggerFactory.getLogger(RpcSecurityPolicySource.class);

    private final AtomicReference<RpcSecurityProperties> current;

    /**
     * @param initial 启动时绑定的策略（复制一份，不再读它）
     * @throws IllegalStateException 模式不是 off 而策略不合法（启动失败并写明原因，不等到每次调用才抛错）
     */
    public RpcSecurityPolicySource(RpcSecurityProperties initial) {
        RpcSecurityProperties copy = copyOf(initial);
        if (copy.getMode() != null && copy.getMode() != RpcSecurityMode.OFF) {
            try {
                validate(copy);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("服务间调用的安全策略（fleet.security.rpc）不合法：" + e.getMessage(), e);
            }
        }
        this.current = new AtomicReference<>(copy);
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

    /**
     * 按判定时的口径校验：信任域、每个提供方与调用方都实际构造一次 SPIFFE ID（服务名恰好一段）。只查非空时，大写或带空格的值会被
     * 接受，之后每次判定都抛意外异常、全服务群调用失败且没有决定计数。
     */
    private static void validate(RpcSecurityProperties policy) {
        if (policy.getMode() == null) {
            throw new IllegalArgumentException("mode 未配置");
        }
        if (policy.getTrustDomain() == null || policy.getTrustDomain().isBlank()) {
            throw new IllegalArgumentException("fleet.security.trust-domain 未配置");
        }
        String trustDomain = policy.getTrustDomain();
        policy.getServices().forEach((name, rule) -> {
            if (rule.getProvider() == null || rule.getProvider().isBlank()) {
                throw new IllegalArgumentException(name + " 缺少 provider");
            }
            if (rule.getCallers().stream().anyMatch(caller -> caller == null || caller.isBlank())) {
                throw new IllegalArgumentException(name + " 的 callers 里有空值");
            }
            requireServiceIdentity(trustDomain, rule.getProvider(), name + " 的 provider");
            rule.getCallers().forEach(caller -> requireServiceIdentity(trustDomain, caller, name + " 的 callers"));
            validateUserContext(name, rule);
        });
    }

    /**
     * 用户上下文三列（设计第三期“策略表”）：{@code user-context} 只认 {@code required}，拼错的值不能悄悄变成“不要求”；{@code scope} 与
     * {@code methods} 只在 {@code required} 的行有意义（写在别的行多半是漏了 {@code required}）；{@code scope} 只许两种范围；
     * 列出的方法都要有权限码。报错不带配置值。
     */
    private static void validateUserContext(String name, RpcSecurityProperties.ServiceRule rule) {
        String userContext = rule.getUserContext();
        if (userContext != null && !userContext.isBlank() && !rule.userContextRequired()) {
            throw new IllegalArgumentException(name + " 的 user-context 只认 " + RpcSecurityProperties.ServiceRule.REQUIRED);
        }
        if (!rule.userContextRequired()) {
            if (rule.getScope() != null || !rule.getMethods().isEmpty()) {
                throw new IllegalArgumentException(name + " 写了 scope 或 methods，但没有标 user-context: required");
            }
            return;
        }
        if (rule.getScope() != null && !TxnTokens.SCOPE_RPC.equals(rule.getScope())
                && !TxnTokens.SCOPE_CONTEXT.equals(rule.getScope())) {
            throw new IllegalArgumentException(name + " 的 scope 只许 " + TxnTokens.SCOPE_RPC + " 或 " + TxnTokens.SCOPE_CONTEXT);
        }
        rule.getMethods().forEach((method, methodRule) -> {
            if (method == null || method.isBlank() || methodRule == null || methodRule.getAuthority() == null
                    || methodRule.getAuthority().isBlank()) {
                throw new IllegalArgumentException(name + " 的 methods 里有方法缺少 authority");
            }
        });
    }

    private static void requireServiceIdentity(String trustDomain, String serviceName, String where) {
        try {
            SpiffeId.forService(trustDomain, serviceName).serviceName();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new IllegalArgumentException(where + " 不是合法的服务身份（" + serviceName + "）：" + e.getMessage(), e);
        }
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
            copied.setUserContext(rule.getUserContext());
            copied.setScope(rule.getScope());
            Map<String, RpcSecurityProperties.MethodRule> methods = new LinkedHashMap<>();
            if (rule.getMethods() != null) {
                rule.getMethods().forEach((method, methodRule) -> {
                    RpcSecurityProperties.MethodRule copiedMethod = new RpcSecurityProperties.MethodRule();
                    copiedMethod.setAuthority(methodRule == null ? null : methodRule.getAuthority());
                    methods.put(method, copiedMethod);
                });
            }
            copied.setMethods(methods);
            services.put(name, copied);
        });
        copy.setServices(services);
        return copy;
    }
}
