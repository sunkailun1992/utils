package com.kellen.config.dubbo.tls;

import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.rpc.UserContextRule;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.TxnTokenRejectedException;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextDecisions;
import com.kellen.security.txn.UserContextModes;
import com.kellen.security.txn.VerifiedTxnToken;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 提供方的事务令牌过滤器（设计第三期“提供方：验证与授权”；计划取舍 12）：按事务令牌建立用户上下文，核对范围、租户与方法权限码。
 *
 * <p>排在服务身份过滤器（order {@code -20_000}，给出直接调用方）与上下文传递过滤器（order {@code 0}，写入附件里的租户）之后。每次调用：</p>
 * <ol>
 *   <li>读出附件 {@value TxnTokens#ATTACHMENT}，从调用与服务端附件里删掉（不分大小写）：业务代码读不到令牌，Dubbo 也不会把服务端附件
 *   带给下游。用户上下文模式 {@code off}（含没在 Spring 里、没注入模式）到此为止。</li>
 *   <li>接口在策略表里没标 {@code user-context: required}（含身份没装、没有策略表）：直接执行。</li>
 *   <li>没带令牌：{@code missing_token}。</li>
 *   <li>验证令牌：原因用验证器的原因码；没注入验证器、或公钥来源抛了意外异常，按 {@code keys_unavailable}。</li>
 *   <li>令牌须满足这一行的范围（{@link TxnTokens#satisfies}），否则 {@code insufficient_scope}；令牌没有 {@value TxnTokens#SCOPE_RPC}
 *   时只能由发起方自己用：{@code req_wl} 须等于直接调用方，否则 {@code requester_mismatch}。</li>
 *   <li>上下文传递过滤器写入的租户不为空、且不等于令牌租户：{@code tenant_mismatch}。</li>
 *   <li>接口是 {@link UserContextRpcService}：只绑定 {@link TxnTokenContext} 后执行（在这里建业务上下文就成了自己调自己）。</li>
 *   <li>按令牌的用户与租户取业务上下文：不是 {@code OK} 为 {@code context_denied}，取不到为 {@code context_unavailable}。</li>
 *   <li>方法要求权限码而用户没有：{@code missing_authority}。</li>
 *   <li>都通过：绑定 {@link TxnTokenContext}，写 {@link UserContextHolder}，{@link TenantContextHolder} 写令牌租户，执行；结束后三者都恢复
 *   进来时的值（injvm 调用在调用方线程上执行，不能一律清掉）。</li>
 * </ol>
 *
 * <p>第 3–9 步不通过：strict 抛 {@link RpcException#FORBIDDEN_EXCEPTION}（消息只带接口与原因码），业务方法不执行；permissive 记“本该拒绝”，
 * 什么都不绑定，照常执行。判定按 {@code fleet.user.context.decisions{link=rpc,side=provider}} 计数，放行的原因码是 {@code allowed}；
 * 拒绝日志记接口、直接调用方、原因与 {@code txn}，不记令牌。</p>
 */
@Activate(group = CommonConstants.PROVIDER, order = 100)
public class TxnTokenProviderFilter implements Filter {

    static final String ALLOWED = "allowed";

    static final String MISSING_TOKEN = "missing_token";

    static final String INSUFFICIENT_SCOPE = "insufficient_scope";

    static final String REQUESTER_MISMATCH = "requester_mismatch";

    static final String TENANT_MISMATCH = "tenant_mismatch";

    static final String CONTEXT_DENIED = "context_denied";

    static final String CONTEXT_UNAVAILABLE = "context_unavailable";

    static final String MISSING_AUTHORITY = "missing_authority";

    private static final String CONTEXT_SERVICE = UserContextRpcService.class.getName();

    private volatile UserContextModes userContextModes;

    private volatile TxnTokenVerifier txnTokenVerifier;

    private volatile SecurityContextSource securityContextSource;

    /**
     * Dubbo 按 SPI 创建（每个模块一个实例），协作对象经下面的 setter 注入。
     */
    public TxnTokenProviderFilter() {
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code userContextModes}）；不在 Spring 里时不注入，按 {@code off} 处理。
     *
     * @param userContextModes 用户上下文模式
     */
    public void setUserContextModes(UserContextModes userContextModes) {
        this.userContextModes = userContextModes;
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code txnTokenVerifier}）；没注入时不信任何令牌（{@code keys_unavailable}）。
     *
     * @param txnTokenVerifier 事务令牌验证器
     */
    public void setTxnTokenVerifier(TxnTokenVerifier txnTokenVerifier) {
        this.txnTokenVerifier = txnTokenVerifier;
    }

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code securityContextSource}，user 里是本地计算的那一个）；没注入时取不到业务上下文
     * （{@code context_unavailable}）。
     *
     * @param securityContextSource 业务上下文来源
     */
    public void setSecurityContextSource(SecurityContextSource securityContextSource) {
        this.securityContextSource = securityContextSource;
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        Object attached = invocation.getObjectAttachment(TxnTokens.ATTACHMENT);
        removeTokens(invocation.getObjectAttachments());
        removeTokens(RpcContext.getServerAttachment().getObjectAttachments());
        UserContextModes modes = userContextModes;
        SecurityMode mode = modes == null ? SecurityMode.OFF : modes.current();
        if (mode == SecurityMode.OFF) {
            return invoker.invoke(invocation);
        }
        URL url = invoker.getUrl();
        String service = url.getServiceInterface();
        Optional<UserContextRule> rule = DubboIdentityBridge.forModel(url.getOrDefaultApplicationModel())
                .map(DubboIdentityBridge.Installed::policy)
                .flatMap(policy -> policy.userContextRule(service));
        if (rule.isEmpty()) {
            return invoker.invoke(invocation);
        }
        Optional<SpiffeId> caller = RpcCallerContext.current();
        Check check = check(service, rule.get(), invocation.getMethodName(), attached, caller);
        if (check.failure() != null) {
            String result = mode == SecurityMode.STRICT ? "rejected" : "would_reject";
            UserContextDecisions.recordProvider(service, result, check.failure(), caller, txnOf(check.token()), check.cause());
            if (mode == SecurityMode.STRICT) {
                throw new RpcException(RpcException.FORBIDDEN_EXCEPTION, "User context rejected: " + service + " " + check.failure());
            }
            return invoker.invoke(invocation);
        }
        UserContextDecisions.recordProvider(service, ALLOWED, ALLOWED, caller, check.token().txn(), null);
        SecurityUser previousUser = UserContextHolder.get();
        String previousTenant = TenantContextHolder.getTenantId();
        try (TxnTokenContext.Scope ignored = TxnTokenContext.bind(check.token())) {
            if (check.user() != null) {
                UserContextHolder.set(check.user());
                TenantContextHolder.setTenantId(check.token().tenantId());
            }
            return invoker.invoke(invocation);
        } finally {
            UserContextHolder.set(previousUser);
            TenantContextHolder.setTenantId(previousTenant);
        }
    }

    /**
     * 第 3–9 步。
     */
    private Check check(String service, UserContextRule rule, String method, Object attached, Optional<SpiffeId> caller) {
        if (attached == null) {
            return Check.failed(MISSING_TOKEN, null, null);
        }
        VerifiedTxnToken token;
        try {
            token = verify(attached);
        } catch (TxnTokenRejectedException e) {
            return Check.failed(e.reason(), null, e.getCause());
        } catch (RuntimeException e) {
            return Check.failed(TxnTokenRejectedException.KEYS_UNAVAILABLE, null, e);
        }
        if (!TxnTokens.satisfies(token.scopes(), rule.scope())) {
            return Check.failed(INSUFFICIENT_SCOPE, token, null);
        }
        if (!token.scopes().contains(TxnTokens.SCOPE_RPC) && !caller.filter(token.requestingWorkload()::equals).isPresent()) {
            return Check.failed(REQUESTER_MISMATCH, token, null);
        }
        // TenantContextHolder 不存空白值（写入空白即清除），有值就是附件里带来的租户
        String attachedTenant = TenantContextHolder.getTenantId();
        if (attachedTenant != null && !attachedTenant.equals(token.tenantId())) {
            return Check.failed(TENANT_MISMATCH, token, null);
        }
        if (CONTEXT_SERVICE.equals(service)) {
            return Check.passed(token, null);
        }
        SecurityContextSource source = securityContextSource;
        if (source == null) {
            return Check.failed(CONTEXT_UNAVAILABLE, token, null);
        }
        SecurityContextResult context;
        try {
            context = source.load(token.userId(), token.tenantId(), TxnTokenSession.of(token));
        } catch (RuntimeException e) {
            return Check.failed(CONTEXT_UNAVAILABLE, token, e);
        }
        if (context.getStatus() != SecurityContextResult.Status.OK) {
            return Check.failed(CONTEXT_DENIED, token, null);
        }
        String authority = rule.methodAuthorities().get(method);
        List<String> authorities = context.getUser().getAuthorities();
        if (authority != null && (authorities == null || !authorities.contains(authority))) {
            return Check.failed(MISSING_AUTHORITY, token, null);
        }
        return Check.passed(token, context.getUser());
    }

    private VerifiedTxnToken verify(Object attached) {
        TxnTokenVerifier verifier = txnTokenVerifier;
        if (verifier == null) {
            throw new TxnTokenRejectedException(TxnTokenRejectedException.KEYS_UNAVAILABLE);
        }
        if (!(attached instanceof String compact)) {
            throw new TxnTokenRejectedException(TxnTokenRejectedException.MALFORMED);
        }
        return verifier.verify(compact);
    }

    private static String txnOf(VerifiedTxnToken token) {
        return token == null ? null : token.txn();
    }

    private static void removeTokens(Map<String, Object> attachments) {
        if (attachments != null) {
            attachments.keySet().removeIf(TxnTokens.ATTACHMENT::equalsIgnoreCase);
        }
    }

    /**
     * 核对结果：{@code failure} 为空即通过；{@code token} 是验过的令牌（验证前就失败时为空），{@code user} 是业务上下文（业务上下文接口为空）。
     */
    private record Check(String failure, VerifiedTxnToken token, SecurityUser user, Throwable cause) {

        static Check failed(String reason, VerifiedTxnToken token, Throwable cause) {
            return new Check(reason, token, null, cause);
        }

        static Check passed(VerifiedTxnToken token, SecurityUser user) {
            return new Check(null, token, user, null);
        }
    }
}
