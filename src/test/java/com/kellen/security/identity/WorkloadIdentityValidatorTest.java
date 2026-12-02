package com.kellen.security.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.BUNDLE_FINGERPRINT_MISMATCH;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.EXPIRED;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.IDENTITY_MISMATCH;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.INSECURE_PERMISSIONS;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.KEY_MISMATCH;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.MISSING;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.NOT_YET_VALID;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.UNTRUSTED_CHAIN;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.URI_SAN_COUNT;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 启动与每次换证书时的校验（设计第一期第 2 节）：每种不符各给一个原因，便于启动失败时说明。
 */
class WorkloadIdentityValidatorTest {

    private static final Instant NOW = Instant.parse("2026-12-02T00:00:00Z");

    private final TestPki pki = TestPki.create("github-dev");

    private final WorkloadIdentityValidator validator = new WorkloadIdentityValidator();

    @Test
    void acceptsAValidIdentity() {
        assertThatCode(() -> validator.validate(identity(pki.issue("user", NOW.minusSeconds(60), NOW.plusSeconds(3600))),
                id("user"), NOW)).doesNotThrowAnyException();
    }

    @Test
    void privateKeyFromAnotherPairIsKeyMismatch() {
        TestPki.IssuedIdentity issued = pki.issue("user", NOW.minusSeconds(60), NOW.plusSeconds(3600));
        WorkloadIdentity identity = new WorkloadIdentity(id("user"), issued.chain(),
                pki.issue("user", NOW.minusSeconds(60), NOW.plusSeconds(3600)).privateKey(), List.of(pki.root()));
        assertReason(() -> validator.validate(identity, id("user"), NOW), KEY_MISMATCH);
    }

    @Test
    void anotherRootIsUntrustedChain() {
        TestPki.IssuedIdentity issued = pki.otherRoot().issue("user", NOW.minusSeconds(60), NOW.plusSeconds(3600));
        WorkloadIdentity identity = new WorkloadIdentity(id("user"), issued.chain(), issued.privateKey(), List.of(pki.root()));
        assertReason(() -> validator.validate(identity, id("user"), NOW), UNTRUSTED_CHAIN);
    }

    @Test
    void validityWindowIsChecked() {
        WorkloadIdentity identity = identity(pki.issue("user", NOW.minusSeconds(3600), NOW.minusSeconds(1)));
        assertReason(() -> validator.validate(identity, id("user"), NOW), EXPIRED);
        WorkloadIdentity future = identity(pki.issue("user", NOW.plusSeconds(60), NOW.plusSeconds(3600)));
        assertReason(() -> validator.validate(future, id("user"), NOW), NOT_YET_VALID);
    }

    @Test
    void needsExactlyOneUriSanThatEqualsTheExpectedIdentity() {
        TestPki.IssuedIdentity two = pki.issueWithNames("user", List.of("spiffe://github-dev/user", "spiffe://github-dev/rag"),
                List.of("user.github-dev.internal"), NOW.minusSeconds(60), NOW.plusSeconds(3600));
        assertReason(() -> validator.validate(identity(two), id("user"), NOW), URI_SAN_COUNT);
        WorkloadIdentity user = identity(pki.issue("user", NOW.minusSeconds(60), NOW.plusSeconds(3600)));
        assertReason(() -> validator.validate(user, id("rag"), NOW), IDENTITY_MISMATCH);
    }

    /** 本服务的目录还没建（没登记过）：报“缺失”而不是读权限时的 IO 异常，启动失败分析才能给出做法。 */
    @Test
    void missingServiceDirectoryIsMissing(@TempDir Path root) {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        pki.writeBundle(store.bundleFile());

        assertReason(() -> validator.validatePermissions(store), MISSING);
    }

    @Test
    void filesAndDirectoriesMustBePrivate(@TempDir Path root) throws Exception {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        pki.writeBundle(store.bundleFile());
        store.store(identity(pki.issue("user", Duration.ofHours(24))));
        assertThatCode(() -> validator.validatePermissions(store)).doesNotThrowAnyException();

        Files.setPosixFilePermissions(store.certificateFile().getParent(), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertReason(() -> validator.validatePermissions(store), INSECURE_PERMISSIONS);
        Files.setPosixFilePermissions(store.certificateFile().getParent(), PosixFilePermissions.fromString("rwx------"));

        Files.writeString(store.appRoleFile(), "{\"role_id\":\"r\",\"secret_id\":\"s\"}");
        Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-r--r--"));
        assertReason(() -> validator.validatePermissions(store), INSECURE_PERMISSIONS);
    }

    @Test
    void bundleMustMatchTheConfiguredFingerprint() throws Exception {
        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pki.root().getEncoded()));
        assertThatCode(() -> validator.validateBundle(List.of(pki.root()), fingerprint)).doesNotThrowAnyException();
        assertThatCode(() -> validator.validateBundle(List.of(pki.root()), fingerprint.toUpperCase()))
                .doesNotThrowAnyException();
        assertReason(() -> validator.validateBundle(List.of(pki.otherRoot().root()), fingerprint), BUNDLE_FINGERPRINT_MISMATCH);
        assertReason(() -> validator.validateBundle(List.of(pki.root(), pki.otherRoot().root()), fingerprint),
                BUNDLE_FINGERPRINT_MISMATCH);
    }

    private WorkloadIdentity identity(TestPki.IssuedIdentity issued) {
        return new WorkloadIdentity(id("user"), issued.chain(), issued.privateKey(), List.of(pki.root()));
    }

    private static void assertReason(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
                                     InvalidWorkloadIdentityException.Reason reason) {
        assertThatThrownBy(call).isInstanceOf(InvalidWorkloadIdentityException.class).extracting("reason").isEqualTo(reason);
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }
}
