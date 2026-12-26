package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.ServerExpectation.AnyInTrustDomain;
import com.kellen.security.rpc.ServerExpectation.Exact;
import com.kellen.security.rpc.ServerExpectation.NotInPolicy;
import com.kellen.security.txn.TxnTokens;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 按策略表判断调用方与服务端身份。不缓存：每次调用都从 {@link Supplier} 取当前配置，Nacos 推送后立即生效。
 */
public class RpcAccessPolicy {

    private static final String FRAMEWORK_PREFIX = "org.apache.dubbo.";

    private final Supplier<RpcSecurityProperties> properties;

    /**
     * @param properties 当前策略
     */
    public RpcAccessPolicy(Supplier<RpcSecurityProperties> properties) {
        this.properties = properties;
    }

    /**
     * 当前配置里的模式（生效模式另按 {@link RpcSecurityMode#effective} 算）。
     *
     * @return 模式
     */
    public RpcSecurityMode liveMode() {
        return properties.get().getMode();
    }

    /**
     * 提供方判定调用方：没有身份、不在本信任域、接口不在表里、不在白名单，各自拒绝；框架自带接口放行信任域内的任何身份。
     *
     * @param interfaceName 接口全名
     * @param peer          TLS 握手验过的对端身份
     * @return 判定
     */
    public CallerDecision checkCaller(String interfaceName, Optional<SpiffeId> peer) {
        RpcSecurityProperties current = properties.get();
        if (peer.isEmpty()) {
            return new CallerDecision(false, RpcAccessReason.NO_IDENTITY, peer);
        }
        SpiffeId caller = peer.get();
        if (!caller.trustDomain().equals(trustDomain(current))) {
            return new CallerDecision(false, RpcAccessReason.FOREIGN_TRUST_DOMAIN, peer);
        }
        if (isFrameworkInterface(interfaceName)) {
            return new CallerDecision(true, RpcAccessReason.ALLOWED, peer);
        }
        RpcSecurityProperties.ServiceRule rule = current.getServices().get(interfaceName);
        if (rule == null) {
            return new CallerDecision(false, RpcAccessReason.INTERFACE_NOT_IN_POLICY, peer);
        }
        String callerName = serviceName(caller);
        boolean listed = callerName != null && rule.getCallers().contains(callerName);
        return new CallerDecision(listed, listed ? RpcAccessReason.ALLOWED : RpcAccessReason.CALLER_NOT_ALLOWED, peer);
    }

    /**
     * 消费方对服务端的期望。
     *
     * @param interfaceName 接口全名
     * @return 框架自带接口为信任域内任意身份；表里的接口为它的 {@code provider}；其余为“不在表里”
     */
    public ServerExpectation expectedServer(String interfaceName) {
        RpcSecurityProperties current = properties.get();
        if (isFrameworkInterface(interfaceName)) {
            return new AnyInTrustDomain(trustDomain(current));
        }
        RpcSecurityProperties.ServiceRule rule = current.getServices().get(interfaceName);
        if (rule == null || rule.getProvider() == null) {
            return new NotInPolicy(interfaceName);
        }
        return new Exact(SpiffeId.forService(trustDomain(current), rule.getProvider()));
    }

    /**
     * 这个接口由哪个服务提供。
     *
     * @param interfaceName 接口全名
     * @return 策略表里写的提供方服务名；框架自带接口、表里没有的接口为空
     */
    public Optional<String> providerOf(String interfaceName) {
        if (isFrameworkInterface(interfaceName)) {
            return Optional.empty();
        }
        return Optional.ofNullable(properties.get().getServices().get(interfaceName))
                .map(RpcSecurityProperties.ServiceRule::getProvider);
    }

    /**
     * 信任域内任意已认证身份：宽松模式下，策略表里没有的接口用它作期望。
     *
     * @return 当前信任域的 {@link AnyInTrustDomain}
     */
    public ServerExpectation anyInTrustDomain() {
        return new AnyInTrustDomain(trustDomain(properties.get()));
    }

    /**
     * 消费方核对服务端身份。
     *
     * @param expectation 期望
     * @param actual      TLS 握手验过的服务端身份
     * @return 相符为 {@link RpcAccessReason#ALLOWED}
     */
    public RpcAccessReason checkServer(ServerExpectation expectation, Optional<SpiffeId> actual) {
        if (actual.isEmpty()) {
            return RpcAccessReason.NO_IDENTITY;
        }
        return switch (expectation) {
            case Exact exact -> exact.id().equals(actual.get()) ? RpcAccessReason.ALLOWED : RpcAccessReason.SERVER_MISMATCH;
            case AnyInTrustDomain any -> any.trustDomain().equals(actual.get().trustDomain())
                    ? RpcAccessReason.ALLOWED : RpcAccessReason.SERVER_MISMATCH;
            case NotInPolicy ignored -> RpcAccessReason.INTERFACE_NOT_IN_POLICY;
        };
    }

    /**
     * 提供方与消费方按它决定要不要事务令牌（设计第三期“策略表”）。
     *
     * @param interfaceName 接口全名
     * @return 标了 {@code user-context: required} 的行的规则（{@code scope} 不写是 {@code fleet.rpc}）；其余（含框架自带接口、
     * 表里没有的接口）为空
     */
    public Optional<UserContextRule> userContextRule(String interfaceName) {
        if (isFrameworkInterface(interfaceName)) {
            return Optional.empty();
        }
        RpcSecurityProperties.ServiceRule rule = properties.get().getServices().get(interfaceName);
        if (rule == null || !rule.userContextRequired()) {
            return Optional.empty();
        }
        Map<String, String> authorities = new LinkedHashMap<>();
        rule.getMethods().forEach((method, methodRule) -> authorities.put(method, methodRule.getAuthority()));
        return Optional.of(new UserContextRule(scopeOf(rule), authorities));
    }

    /**
     * 申请事务令牌时要的范围，由策略表推出（计划取舍 7）。
     *
     * @param service 申请方服务名
     * @return 它是某个 {@code required} 且 {@code fleet.rpc} 的行的调用方时为 {@code fleet.rpc}；只是 {@code fleet.context} 行的调用方时为
     * {@code fleet.context}；都不是为空（不申请）
     */
    public Optional<String> requesterScope(String service) {
        boolean context = false;
        for (RpcSecurityProperties.ServiceRule rule : properties.get().getServices().values()) {
            if (rule.userContextRequired() && rule.getCallers().contains(service)) {
                if (TxnTokens.SCOPE_RPC.equals(scopeOf(rule))) {
                    return Optional.of(TxnTokens.SCOPE_RPC);
                }
                context = true;
            }
        }
        return context ? Optional.of(TxnTokens.SCOPE_CONTEXT) : Optional.empty();
    }

    /**
     * Dubbo 框架自带的接口（应用级服务发现的元数据服务等）不进策略表。
     *
     * @param interfaceName 接口全名
     * @return {@code org.apache.dubbo.} 开头时为真
     */
    public static boolean isFrameworkInterface(String interfaceName) {
        return interfaceName != null && interfaceName.startsWith(FRAMEWORK_PREFIX);
    }

    private static String trustDomain(RpcSecurityProperties current) {
        String trustDomain = current.getTrustDomain();
        if (trustDomain == null || trustDomain.isBlank()) {
            throw new IllegalStateException("fleet.security.trust-domain 未配置");
        }
        return trustDomain;
    }

    private static String scopeOf(RpcSecurityProperties.ServiceRule rule) {
        return rule.getScope() == null ? TxnTokens.SCOPE_RPC : rule.getScope();
    }

    private static String serviceName(SpiffeId id) {
        try {
            return id.serviceName();
        } catch (IllegalStateException e) {
            return null;
        }
    }
}
