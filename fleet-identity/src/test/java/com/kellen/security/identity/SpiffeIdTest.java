package com.kellen.security.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SPIFFE 身份的解析与校验照 SPIFFE ID 标准；证书里的身份只认恰好一个 URI SAN（X.509-SVID 标准）。
 */
class SpiffeIdTest {

    @Test
    void parsesServiceIdentity() {
        assertThat(SpiffeId.parse("spiffe://github-dev/user")).isEqualTo(new SpiffeId("github-dev", "/user"));
        assertThat(SpiffeId.forService("github-dev", "ai-memory").toString()).isEqualTo("spiffe://github-dev/ai-memory");
        assertThat(SpiffeId.parse("spiffe://github-dev/ai-memory").serviceName()).isEqualTo("ai-memory");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://github-dev/user", "spiffe://GitHub-Dev/user", "spiffe://github-dev",
            "spiffe://github-dev/", "spiffe://github-dev/a//b", "spiffe://github-dev/user?x=1",
            "spiffe://github-dev/user#f", "spiffe://u@github-dev/user", "spiffe://github-dev:443/user",
            "spiffe://github-dev/../user", "spiffe://github-dev/us%20er"})
    void rejectsInvalidIds(String value) {
        assertThatThrownBy(() -> SpiffeId.parse(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serviceNameNeedsExactlyOnePathSegment() {
        assertThatThrownBy(() -> SpiffeId.parse("spiffe://github-dev/ns/user").serviceName())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readsExactlyOneUriSanFromCertificate() {
        TestPki pki = TestPki.create("github-dev");
        assertThat(SpiffeId.fromCertificate(pki.issue("user", Duration.ofHours(24)).chain().get(0)))
                .contains(SpiffeId.parse("spiffe://github-dev/user"));
        assertThat(SpiffeId.fromCertificate(pki.issueWithUris("x",
                List.of("spiffe://github-dev/a", "spiffe://github-dev/b")).chain().get(0))).isEmpty();
        assertThat(SpiffeId.fromCertificate(pki.issueWithUris("x", List.of()).chain().get(0))).isEmpty();
        assertThat(SpiffeId.fromCertificate(pki.issueWithUris("x", List.of("https://github-dev/a")).chain().get(0)))
                .isEmpty();
    }
}
