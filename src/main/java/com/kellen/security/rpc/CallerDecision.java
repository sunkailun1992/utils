package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;

import java.util.Optional;

/**
 * 提供方对调用方的判定。
 *
 * @param allowed 是否放行
 * @param reason  原因
 * @param caller  对端身份，没有时为空
 */
public record CallerDecision(boolean allowed, RpcAccessReason reason, Optional<SpiffeId> caller) {
}
