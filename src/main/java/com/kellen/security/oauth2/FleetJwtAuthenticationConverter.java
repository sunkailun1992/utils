package com.kellen.security.oauth2;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.txn.TxnTokenRejectedException;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenSessions;
import com.kellen.security.txn.UserContextDecisions;
import com.kellen.security.txn.UserContextModes;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 把已校验的访问令牌转成认证结果（Spring Security 资源服务器的 {@code jwtAuthenticationConverter} 扩展点）。
 *
 * <ul>
 *     <li>带 {@code user_id}：先开本请求的事务令牌会话（{@link TxnTokenSessions}：用户上下文模式 {@code off} 或本服务不是申请方时拿不到
 *     令牌；入站 {@code Txn-Token} 头属于同一用户就沿用），再经 {@link SecurityContextSource} 取业务上下文（第三期缺省凭事务令牌向 user
 *     取它签的业务上下文，{@code off} 时照旧 resolve；都按当前灰度路由缓存），活动租户取请求头 {@code X-Tenant-Id}。会话随认证结果交给
 *     {@link FleetSecurityContextFilter}，请求期间绑在线程上，供 Dubbo 消费方带给下游。
 *     <ul>
 *         <li>用户不存在（账号未开通）、停用、租户被拒、{@code user_id} 不属于令牌的 {@code sub}（user 服务登记的 Keycloak 用户对不上），
 *         以及 strict 下入站的事务令牌没通过核对，都生成无权限的结果，授权阶段返回 403：令牌本身有效，按 RFC 6750 §3.1 不回 401，
 *         网关 BFF 也就不会把它当成会话失效反复重新登录。</li>
 *         <li>业务上下文暂不可用（user 服务不可用、请求时取不到提供方、strict 下令牌服务或 RPC 的技术故障）抛
 *         {@link FleetSecurityContextUnavailableException}（503）；不是 {@code off} 时另计一次 {@code rejected}
 *         （{@code context_unavailable}）并记一行 ERROR，只写原因、{@code txn} 与起因的类名。</li>
 *     </ul>
 *     </li>
 *     <li>没有 {@code user_id}：{@code azp} 在机器客户端名单里生成 {@link MachineAuthenticationToken}，
 *     否则生成普通令牌结果，授权阶段返回 403。机器令牌不开会话。</li>
 * </ul>
 *
 * @author 孙凯伦
 */
public class FleetJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    /**
     * 选择活动租户的请求头。
     */
    public static final String TENANT_HEADER = "X-Tenant-Id";

    private static final Logger log = LoggerFactory.getLogger(FleetJwtAuthenticationConverter.class);

    /** 取不到业务上下文的原因码（同 Dubbo 提供方与 {@code TxnSecurityContextSource}）。 */
    private static final String CONTEXT_UNAVAILABLE = "context_unavailable";

    private final FleetOAuth2Properties properties;

    private final SecurityContextSource contextSource;

    private final TxnTokenSessions sessions;

    private final UserContextModes modes;

    private final JwtGrantedAuthoritiesConverter scopeAuthorities = new JwtGrantedAuthoritiesConverter();

    /**
     * 第一期的转换器：只经 resolve 取业务上下文，不开事务令牌会话（相当于用户上下文模式 {@code off}）。
     *
     * @param properties     utils 资源服务器配置
     * @param cache          业务上下文缓存
     * @param contextService 业务上下文提供方（本服务提供时用本地实现，否则为 Dubbo 引用）
     */
    public FleetJwtAuthenticationConverter(FleetOAuth2Properties properties, SecurityUserCache cache,
                                           ObjectProvider<SecurityContextRpcService> contextService) {
        this(properties, new ResolveSecurityContextSource(cache, contextService), null, null);
    }

    /**
     * 构造转换器。
     *
     * @param properties    utils 资源服务器配置
     * @param contextSource 业务上下文来源（资源服务器自动配置里的 {@code securityContextSource}）
     * @param sessions      事务令牌会话工厂，可为空（不开会话）
     * @param modes         用户上下文模式，可为空（按 {@code off}）
     */
    public FleetJwtAuthenticationConverter(FleetOAuth2Properties properties, SecurityContextSource contextSource,
                                           TxnTokenSessions sessions, UserContextModes modes) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.contextSource = Objects.requireNonNull(contextSource, "contextSource");
        this.sessions = sessions;
        this.modes = modes;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        String userId = jwt.getClaimAsString(properties.getUserIdClaim());
        String clientId = jwt.getClaimAsString("azp");
        if (!StringUtils.hasText(userId)) {
            Collection<GrantedAuthority> scopes = scopeAuthorities.convert(jwt);
            if (clientId != null && properties.getMachineClients().contains(clientId)) {
                return new MachineAuthenticationToken(jwt, scopes, clientId);
            }
            return new JwtAuthenticationToken(jwt, List.of(), clientId == null ? jwt.getSubject() : clientId);
        }
        HttpServletRequest request = currentRequest();
        String tenantId = requestedTenant(request);
        TxnTokenSession session;
        try {
            session = sessions == null ? TxnTokenSession.unavailable() : sessions.open(jwt, userId, tenantId, request);
        } catch (TxnTokenRejectedException e) {
            return new FleetAuthenticationToken(jwt, SecurityContextResult.of(SecurityContextResult.Status.TXN_TOKEN_REJECTED), List.of(),
                    userId);
        }
        // 沿用入站令牌而没带租户头：按令牌里的租户取，不落到缺省租户的 `_` 键（终审 Important 6）
        String contextTenant = tenantId != null ? tenantId : session.inboundTenant().orElse(null);
        SecurityContextResult result;
        try {
            result = contextSource.load(userId, contextTenant, session);
        } catch (FleetSecurityContextUnavailableException e) {
            if (modes != null && modes.current() != SecurityMode.OFF) {
                UserContextDecisions.recordUnavailable(CONTEXT_UNAVAILABLE, session.txn().orElse(null),
                        e.getCause() == null ? e : e.getCause());
            }
            throw e;
        }
        return switch (result.getStatus()) {
            case OK -> belongsToSubject(jwt, result, userId)
                    ? new FleetAuthenticationToken(jwt, result, result.getUser().getAuthorities().stream()
                    .map(SimpleGrantedAuthority::new).toList(), userId, session)
                    : new FleetAuthenticationToken(jwt, SecurityContextResult.of(SecurityContextResult.Status.SUBJECT_MISMATCH),
                    List.of(), userId, session);
            case USER_NOT_FOUND, DISABLED, TENANT_DENIED, SUBJECT_MISMATCH, TXN_TOKEN_REJECTED ->
                    new FleetAuthenticationToken(jwt, result, List.of(), userId, session);
        };
    }

    /**
     * 令牌里的 {@code user_id} 是否属于令牌的 {@code sub}：OIDC Core §5.7 规定 iss + sub 才是终端用户的稳定标识，
     * user 服务登记了每个用户对应的 Keycloak 用户（{@link com.kellen.security.SecurityUser#getIdpSubject()}），两者必须一致。
     * 提供方没给（2.0.7 及更早的 user 服务、滚动升级期间的缓存副本）时不核对，记一行警告。不记录令牌与 sub。
     */
    private static boolean belongsToSubject(Jwt jwt, SecurityContextResult result, String userId) {
        String idpSubject = result.getUser().getIdpSubject();
        if (!StringUtils.hasText(idpSubject)) {
            log.warn("业务上下文没有登记 Keycloak 用户，本次未核对令牌的 sub：user_id={}", userId);
            return true;
        }
        if (idpSubject.equals(jwt.getSubject())) {
            return true;
        }
        log.warn("访问令牌的 sub 与 user 服务登记的 Keycloak 用户不一致，拒绝访问：user_id={}", userId);
        return false;
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }

    private static String requestedTenant(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String tenantId = request.getHeader(TENANT_HEADER);
        return StringUtils.hasText(tenantId) ? tenantId.trim() : null;
    }
}
