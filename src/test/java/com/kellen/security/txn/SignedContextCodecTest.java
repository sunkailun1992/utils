package com.kellen.security.txn;

import com.kellen.security.SecurityUser;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.txn.test.TestTxnTokens;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 签名的业务上下文（计划取舍 8）：user 用同一把 Transit 钥签，{@code typ} 为 {@code fleet-ctx+jwt}、寿命 5 分钟；
 * 签名、类型、签发方、受众、有效期、用户都对才还原，租户只在调用方要求时核对。与事务令牌靠显式类型区分，互不接受（RFC 8725 §3.11）。
 */
class SignedContextCodecTest {

    private static final Instant NOW = Instant.parse("2026-12-07T08:00:00Z");

    private final MutableClock clock = new MutableClock(NOW);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final SignedContextCodec codec = new SignedContextCodec(tokens.jwkSource(), "github-dev", clock);

    private final SecurityUser user = SecurityUser.builder().userId("u1").username("alice").tenantId("t1").deptId("d1")
            .dataScope("DEPT_AND_CHILD").dataScopeDeptIds(List.of("d1", "d2")).authorities(List.of("user:read", "ROLE_admin"))
            .enabled(true).tenantIds(List.of("t1", "t2")).idpSubject("kc-1").build();

    @Test
    void roundTripsTheSecurityUser() {
        Optional<SecurityUser> decoded = codec.decode(encode(user), "u1", "t1");

        assertThat(decoded).isPresent();
        assertThat(decoded.get()).usingRecursiveComparison().isEqualTo(user);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aTamperedPayloadIsRejected() throws Exception {
        String[] parts = encode(user).split("\\.");

        char[] payload = parts[1].toCharArray();
        payload[12] = payload[12] == 'A' ? 'B' : 'A';
        assertThat(codec.decode(parts[0] + "." + new String(payload) + "." + parts[2], "u1", "t1")).as("改一个字符").isEmpty();

        Map<String, Object> claims = JSONObjectUtils.parse(new Base64URL(parts[1]).decodeToString());
        ((Map<String, Object>) claims.get("ctx")).put("authorities", List.of("ROLE_super_admin"));
        String forged = parts[0] + "." + Base64URL.encode(JSONObjectUtils.toJSONString(claims)) + "." + parts[2];
        assertThat(codec.decode(forged, "u1", "t1")).as("换权限后照旧带原签名").isEmpty();
    }

    @Test
    void aTxnTokenIsNotAcceptedAsAContextAndViceVersa() {
        assertThat(codec.decode(tokens.mint(c -> {
        }), "u1", "t1")).isEmpty();

        TxnTokenVerifier verifier = new TxnTokenVerifier(tokens.jwkSource(), "github-dev", clock);
        assertThatThrownBy(() -> verifier.verify(encode(user))).isInstanceOf(TxnTokenRejectedException.class)
                .extracting("reason").isEqualTo("bad_type");
    }

    @Test
    void anotherUsersContextIsRejected() {
        assertThat(codec.decode(encode(user), "u2", null)).isEmpty();
    }

    @Test
    void tenantIsCheckedOnlyWhenRequested() {
        String jws = encode(user);

        assertThat(codec.decode(jws, "u1", "t2")).isEmpty();
        assertThat(codec.decode(jws, "u1", null)).isPresent();
    }

    @Test
    void anExpiredContextIsRejected() {
        String jws = encode(user);

        clock.advance(Duration.ofMinutes(5).plusSeconds(60));
        assertThat(codec.decode(jws, "u1", "t1")).as("到期加 60 秒偏差的那一刻仍有效").isPresent();
        clock.advance(Duration.ofSeconds(1));
        assertThat(codec.decode(jws, "u1", "t1")).isEmpty();
    }

    /**
     * 缓存用：核对通过时一并给出可用到的最后一刻（到期加 60 秒偏差），之后按同一个时钟判断还能不能用。
     */
    @Test
    void verifyGivesTheLastUsableMoment() {
        SignedContextCodec.Verified verified = codec.verify(encode(user), "u1", "t1").orElseThrow();

        assertThat(verified.user()).usingRecursiveComparison().isEqualTo(user);
        assertThat(verified.usableUntil()).isEqualTo(NOW.plus(Duration.ofMinutes(5)).plusSeconds(60));
        clock.advance(Duration.ofMinutes(5).plusSeconds(60));
        assertThat(codec.usable(verified)).as("到期加 60 秒偏差的那一刻仍可用").isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(codec.usable(verified)).isFalse();
        assertThat(codec.verify(encode(user), "u2", null)).as("核对规则与 decode 相同").isEmpty();
    }

    @Test
    void anotherTrustDomainsContextIsRejected() {
        SignedContextCodec other = new SignedContextCodec(tokens.jwkSource(), "other-td", clock);

        assertThat(other.decode(encode(user), "u1", "t1")).as("签发方与受众都按信任域核对").isEmpty();
    }

    @Test
    void aContextWithAnUnknownKeyIsRejected() {
        String jws = codec.encode(user, clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v9", tokens.signer());

        assertThat(codec.decode(jws, "u1", "t1")).isEmpty();
    }

    private String encode(SecurityUser value) {
        return codec.encode(value, clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v1", tokens.signer());
    }
}
