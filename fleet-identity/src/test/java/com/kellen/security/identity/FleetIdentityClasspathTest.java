package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 身份核心不依赖 Dubbo 与 Servlet：本模块的测试类路径上没有它们，网关（WebFlux）引入本模块也不会变成 Servlet 应用。
 */
class FleetIdentityClasspathTest {

    @Test
    void moduleRunsWithoutDubboOrServletOnTheClasspath() {
        assertThatThrownBy(() -> Class.forName("org.apache.dubbo.rpc.model.FrameworkModel"))
                .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("jakarta.servlet.Filter")).isInstanceOf(ClassNotFoundException.class);
    }
}
