package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.rpc.RpcSecurityMode;

/**
 * 测试用：在别的包里记下或清掉本 JVM 的启动模式（转发到 {@link FleetRpcSecurityEnvironmentPostProcessor} 的包内钩子），并同步到
 * 身份核心共用的 {@link SecurityStartupModes}（生产里由环境后处理器锁定模式时记下；不经 Spring Boot 启动的测试在这里补上）。
 */
public final class JvmStartupModes {

    private JvmStartupModes() {
    }

    public static void record(RpcSecurityMode mode) {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(mode);
        SecurityStartupModes.record("rpc", SecurityMode.valueOf(mode.name()));
    }

    public static void reset() {
        FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        SecurityStartupModes.resetForTests();
    }
}
