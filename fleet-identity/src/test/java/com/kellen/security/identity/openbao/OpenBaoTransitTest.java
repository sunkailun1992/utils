package com.kellen.security.identity.openbao;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.vault.client.VaultResponses;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Transit 签名客户端（计划取舍 2）：走通用写接口，请求带 {@code marshaling_algorithm=jws} 与显式的 {@code key_version}；
 * 返回的 {@code vault:v<N>:} 前缀去掉后就是 JWS 第三段，版本与长度不对都当作不可用。
 */
class OpenBaoTransitTest {

    private final VaultOperations ops = mock(VaultOperations.class);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final OpenBaoTransit transit = new OpenBaoTransit(() -> ops, "transit", registry);

    @Test
    void signSendsJwsMarshalingSha256AndTheExplicitVersion() {
        when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(new byte[64]), 3));

        transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII));

        verify(ops).write("transit/sign/fleet-txn-token", Map.of("input", "aC5w", "hash_algorithm", "sha2-256",
                "marshaling_algorithm", "jws", "key_version", 3));
    }

    @Test
    void stripsTheVaultPrefixAndReturnsTheRawSignature() {
        byte[] raw = new byte[64];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 7 + 1);
        }
        when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(raw), 3));

        assertThat(transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII))).isEqualTo(raw);
    }

    @Test
    void aSignatureFromAnotherVersionIsRejected() {
        when(ops.write(anyString(), any())).thenReturn(signature("vault:v4:" + b64url(new byte[64]), 3));
        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII)))
                .isInstanceOf(TransitUnavailableException.class);

        when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(new byte[64]), 4));
        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII)))
                .isInstanceOf(TransitUnavailableException.class);
    }

    @Test
    void aSignatureThatIsNot64BytesIsRejected() {
        for (int length : new int[]{63, 65}) {
            when(ops.write(anyString(), any())).thenReturn(signature("vault:v3:" + b64url(new byte[length]), 3));
            assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 3, "h.p".getBytes(US_ASCII)))
                    .isInstanceOf(TransitUnavailableException.class);
        }
    }

    @Test
    void readKeyParsesEveryVersionsPublicKeyAndCreationTime() throws Exception {
        ECPublicKey first = newPublicKey();
        ECPublicKey second = newPublicKey();
        Map<String, Object> keys = new HashMap<>();
        keys.put("1", Map.of("creation_time", "2026-12-07T08:00:00.123456789Z", "name", "P-256", "public_key", pem(first)));
        keys.put("2", Map.of("creation_time", "2026-12-14T16:00:00+08:00", "name", "P-256", "public_key", pem(second)));
        VaultResponse response = new VaultResponse();
        response.setData(Map.of("name", "fleet-txn-token", "type", "ecdsa-p256", "latest_version", 2, "keys", keys));
        when(ops.read("transit/keys/fleet-txn-token")).thenReturn(response);

        TransitKey key = transit.readKey("fleet-txn-token");

        assertThat(key.name()).isEqualTo("fleet-txn-token");
        assertThat(key.latestVersion()).isEqualTo(2);
        assertThat(key.versions()).containsOnlyKeys(1, 2);
        assertThat(key.versions().get(1).publicKey()).isEqualTo(first);
        assertThat(key.versions().get(1).createdAt()).isEqualTo(Instant.parse("2026-12-07T08:00:00.123456789Z"));
        assertThat(key.versions().get(2).publicKey()).isEqualTo(second);
        assertThat(key.versions().get(2).createdAt()).isEqualTo(Instant.parse("2026-12-14T08:00:00Z"));
        assertThat(key.versions().get(2).version()).isEqualTo(2);
    }

    @Test
    void failuresAreTimedAndCounted() {
        when(ops.write(anyString(), any())).thenThrow(new ResourceAccessException("connect timed out"));

        assertThatThrownBy(() -> transit.signJws("fleet-txn-token", 1, "h.p".getBytes(US_ASCII)))
                .isInstanceOf(TransitUnavailableException.class);

        assertThat(registry.get("fleet.identity.transit.sign").tag("result", "failure").timer().count()).isEqualTo(1);
        assertThat(registry.find("fleet.identity.transit.sign").tag("result", "success").timer()).isNull();
    }

    /** 非 2xx（例如策略不许签别的钥时的 403）也归为不可用，说明里带状态码，便于排查。 */
    @Test
    void aNon2xxResponseIsUnavailableWithItsStatus() {
        // 真实的 VaultTemplate 把非 2xx 包成 VaultException，原始的 HTTP 异常在 cause 里
        when(ops.read(anyString())).thenThrow(VaultResponses.buildException(HttpClientErrorException.create(HttpStatus.FORBIDDEN,
                "Forbidden", HttpHeaders.EMPTY, "{\"errors\":[\"permission denied\"]}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8), "transit/keys/other-key"));

        assertThatThrownBy(() -> transit.readKey("other-key"))
                .isInstanceOf(TransitUnavailableException.class).hasMessageContaining("403");
    }

    private static VaultResponse signature(String signature, int keyVersion) {
        VaultResponse response = new VaultResponse();
        response.setData(Map.of("signature", signature, "key_version", keyVersion));
        return response;
    }

    private static String b64url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ECPublicKey newPublicKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        return (ECPublicKey) pair.getPublic();
    }

    private static String pem(ECPublicKey key) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(US_ASCII)).encodeToString(key.getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
    }
}
