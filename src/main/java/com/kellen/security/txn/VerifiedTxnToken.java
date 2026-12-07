package com.kellen.security.txn;

import com.kellen.security.identity.SpiffeId;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 通过验证的事务令牌。
 *
 * @param txn                事务 ID
 * @param userId             用户 ID（{@code sub}）
 * @param tenantId           租户 ID（{@code tctx.tenant_id}）
 * @param idpSubject         Keycloak 用户 ID（{@code tctx.idp_sub}），可为空
 * @param scopes             范围
 * @param requestingWorkload 发起换取的服务（{@code req_wl}）
 * @param expiresAt          到期时刻（{@code exp}）
 * @param compact            令牌原文，向下游转发用；{@link #toString()} 不带它
 */
public record VerifiedTxnToken(String txn, String userId, String tenantId, String idpSubject, Set<String> scopes,
                               SpiffeId requestingWorkload, Instant expiresAt, String compact) {

    /**
     * 范围按原顺序存一份不可改的副本。
     */
    public VerifiedTxnToken {
        scopes = Collections.unmodifiableSet(new LinkedHashSet<>(scopes));
    }

    /**
     * @return 只带事务 ID，不带令牌原文（令牌在有效期内可以冒用）
     */
    @Override
    public String toString() {
        return "VerifiedTxnToken[txn=" + txn + "]";
    }
}
