package com.kellen.resilience;

/**
 * 熔断与并发上限的档位（设计稿“开关与配置”），键 {@code fleet.resilience.mode}，没配置时按 {@link #OFF}。
 *
 * <p>YAML 把没加引号的 {@code off} 读成布尔值 false，绑定时按 {@link #OFF} 认；{@code on} 读成 true，认不出。</p>
 */
public enum ResilienceMode {

    /** 不统计、不拒绝。 */
    OFF,

    /** 统计，不拒绝：熔断达到阈值、并发超出上限时只记日志和指标。 */
    OBSERVE,

    /** 生效：熔断打开时拒绝，并发超出上限时拒绝。 */
    ENFORCE
}
