package com.kellen.security.txn;

import com.kellen.traffic.CanaryContext;

import java.util.Objects;

/**
 * 申请一张事务令牌要的参数（设计第三期“调用方”；草案第 11 版第 11.1 节）：外部请求的访问令牌、申请的租户、来源地址、入口方式，以及外部
 * 请求的灰度快照（按它选 user，选不到不回落稳定实例）。
 *
 * @param subjectToken      外部请求的访问令牌（换取的主体令牌）
 * @param requestedTenantId 申请的租户 ID，可为空（不带 {@code request_details}）
 * @param clientIp          外部请求的来源地址，可为空（{@code request_context} 不带 {@code req_ip}）
 * @param transport         外部请求的入口方式，例如 {@code https}
 * @param canary            外部请求的灰度快照，可为空（稳定实例）
 */
public record TxnTokenRequest(String subjectToken, String requestedTenantId, String clientIp, String transport,
                              CanaryContext.Snapshot canary) {

    /**
     * 访问令牌与入口方式必填。
     */
    public TxnTokenRequest {
        Objects.requireNonNull(subjectToken, "subjectToken");
        Objects.requireNonNull(transport, "transport");
    }

    /**
     * @return 只带租户、入口方式与灰度标签；不带访问令牌、灰度授权里的令牌与来源地址
     */
    @Override
    public String toString() {
        String tag = canary == null || canary.grant() == null ? null : canary.grant().tag();
        return "TxnTokenRequest[requestedTenantId=" + requestedTenantId + ", transport=" + transport + ", canary=" + tag + "]";
    }
}
