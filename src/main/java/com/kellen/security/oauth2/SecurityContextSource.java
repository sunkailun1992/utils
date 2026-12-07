package com.kellen.security.oauth2;

import com.kellen.security.txn.TxnTokenSession;

/**
 * 业务上下文从哪里来（设计第三期“业务上下文”）：资源服务器与 Dubbo 提供方经它取当前用户在请求租户下的业务上下文。
 *
 * <p>缺省是 {@link com.kellen.security.txn.TxnSecurityContextSource}：用户上下文模式不是 off 时凭事务令牌向 user 取它签的业务上下文，
 * off 时交给 {@link ResolveSecurityContextSource}。</p>
 */
public interface SecurityContextSource {

    /**
     * 取业务上下文。
     *
     * @param userId            用户 ID
     * @param requestedTenantId 请求指定的租户；为空表示用户的默认租户
     * @param session           本请求的事务令牌会话：缓存没命中、要向 user 取时才申请
     * @return 加载结果；用户不存在、已停用、租户被拒时为对应状态
     * @throws FleetSecurityContextUnavailableException 取不到业务上下文（user 不可用等）
     */
    SecurityContextResult load(String userId, String requestedTenantId, TxnTokenSession session);
}
