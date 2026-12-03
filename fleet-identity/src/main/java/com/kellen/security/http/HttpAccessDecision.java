package com.kellen.security.http;

import com.kellen.security.identity.SpiffeId;

import java.util.Optional;

/**
 * 一次 HTTP 身份判定。
 *
 * @param route  路由名：具名路由、{@code management}、{@code default}；调用方一侧为目标服务名
 * @param reason 原因
 * @param peer   TLS 握手验过的对端身份
 */
public record HttpAccessDecision(String route, HttpAccessReason reason, Optional<SpiffeId> peer) {

    /**
     * @return 是否放行
     */
    public boolean allowed() {
        return reason == HttpAccessReason.ALLOWED;
    }
}
