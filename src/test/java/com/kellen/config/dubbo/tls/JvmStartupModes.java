package com.kellen.config.dubbo.tls;

import com.kellen.security.rpc.RpcSecurityMode;

/**
 * 测试用：在别的包里记下或清掉本 JVM 的启动模式（转发到 {@link FleetRpcSecurityEnvironmentPostProcessor} 的包内钩子）。
 */
public final class JvmStartupModes {

    private JvmStartupModes() {
    }

    public static void record(RpcSecurityMode mode) {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(mode);
    }

    public static void reset() {
        FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
    }
}
