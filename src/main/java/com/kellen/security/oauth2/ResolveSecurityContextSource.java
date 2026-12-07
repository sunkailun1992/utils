package com.kellen.security.oauth2;

import com.kellen.config.web.CanaryGrantBindingFilter;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.traffic.CanaryContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * 经 {@link SecurityContextRpcService#resolve} 取业务上下文（第一、二期的做法）：按当前灰度路由查 {@link SecurityUserCache} 的不签名形式，
 * 未命中时 Dubbo 调 user 服务。用户上下文模式为 off 时用它，permissive 下凭事务令牌取不到时也退回它；不用事务令牌会话。
 *
 * <p>缓存的路由与随后 Dubbo 调用的路由取自同一份 {@link CanaryContext}（灰度授权在认证之前已写入），灰度请求查到的结果只存在灰度一路。
 * 灰度核验没通过的请求（{@link CanaryGrantBindingFilter#GRANT_REJECTED_ATTRIBUTE}）随后会被拒绝，不读也不写缓存：它没有灰度上下文，
 * 结果却可能由灰度代码算出（user 的灰度实例上提供方就是本实例），记进 {@code stable} 一路会被稳定实例拿去用。</p>
 *
 * <p>user 服务不可用（含请求时取不到提供方）抛 {@link FleetSecurityContextUnavailableException}（503）。</p>
 */
public final class ResolveSecurityContextSource implements SecurityContextSource {

    private final SecurityUserCache cache;

    private final ObjectProvider<SecurityContextRpcService> contextService;

    /**
     * 构造。
     *
     * @param cache          业务上下文缓存
     * @param contextService 业务上下文提供方（本服务提供时用本地实现，否则为 Dubbo 引用）
     */
    public ResolveSecurityContextSource(SecurityUserCache cache, ObjectProvider<SecurityContextRpcService> contextService) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.contextService = Objects.requireNonNull(contextService, "contextService");
    }

    @Override
    public SecurityContextResult load(String userId, String requestedTenantId, TxnTokenSession session) {
        SecurityContextRpcService service = contextService.getIfAvailable();
        if (service == null) {
            throw new FleetSecurityContextUnavailableException("没有业务上下文提供方 SecurityContextRpcService", null);
        }
        Supplier<SecurityContextResult> loader = () -> {
            try {
                return service.resolve(userId, requestedTenantId);
            } catch (RuntimeException ex) {
                throw new FleetSecurityContextUnavailableException("加载用户安全上下文失败：" + ex.getMessage(), ex);
            }
        };
        if (rejectedByCanaryRules()) {
            return loader.get();
        }
        CanaryContext.Snapshot canary = CanaryContext.get();
        return cache.get(userId, requestedTenantId, SecurityUserCache.route(canary == null ? null : canary.grant().tag()), loader);
    }

    private static boolean rejectedByCanaryRules() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes != null && Boolean.TRUE.equals(
                attributes.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST));
    }
}
