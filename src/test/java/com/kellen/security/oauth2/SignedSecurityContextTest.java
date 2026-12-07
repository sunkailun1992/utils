package com.kellen.security.oauth2;

import com.kellen.utils.json.JsonUtil;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * user 返回的签名业务上下文（计划任务 6）：状态为 {@code OK} 时才带 JWS，打印时不带 JWS。
 */
class SignedSecurityContextTest {

    private static final String JWS = "header.payload.signature";

    @Test
    void okCarriesTheJws() {
        SignedSecurityContext signed = SignedSecurityContext.ok(JWS);

        assertThat(signed.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(signed.getJws()).isEqualTo(JWS);
    }

    @Test
    void okNeedsAJws() {
        assertThatThrownBy(() -> SignedSecurityContext.ok(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> SignedSecurityContext.ok(" ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void otherStatusesCarryNoJws() {
        assertThat(SignedSecurityContext.of(SecurityContextResult.Status.DISABLED).getJws()).isNull();
        assertThat(new SignedSecurityContext(SecurityContextResult.Status.TENANT_DENIED, JWS).getJws()).isNull();
        assertThatThrownBy(() -> SignedSecurityContext.of(SecurityContextResult.Status.OK)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toStringLeavesOutTheJws() {
        assertThat(SignedSecurityContext.ok(JWS).toString()).contains("OK").doesNotContain("payload");
    }

    @Test
    void roundTripsThroughJson() {
        SignedSecurityContext read = JsonUtil.toBean(JsonUtil.toJsonStr(SignedSecurityContext.ok(JWS)), SignedSecurityContext.class);

        assertThat(read.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(read.getJws()).isEqualTo(JWS);
    }
}
