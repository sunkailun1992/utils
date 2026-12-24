package com.kellen.security.http;

/**
 * HTTP 身份判定的原因（指标 {@code reason} 标签取小写）。
 */
public enum HttpAccessReason {

    /** 放行。 */
    ALLOWED,

    /** 没出示客户端证书（或读不到）。 */
    NO_IDENTITY,

    /** 证书身份不在本信任域。 */
    FOREIGN_TRUST_DOMAIN,

    /** 调用方不在这条路由的白名单里。 */
    CALLER_NOT_ALLOWED,

    /**
     * 只用于服务端一侧的放行：没出示客户端证书，但策略开了 {@code anonymous-probes}，且请求是 GET 存活或就绪探针
     * （Kubernetes 的 kubelet 探针不带客户端证书）。
     */
    ANONYMOUS_PROBE,

    /** 只用于调用方一侧：出站请求的对端身份不是目标服务，请求没有发出。 */
    SERVER_MISMATCH,

    /**
     * 只用于调用方一侧：TLS 模式下负载均衡选中的实例没有声明 TLS（注册中心没有 secure 元数据，重建的地址是 http），
     * 不退回明文，请求没有发出。走不走 TLS 由调用方自己的模式决定，不由注册中心的自报信息决定。
     */
    INSECURE_INSTANCE
}
