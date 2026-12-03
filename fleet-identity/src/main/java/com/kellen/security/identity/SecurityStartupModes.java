package com.kellen.security.identity;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 本 JVM 各链路的启动模式，按链路名记（{@code "rpc"}、{@code "http"}），由各链路的环境后处理器在第一次运行时记下。
 *
 * <p>每个链路先记先得：Spring Cloud 每次刷新配置都会重跑环境后处理器，那时读到的是刷新后的配置，不能改动已经锁定的启动模式
 * （设计：启动时 off 就一直是 off）。身份来源只看这里：任一链路不是 off 就要建（{@link #anyNotOff()}）。</p>
 */
public final class SecurityStartupModes {

    private static final ConcurrentMap<String, SecurityMode> MODES = new ConcurrentHashMap<>();

    private SecurityStartupModes() {
    }

    /**
     * 记下一条链路的启动模式；这条链路已经记过就不变。
     *
     * @param link 链路名
     * @param mode 启动模式
     */
    public static void record(String link, SecurityMode mode) {
        MODES.putIfAbsent(Objects.requireNonNull(link, "link"), Objects.requireNonNull(mode, "mode"));
    }

    /**
     * @param link 链路名
     * @return 这条链路记下的启动模式；还没记（这条链路的环境后处理器没运行过，例如本 JVM 没有这条链路）为空
     */
    public static Optional<SecurityMode> of(String link) {
        return Optional.ofNullable(MODES.get(link));
    }

    /**
     * @return 是否有链路的启动模式不是 off（要建身份来源）
     */
    public static boolean anyNotOff() {
        return MODES.values().stream().anyMatch(mode -> mode != SecurityMode.OFF);
    }

    /**
     * 测试用：清掉全部记录。
     */
    public static void resetForTests() {
        MODES.clear();
    }
}
