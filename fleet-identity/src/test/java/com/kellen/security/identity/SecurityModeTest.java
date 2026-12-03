package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import static com.kellen.security.identity.SecurityMode.OFF;
import static com.kellen.security.identity.SecurityMode.PERMISSIVE;
import static com.kellen.security.identity.SecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 链路模式：空值为 off、不分大小写；运行中生效的模式与第一期 RPC 一致（启动 off 一直 off，启动非 off 时改成 off 按 permissive）。
 */
class SecurityModeTest {

    @Test
    void blankMeansOffAndCaseIsIgnored() {
        assertThat(SecurityMode.parse(null)).isEqualTo(OFF);
        assertThat(SecurityMode.parse("  ")).isEqualTo(OFF);
        assertThat(SecurityMode.parse("Strict")).isEqualTo(STRICT);
        assertThat(SecurityMode.parse(" permissive ")).isEqualTo(PERMISSIVE);
    }

    @Test
    void unknownValueIsRejected() {
        assertThatThrownBy(() -> SecurityMode.parse("stirct")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void effectiveModeFollowsTheStartupLock() {
        assertThat(SecurityMode.effective(OFF, STRICT)).isEqualTo(OFF);
        assertThat(SecurityMode.effective(STRICT, PERMISSIVE)).isEqualTo(PERMISSIVE);
        assertThat(SecurityMode.effective(PERMISSIVE, STRICT)).isEqualTo(STRICT);
        assertThat(SecurityMode.effective(STRICT, OFF)).isEqualTo(PERMISSIVE);
    }
}
