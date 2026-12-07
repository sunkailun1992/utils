package com.kellen.security.oauth2;

/**
 * 凭事务令牌取签名业务上下文的 Dubbo 契约（设计第三期“业务上下文”），由 user 服务提供，各资源服务器与提供方调用。
 *
 * <p>不带参数：用户与租户都取自这次调用带来的事务令牌（提供方过滤器验过后绑在线程上），调用方改不了。user 用签事务令牌的同一把钥签
 * 结果（{@code typ} 为 {@code fleet-ctx+jwt}，寿命 5 分钟，计划取舍 8）：调用方验过签名才用，也可以把原文缓存给本服务的其他实例。</p>
 *
 * <p>与 {@link SecurityContextRpcService} 一样放在 utils 的安全包：utils 不依赖 rpc-api。</p>
 */
public interface UserContextRpcService {

    /**
     * 事务令牌的用户在令牌所定租户下的业务上下文。
     *
     * @return 签名的业务上下文；用户不存在、已停用或无权访问令牌的租户时返回对应状态，不抛业务异常
     */
    SignedSecurityContext current();
}
