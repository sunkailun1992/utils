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
