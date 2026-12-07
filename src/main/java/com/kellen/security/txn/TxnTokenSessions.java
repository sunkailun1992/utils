package com.kellen.security.txn;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.traffic.CanaryContext;
import com.kellen.utils.http.IpUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 给资源服务器收到的每个外部请求开事务令牌会话（设计第三期“调用方”；计划取舍 9、10、11），认证转换器在取业务上下文之前调用。
 *
 * <ul>
 *     <li>用户上下文模式 {@code off}、没有请求，或本服务按策略表不是申请方（不是任何 {@code user-context: required} 行的调用方，如 user）：
 *     {@link TxnTokenSession#unavailable()}，入站头不看。</li>
 *     <li>请求带 {@value TxnTokens#HTTP_HEADER} 头（信任域内的调用方转来；网关剥掉外部请求的这个头）：验证后核对取舍 10 的其余四项——
 *     范围含 {@value TxnTokens#SCOPE_RPC}（{@code insufficient_scope}）、{@code sub} 等于访问令牌的 {@code user_id} 且
 *     {@code tctx.idp_sub} 等于访问令牌的 {@code sub}（{@code subject_mismatch}）、有租户头时等于 {@code tctx.tenant_id}
 *     （{@code tenant_mismatch}）。都通过就沿用这张（{@link TxnTokenSession#of}），计 {@code allowed}。同一请求带了不止一个这种头、
 *     或头是空白，按 {@code malformed}。</li>
 *     <li>不通过：strict 记 {@code rejected} 后抛 {@link TxnTokenRejectedException}，转换器回 403“事务令牌无效”；permissive 记
 *     {@code would_reject}，忽略这个头，按下一条自己申请。公钥集合暂不可用（{@code keys_unavailable}，含没有验证器）是技术故障，
 *     不是令牌不对：strict 记 {@code rejected} 与一行 ERROR 后按业务上下文暂不可用抛 {@link FleetSecurityContextUnavailableException}
 *     （503，取舍 11）。</li>
 *     <li>否则：要用时才申请的会话（{@link TxnTokenSession#acquiring}），申请参数是访问令牌原文、租户头、来源地址
 *     （{@link IpUtils#getClientIp}）、入口方式与当前的灰度快照；入口方式取 {@code X-Forwarded-Proto} 的最后一个值（最靠近本服务的
 *     代理写的），没有这个头取请求的 scheme。没有令牌服务客户端时拿不到令牌（{@link TxnTokenSession#unavailable()}）。</li>
 * </ul>
 *
 * <p>判定计 {@code fleet.user.context.decisions{link=http,side=resource-server,service=-}}；日志只写原因与验过的令牌的 {@code txn}，
 * 不写令牌。</p>
 */
public final class TxnTokenSessions {

    /** 入站令牌的范围不含 {@value TxnTokens#SCOPE_RPC}。 */
    static final String INSUFFICIENT_SCOPE = "insufficient_scope";

    /** 入站令牌的用户不是访问令牌的用户。 */
    static final String SUBJECT_MISMATCH = "subject_mismatch";

    /** 入站令牌的租户不是租户头的租户。 */
    static final String TENANT_MISMATCH = "tenant_mismatch";

    private static final String ALLOWED = "allowed";

    private static final String FORWARDED_PROTO = "X-Forwarded-Proto";

    private final UserContextModes modes;

    private final TxnTokenVerifier verifier;

    private final TxnTokenServiceClient client;

    private final RpcAccessPolicy policy;

    private final String serviceName;

    /**
     * 构造。
     *
     * @param modes       用户上下文模式
     * @param verifier    事务令牌验证器，可为空（入站头一律按 {@code keys_unavailable}）
     * @param client      令牌服务客户端，可为空（拿不到令牌）
     * @param policy      策略表，可为空（不是申请方）
     * @param serviceName 本服务名（{@code spring.application.name}），按它在策略表里查是不是申请方
     */
    public TxnTokenSessions(UserContextModes modes, TxnTokenVerifier verifier, TxnTokenServiceClient client, RpcAccessPolicy policy,
                            String serviceName) {
        this.modes = Objects.requireNonNull(modes, "modes");
        this.verifier = verifier;
        this.client = client;
        this.policy = policy;
        this.serviceName = serviceName;
    }

    /**
     * 开本请求的会话。
     *
     * @param accessToken       已校验的访问令牌
     * @param userId            访问令牌的 {@code user_id}
     * @param requestedTenantId 租户头选的租户，没带为空
     * @param request           当前请求，可为空
     * @return 会话
     * @throws TxnTokenRejectedException                strict 下入站的事务令牌没通过核对
     * @throws FleetSecurityContextUnavailableException strict 下入站的事务令牌暂时无法验证（公钥集合暂不可用）
     */
    public TxnTokenSession open(Jwt accessToken, String userId, String requestedTenantId, HttpServletRequest request) {
        Objects.requireNonNull(accessToken, "accessToken");
        SecurityMode mode = modes.current();
        if (mode == SecurityMode.OFF || request == null || !requester()) {
            return TxnTokenSession.unavailable();
        }
        Enumeration<String> headers = request.getHeaders(TxnTokens.HTTP_HEADER);
        List<String> inbound = headers == null ? List.of() : Collections.list(headers);
        if (!inbound.isEmpty()) {
            Optional<TxnTokenSession> reused = reuse(mode, inbound, accessToken, userId, requestedTenantId);
            if (reused.isPresent()) {
                return reused.get();
            }
        }
        if (client == null) {
            return TxnTokenSession.unavailable();
        }
        return TxnTokenSession.acquiring(new TxnTokenRequest(accessToken.getTokenValue(), requestedTenantId, IpUtils.getClientIp(request),
                transport(request), CanaryContext.get()), client);
    }

    private boolean requester() {
        return policy != null && serviceName != null && policy.requesterScope(serviceName).isPresent();
    }

    /**
     * 核对入站头：通过返回沿用它的会话；permissive 下不通过返回空（改为自己申请）；strict 下不通过抛出。
     */
    private Optional<TxnTokenSession> reuse(SecurityMode mode, List<String> inbound, Jwt accessToken, String userId,
                                            String requestedTenantId) {
        VerifiedTxnToken token = null;
        String failure;
        Throwable cause = null;
        try {
            token = verify(inbound);
            failure = check(token, accessToken, userId, requestedTenantId);
        } catch (TxnTokenRejectedException e) {
            failure = e.reason();
            cause = e.getCause();
        }
        if (failure == null) {
            UserContextDecisions.recordResourceServer(ALLOWED, ALLOWED, token.txn(), null);
            return Optional.of(TxnTokenSession.of(token));
        }
        String txn = token == null ? null : token.txn();
        if (mode != SecurityMode.STRICT) {
            UserContextDecisions.recordResourceServer("would_reject", failure, txn, cause);
            return Optional.empty();
        }
        if (TxnTokenRejectedException.KEYS_UNAVAILABLE.equals(failure)) {
            UserContextDecisions.recordUnavailable(failure, txn, cause);
            throw new FleetSecurityContextUnavailableException("入站的事务令牌暂时无法验证（" + failure + "）", cause);
        }
        UserContextDecisions.recordResourceServer("rejected", failure, txn, cause);
        throw new TxnTokenRejectedException(failure, cause);
    }

    private VerifiedTxnToken verify(List<String> inbound) {
        String compact = inbound.getFirst();
        if (inbound.size() != 1 || compact == null || compact.isBlank()) {
            throw new TxnTokenRejectedException(TxnTokenRejectedException.MALFORMED);
        }
        TxnTokenVerifier current = verifier;
        if (current == null) {
            throw new TxnTokenRejectedException(TxnTokenRejectedException.KEYS_UNAVAILABLE);
        }
        try {
            return current.verify(compact);
        } catch (TxnTokenRejectedException e) {
            throw e;
        } catch (RuntimeException e) {
            // 公钥来源抛了意外的异常：验不了，按公钥集合暂不可用（同 Dubbo 提供方）
            throw new TxnTokenRejectedException(TxnTokenRejectedException.KEYS_UNAVAILABLE, e);
        }
    }

    /**
     * 取舍 10 的其余四项；都通过返回 {@code null}。
     */
    private static String check(VerifiedTxnToken token, Jwt accessToken, String userId, String requestedTenantId) {
        if (!token.scopes().contains(TxnTokens.SCOPE_RPC)) {
            return INSUFFICIENT_SCOPE;
        }
        String subject = accessToken.getSubject();
        if (!token.userId().equals(userId) || subject == null || !subject.equals(token.idpSubject())) {
            return SUBJECT_MISMATCH;
        }
        if (requestedTenantId != null && !requestedTenantId.equals(token.tenantId())) {
            return TENANT_MISMATCH;
        }
        return null;
    }

    /**
     * 入口方式：{@code X-Forwarded-Proto} 的最后一个值（多个头、逗号分隔都算），没有这个头取请求的 scheme。
     */
    private static String transport(HttpServletRequest request) {
        String last = null;
        Enumeration<String> values = request.getHeaders(FORWARDED_PROTO);
        while (values != null && values.hasMoreElements()) {
            String value = values.nextElement();
            for (String part : value == null ? new String[0] : value.split(",")) {
                if (!part.isBlank()) {
                    last = part.trim();
                }
            }
        }
        return last == null ? request.getScheme() : last;
    }
}
