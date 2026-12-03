package com.kellen.security.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本 JVM 各链路的启动模式：每个链路先记先得（配置刷新重跑环境后处理器时不改），任一链路不是 off 就需要身份来源。
 */
class SecurityStartupModesTest {

    @BeforeEach
    @AfterEach
    void reset() {
        SecurityStartupModes.resetForTests();
    }

    @Test
    void eachLinkKeepsTheFirstRecordedMode() {
        SecurityStartupModes.record("http", SecurityMode.OFF);
        SecurityStartupModes.record("http", SecurityMode.STRICT);

        assertThat(SecurityStartupModes.of("http")).contains(SecurityMode.OFF);
        assertThat(SecurityStartupModes.of("rpc")).isEmpty();
    }

    @Test
    void anyLinkNotOffNeedsAnIdentity() {
        assertThat(SecurityStartupModes.anyNotOff()).isFalse();
        SecurityStartupModes.record("rpc", SecurityMode.OFF);
        assertThat(SecurityStartupModes.anyNotOff()).isFalse();
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);
        assertThat(SecurityStartupModes.anyNotOff()).isTrue();
    }
}
