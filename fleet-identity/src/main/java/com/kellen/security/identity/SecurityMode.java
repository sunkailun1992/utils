package com.kellen.security.identity;

import java.util.Locale;

/**
 * 一条链路（服务间 RPC、内部 HTTP）的安全模式，设计“模式与切换”与第二期模式表。
 *
 * <ul>
 *   <li>{@link #OFF}：明文，行为同升级前，不为这条链路建身份来源。</li>
 *   <li>{@link #PERMISSIVE}：走双向 TLS，调用方身份与白名单只记录“本该拒绝”。</li>
 *   <li>{@link #STRICT}：没有身份或不在白名单就拒绝。</li>
 * </ul>
 */
public enum SecurityMode {

    OFF,

    PERMISSIVE,

    STRICT;

    /**
     * 解析配置值：空值为 off，其余不分大小写、去掉首尾空白。
     *
     * @param value 配置值
     * @return 模式
     * @throws IllegalArgumentException 认不出的值
     */
    public static SecurityMode parse(String value) {
        if (value == null || value.isBlank()) {
            return OFF;
        }
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * 运行中真正生效的模式（同第一期 RPC）：off 与非 off 之间要重启。启动时是 off 就一直是 off；启动时不是 off、运行中改成 off，
     * 按 permissive 处理（不退回明文）。
     *
     * @param startup 本 JVM 的启动模式
     * @param live    当前配置里的模式
     * @return 生效的模式
     */
    public static SecurityMode effective(SecurityMode startup, SecurityMode live) {
        if (startup == OFF) {
            return OFF;
        }
        return live == OFF ? PERMISSIVE : live;
    }
}
