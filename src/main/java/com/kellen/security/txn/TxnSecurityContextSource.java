package com.kellen.security.txn;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.oauth2.ResolveSecurityContextSource;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.traffic.CanaryContext;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Objects;
import java.util.Optional;

/**
 * 缺省的业务上下文来源（设计第三期“业务上下文”）：凭事务令牌向 user 取它签的业务上下文，缓存只存签名的形式，读出时验签。
 *
 * <ul>
 *     <li>用户上下文模式 off：交给 resolve（{@link ResolveSecurityContextSource}），不申请令牌。</li>
 *     <li>其余模式：按当前灰度路由查 {@link SecurityUserCache#getSigned}；没命中时先申请本请求的事务令牌，再在绑定了会话的线程上调
 *     {@link UserContextRpcService#current()}，由 Dubbo 消费方过滤器带上令牌。先申请，令牌服务的拒绝才会原样到这里：在消费方过滤器里
 *     失败，strict 会被包成 {@code RpcException}，permissive 还会不带令牌照常调用。</li>
 * </ul>
 *
 * <p>出错时：令牌服务明确拒绝、原因码对得上业务上下文的状态（{@link TxnTokenDeniedException#status()}）时返回那个状态，两种模式都不退回。
 * 其余都按技术故障处理（暂不可用、对不上状态的拒绝、RPC 失败、user 给的签名验不过、没有提供方）：permissive 记 {@code would_reject}
 * （原因 {@value #CONTEXT_UNAVAILABLE}，日志写起因的类名）后退回 resolve；strict 抛 {@link FleetSecurityContextUnavailableException}
 * （503），不记判定，由调用方（资源服务器、Dubbo 提供方）记 {@code rejected}，免得记两次。</p>
 *
 * <p>不像 resolve 那样绕开灰度核验没通过的请求：这里的结果由 user 算出、经 Dubbo 按请求的灰度路由，没有灰度授权的请求只会到稳定的 user，
 * 记进 {@code stable} 一路正确。</p>
 */
public final class TxnSecurityContextSource implements SecurityContextSource {

    /** 凭事务令牌取不到业务上下文的原因码。 */
    static final String CONTEXT_UNAVAILABLE = "context_unavailable";

    private final UserContextModes modes;

    private final SecurityUserCache cache;

    private final ObjectProvider<UserContextRpcService> service;

    private final SecurityContextSource fallback;

    /**
     * 构造。
     *
     * @param modes    用户上下文模式
     * @param cache    业务上下文缓存，须带核对器（{@link SignedContextCodec}），没带时按技术故障处理
     * @param service  user 的签名业务上下文接口（Dubbo 引用；user 自己是本地实现）
     * @param fallback off 时与 permissive 下技术故障时用的来源（resolve）
     */
    public TxnSecurityContextSource(UserContextModes modes, SecurityUserCache cache, ObjectProvider<UserContextRpcService> service,
                                    SecurityContextSource fallback) {
        this.modes = Objects.requireNonNull(modes, "modes");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.service = Objects.requireNonNull(service, "service");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
    }

    @Override
    public SecurityContextResult load(String userId, String requestedTenantId, TxnTokenSession session) {
        Objects.requireNonNull(session, "session");
        SecurityMode mode = modes.current();
        if (mode == SecurityMode.OFF) {
            return fallback.load(userId, requestedTenantId, session);
        }
        try {
            CanaryContext.Snapshot canary = CanaryContext.get();
            String route = SecurityUserCache.route(canary == null ? null : canary.grant().tag());
            return cache.getSigned(userId, requestedTenantId, route, () -> fetch(session)).result();
        } catch (TxnTokenDeniedException e) {
            Optional<SecurityContextResult.Status> status = e.status();
            if (status.isPresent()) {
                return SecurityContextResult.of(status.get());
            }
            return technicalFailure(mode, userId, requestedTenantId, session, e);
        } catch (RuntimeException e) {
            return technicalFailure(mode, userId, requestedTenantId, session, e);
        }
    }

    private SignedSecurityContext fetch(TxnTokenSession session) {
        UserContextRpcService rpc = service.getIfAvailable();
        if (rpc == null) {
            throw new FleetSecurityContextUnavailableException("没有签名业务上下文的提供方 UserContextRpcService", null);
        }
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session)) {
            session.token();
            return rpc.current();
        }
    }

    private SecurityContextResult technicalFailure(SecurityMode mode, String userId, String requestedTenantId, TxnTokenSession session,
                                                   RuntimeException failure) {
        if (mode == SecurityMode.STRICT) {
            if (failure instanceof FleetSecurityContextUnavailableException unavailable) {
                throw unavailable;
            }
            throw new FleetSecurityContextUnavailableException("凭事务令牌取业务上下文失败（" + failure.getClass().getSimpleName() + "）",
                    failure);
        }
        UserContextDecisions.recordHere("would_reject", CONTEXT_UNAVAILABLE, failure);
        return fallback.load(userId, requestedTenantId, session);
    }
}
