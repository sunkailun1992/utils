package com.kellen.security.rpc;

import java.util.Map;

/**
 * 策略表里标了 {@code user-context: required} 的接口的用户上下文规则（设计第三期“策略表”）。
 *
 * @param scope             调用要带的事务令牌范围：{@code fleet.rpc} 或 {@code fleet.context}
 * @param methodAuthorities 方法名到用户必须有的权限码；没列的方法只要有效的事务令牌
 */
public record UserContextRule(String scope, Map<String, String> methodAuthorities) {

    /**
     * 方法表存一份不可改的副本。
     */
    public UserContextRule {
        methodAuthorities = Map.copyOf(methodAuthorities);
    }
}
