package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;

/**
 * 消费方对服务端身份的期望，来自策略表，不取注册中心里对方自己登记的应用名。
 */
public sealed interface ServerExpectation {

    /**
     * 期望恰好是这个身份（策略表里接口的 {@code provider}）。
     *
     * @param id 身份
     */
    record Exact(SpiffeId id) implements ServerExpectation {
    }

    /**
     * 信任域内任何已认证的服务都可以（Dubbo 框架自带接口；宽松模式下表里没有的接口）。
     *
     * @param trustDomain 信任域
     */
    record AnyInTrustDomain(String trustDomain) implements ServerExpectation {
    }

    /**
     * 接口不在策略表里。
     *
     * @param interfaceName 接口全名
     */
    record NotInPolicy(String interfaceName) implements ServerExpectation {
    }
}
