package com.kellen.security.rpc;

/**
 * 服务间调用的安全模式（设计第一期第 6 节）。
 *
 * <ul>
 *   <li>{@link #OFF}：明文，行为同升级前。</li>
 *   <li>{@link #PERMISSIVE}：提供方 TLS 与明文都收，身份与白名单只记录“本该拒绝”；消费方走 TLS 并核对服务端身份。</li>
 *   <li>{@link #STRICT}：只收 TLS 且要客户端证书，没有身份或不在白名单就拒绝。</li>
 * </ul>
 */
public enum RpcSecurityMode {

    OFF,

    PERMISSIVE,

    STRICT;

    /**
     * 运行中真正生效的模式。{@code off} 与非 {@code off} 之间要重启：启动时是 {@code off} 就一直是 {@code off}；
     * 启动时不是 {@code off}、运行中改成 {@code off}，按 {@code permissive} 处理（不退回明文）。
     *
     * @param startup 启动时的模式
     * @param live    当前配置里的模式
     * @return 生效的模式
     */
    public static RpcSecurityMode effective(RpcSecurityMode startup, RpcSecurityMode live) {
        if (startup == OFF) {
            return OFF;
        }
        return live == OFF ? PERMISSIVE : live;
    }
}
