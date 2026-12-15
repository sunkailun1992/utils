package com.kellen.test.containers;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSecretsTest {

    @Test
    void passwordsAreLongAndDistinct() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String password = TestSecrets.password();
            assertThat(password).matches("[A-Za-z0-9]{32}");
            assertThat(seen.add(password)).as("第 %d 个口令重复", i).isTrue();
        }
    }

    @Test
    void tokenDecodesToRequestedBytes() {
        assertThat(Base64.getUrlDecoder().decode(TestSecrets.token(32))).hasSize(32);
        assertThat(Base64.getUrlDecoder().decode(TestSecrets.token(48))).hasSize(48);
        assertThat(TestSecrets.token(32)).isNotEqualTo(TestSecrets.token(32)).doesNotContain("=", "+", "/");
        // 短于 16 字节（128 位）的随机值不算机密，assertAbsent 也会误报。
        assertThatThrownBy(() -> TestSecrets.token(8)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void base64KeyIsStandardBase64WithPadding() {
        String key = TestSecrets.base64Key(32);

        // Nacos 的令牌密钥只认标准字母表（+ /）并按 4 的倍数补等号；base64url 的 - _ 会让它启动失败。
        assertThat(key).hasSize(44).matches("[A-Za-z0-9+/]{43}=");
        assertThat(Base64.getDecoder().decode(key)).hasSize(32);
        assertThat(TestSecrets.base64Key(32)).isNotEqualTo(key);
        assertThatThrownBy(() -> TestSecrets.assertAbsent("token.secret.key=" + key))
                .isInstanceOf(AssertionError.class);
        // 短于 32 字节（256 位）的 HMAC 密钥不合 RFC 7518 第 3.2 节。
        assertThatThrownBy(() -> TestSecrets.base64Key(16)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void namesAreBucketSafe() {
        String name = TestSecrets.name("fleet-it-");

        assertThat(name).startsWith("fleet-it-").matches("^[a-z0-9-]{3,63}$").hasSize("fleet-it-".length() + 12);
        assertThat(name.substring("fleet-it-".length())).matches("[0-9a-f]{12}");
        assertThat(TestSecrets.name("fleet-it-")).isNotEqualTo(name);
    }

    @Test
    void nameRejectsPrefixesThatCannotStartABucketName() {
        assertThatThrownBy(() -> TestSecrets.name("Upper-")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TestSecrets.name("-leading")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TestSecrets.name("a".repeat(52))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void assertAbsentNeverEchoesTheValue() {
        String password = TestSecrets.password();
        String token = TestSecrets.token(24);

        assertThatThrownBy(() -> TestSecrets.assertAbsent("login password=" + password))
                .isInstanceOf(AssertionError.class)
                .satisfies(error -> assertThat(error.getMessage()).doesNotContain(password));
        assertThatThrownBy(() -> TestSecrets.assertAbsent("Authorization: Bearer " + token))
                .isInstanceOf(AssertionError.class)
                .satisfies(error -> assertThat(error.getMessage()).doesNotContain(token));
        // name() 不算机密，不登记。
        TestSecrets.assertAbsent("bucket " + TestSecrets.name("bucket-") + " is ready");
    }
}
