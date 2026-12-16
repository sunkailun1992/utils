package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.LocalRejection;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenDeniedException;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenUnavailableException;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextDecisions;
import com.kellen.security.txn.UserContextModes;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;

import java.util.Map;
import java.util.Optional;

/**
 * 消费方的事务令牌过滤器（设计第三期“调用端过滤器”；计划取舍 12）：给要求用户上下文的接口带上本请求的事务令牌。
 *
 * <ol>
 *   <li>先删掉调用与线程上客户端附件里已有的 {@value TxnTokens#ATTACHMENT} 附件，不分大小写：Dubbo 在过滤器链之后才把客户端附件并进
 *   调用（没有的键才并），Triple 又把附件键转成小写的 HTTP/2 头，大小写不同的残留会盖掉或混进本请求的令牌。</li>
 *   <li>用户上下文模式 {@code off}（含没在 Spring 里、没注入模式）：直接调用。</li>
 *   <li>接口在策略表里标了 {@code user-context: required}：线程上绑定了会话就写附件 {@value TxnTokens#ATTACHMENT} = 会话的令牌（第一次
 *   用时申请）。拿不到时（没绑定记原因 {@code missing_token}，申请失败记 {@code acquisition_failed}）：strict 抛
 *   {@link RpcException#FORBIDDEN_EXCEPTION}、不发请求，并标上 {@link LocalRejection}（熔断不把它算成对方的失败）；
 *   permissive 记“本该拒绝”，照常调用。</li>
 *   <li>接口没有这条要求（含身份没装、没有策略表）：不写附件，也不触发申请。</li>
 * </ol>
 *
 * <p>同步调用的重试在同一线程上进行，绑定仍在。判定按 {@code fleet.user.context.decisions{link=rpc,side=consumer}} 计数，放行不计。</p>
 */
@Activate(group = CommonConstants.CONSUMER, order = 100)
public class TxnTokenConsumerFilter implements Filter {

    private volatile UserContextModes userContextModes;

    /**
     * Dubbo 按名字从 Spring 注入（bean {@code userContextModes}）；不在 Spring 里时不注入，按 {@code off} 处理。
     *
     * @param userContextModes 用户上下文模式
     */
    public void setUserContextModes(UserContextModes userContextModes) {
        this.userContextModes = userContextModes;
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        removeLeftovers(invocation.getObjectAttachments());
        removeLeftovers(RpcContext.getClientAttachment().getObjectAttachments());
        UserContextModes modes = userContextModes;
        SecurityMode mode = modes == null ? SecurityMode.OFF : modes.current();
        if (mode == SecurityMode.OFF) {
            return invoker.invoke(invocation);
        }
        URL url = invoker.getUrl();
        String service = url.getServiceInterface();
        Optional<RpcAccessPolicy> policy = DubboIdentityBridge.forModel(url.getOrDefaultApplicationModel())
                .map(DubboIdentityBridge.Installed::policy);
        if (policy.flatMap(candidate -> candidate.userContextRule(service)).isEmpty()) {
            return invoker.invoke(invocation);
        }
        Optional<TxnTokenSession> session = TxnTokenBinding.current();
        String reason = "missing_token";
        RuntimeException failure = null;
        String token = null;
        if (session.isPresent()) {
            try {
                token = session.get().token();
            } catch (TxnTokenDeniedException | TxnTokenUnavailableException e) {
                reason = "acquisition_failed";
                failure = e;
            }
        }
        if (token != null) {
            invocation.setObjectAttachment(TxnTokens.ATTACHMENT, token);
            return invoker.invoke(invocation);
        }
        if (mode == SecurityMode.STRICT) {
            UserContextDecisions.record("rpc", "consumer", service, "rejected", reason);
            LocalRejection.mark(invocation);
            throw new RpcException(RpcException.FORBIDDEN_EXCEPTION,
                    "User context rejected: " + service + " " + reason + "（接口要求用户上下文，本请求拿不到事务令牌，不发请求）", failure);
        }
        UserContextDecisions.record("rpc", "consumer", service, "would_reject", reason);
        return invoker.invoke(invocation);
    }

    private static void removeLeftovers(Map<String, Object> attachments) {
        if (attachments != null) {
            attachments.keySet().removeIf(TxnTokens.ATTACHMENT::equalsIgnoreCase);
        }
    }
}
