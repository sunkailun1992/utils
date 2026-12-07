package com.kellen.security.identity.openbao;

import com.kellen.security.identity.MutableClock;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.util.Base64URL;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 测试夹具 {@link FakeTransit} 随 test-fixtures 发布给 user 的测试用：它的签名要与真实 Transit 一样是 Nimbus 能验的 64 字节 R‖S，
 * 版本的创建时间取给定时钟，{@code failNextSign} 只影响一次。
 */
class FakeTransitTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-07T08:00:00Z"));

    private final FakeTransit transit = new FakeTransit(clock);

    @Test
    void signaturesAreRawEs256ThatNimbusVerifiesWithThatVersionsKey() throws Exception {
        byte[] input = "e30.e30".getBytes(US_ASCII);

        byte[] signature = transit.signJws("fleet-txn-token", 1, input);

        assertThat(signature).hasSize(64);
        assertThat(new ECDSAVerifier(transit.readKey("fleet-txn-token").versions().get(1).publicKey())
                .verify(new JWSHeader(JWSAlgorithm.ES256), input, Base64URL.encode(signature))).isTrue();
    }

    @Test
    void rotateAddsAVersionCreatedAtTheClocksTime() {
        clock.advance(Duration.ofDays(7));

        assertThat(transit.rotate()).isEqualTo(2);

        TransitKey key = transit.readKey("fleet-txn-token");
        assertThat(key.latestVersion()).isEqualTo(2);
        assertThat(key.versions().get(1).createdAt()).isEqualTo(Instant.parse("2026-12-07T08:00:00Z"));
        assertThat(key.versions().get(2).createdAt()).isEqualTo(Instant.parse("2026-12-14T08:00:00Z"));
        assertThat(key.versions().get(2).publicKey()).isNotEqualTo(key.versions().get(1).publicKey());
    }

    @Test
    void failNextSignFailsExactlyOnce() {
        transit.failNextSign();

        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 1, new byte[]{1}))
                .isInstanceOf(TransitUnavailableException.class);
        assertThat(transit.signJws("fleet-txn-token", 1, new byte[]{1})).hasSize(64);
    }

    @Test
    void anUnknownVersionIsUnavailable() {
        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 2, new byte[]{1}))
                .isInstanceOf(TransitUnavailableException.class);
    }
}
