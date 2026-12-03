package com.kellen.security.rpc;

/**
 * 身份判定的结果与原因，用于拒绝日志和指标 {@code fleet.rpc.identity.decisions} 的 {@code reason} 标签（取小写）。
 */
public enum RpcAccessReason {

    /** 放行。 */
    ALLOWED,

    /** 放行：同一进程里的 injvm 调用，不经网络、没有对端证书，调用方就是本服务自己。 */
    LOCAL,

    /** 对端没有经 TLS 握手验过的身份（明文连接，或 TLS 下没出示客户端证书）。 */
    NO_IDENTITY,

    /** 对端身份不在本信任域。 */
    FOREIGN_TRUST_DOMAIN,

    /** 接口不在策略表里。 */
    INTERFACE_NOT_IN_POLICY,

    /** 调用方不在该接口的白名单里。 */
    CALLER_NOT_ALLOWED,

    /** 消费方要走 TLS，连接却是明文；或引用的远程协议不是 Triple 协议族（只有 {@code tri}、{@code grpc} 在建流前核对服务端证书）。 */
    NO_TLS,

    /**
     * TLS 握手失败（TLS 层报错，如证书不受信任、对端报警、对端回的不是 TLS 数据）。握手没在等待时间内完成、途中连接断开（包括对端是
     * 明文端口、认不出 TLS 就直接关连接）属连接未就绪，不记这一项。
     */
    HANDSHAKE_FAILED,

    /** 服务端身份与期望不符。 */
    SERVER_MISMATCH,

    /** 建流时取不到本次调用的期望身份。 */
    NO_EXPECTATION,

    /** 本 JVM 启动模式不是 off，本服务的身份却还没装好（身份桥缺失）。 */
    IDENTITY_NOT_READY
}
