package com.kellen.security.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.MISSING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 身份文件放在 {@code <私有目录>/<信任域>/<服务名>/}：目录 0700、文件 0600；换证书时先私钥后证书，各自原子改名，
 * 同一进程里读到的私钥与证书总是一对。
 */
class IdentityFileStoreTest {

    private final TestPki pki = TestPki.create("github-dev");

    @Test
    void storesAndLoadsWithPrivatePermissions(@TempDir Path root) {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        WorkloadIdentity identity = identity(pki.issue("user", Duration.ofHours(24)));
        pki.writeBundle(store.bundleFile());

        store.store(identity);

        WorkloadIdentity loaded = store.load(id("user"));
        assertThat(loaded.id()).isEqualTo(id("user"));
        assertThat(loaded.chainPem()).isEqualTo(identity.chainPem());
        assertThat(loaded.privateKeyPem()).isEqualTo(identity.privateKeyPem());
        assertThat(loaded.trustBundlePem()).isEqualTo(identity.trustBundlePem());
        assertThat(permissions(store.privateKeyFile())).isEqualTo("rw-------");
        assertThat(permissions(store.certificateFile())).isEqualTo("rw-------");
        assertThat(permissions(store.certificateFile().getParent())).isEqualTo("rwx------");
        assertThat(permissions(store.bundleFile().getParent())).isEqualTo("rwx------");
    }

    @Test
    void replacementIsAtomicAndLeavesNoTemporaryFiles(@TempDir Path root) throws Exception {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        pki.writeBundle(store.bundleFile());
        store.store(identity(pki.issue("user", Duration.ofHours(24))));
        List<WorkloadIdentity> replacements = Stream.generate(() -> identity(pki.issue("user", Duration.ofHours(24))))
                .limit(40).toList();
        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicInteger mismatchedReads = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();

        Thread reader = new Thread(() -> {
            while (writing.get()) {
                WorkloadIdentity read = store.load(id("user"));
                reads.incrementAndGet();
                if (!Arrays.equals(read.chain().get(0).getPublicKey().getEncoded(), publicKeyOf(read))) {
                    mismatchedReads.incrementAndGet();
                }
            }
        });
        reader.start();
        replacements.forEach(store::store);
        writing.set(false);
        reader.join();

        assertThat(reads.get()).isPositive();
        assertThat(mismatchedReads.get()).isZero();
        try (Stream<Path> files = Files.list(store.certificateFile().getParent())) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("cert.pem", "key.pem");
        }
    }

    /**
     * 掉电后磁盘上要么是旧的一对、要么已是新文件：每个文件先写临时文件并刷盘，再原子改名，改名后刷所在目录，让改名本身落盘
     * （Lucene {@code IOUtils.fsync}、Kafka {@code Utils.atomicMoveWithFallback} 的做法）。
     */
    @Test
    void eachFileIsFlushedBeforeItsRenameAndTheDirectoryAfterIt(@TempDir Path root) throws Exception {
        List<String> flushes = new ArrayList<>();
        AtomicReference<WorkloadIdentity> next = new AtomicReference<>();
        IdentityFileStore[] self = new IdentityFileStore[1];
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user", (path, directory) -> {
            WorkloadIdentity incoming = next.get();
            if (incoming == null) {
                return;
            }
            String key = Arrays.equals(Files.readAllBytes(self[0].privateKeyFile()), incoming.privateKeyPem()) ? "new" : "old";
            String cert = Arrays.equals(Files.readAllBytes(self[0].certificateFile()), incoming.chainPem()) ? "new" : "old";
            String what = directory ? "dir " + root.relativize(path) : "file " + path.getFileName().toString().replaceAll("pem\\d+\\.tmp$", "pem*.tmp");
            flushes.add(what + " key=" + key + " cert=" + cert);
        });
        self[0] = store;
        pki.writeBundle(store.bundleFile());
        store.store(identity(pki.issue("user", Duration.ofHours(24))));
        WorkloadIdentity replacement = identity(pki.issue("user", Duration.ofHours(24)));
        next.set(replacement);

        store.store(replacement);

        assertThat(flushes).containsExactly(
                "file .key.pem*.tmp key=old cert=old",
                "dir github-dev/user key=new cert=old",
                "file .cert.pem*.tmp key=new cert=old",
                "dir github-dev/user key=new cert=new");
    }

    @Test
    void missingFilesAreReported(@TempDir Path root) {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        assertThatThrownBy(() -> store.load(id("user"))).isInstanceOf(InvalidWorkloadIdentityException.class)
                .extracting("reason").isEqualTo(MISSING);
    }

    @Test
    void readsTheAppRoleCredentialWithoutPrintingTheSecret(@TempDir Path root) throws Exception {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");
        assertThat(store.loadAppRole()).isEmpty();
        Files.createDirectories(store.appRoleFile().getParent());
        Files.writeString(store.appRoleFile(), "{\"role_id\":\"r-1\",\"secret_id\":\"s-1\"}", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(store.appRoleFile(), PosixFilePermissions.fromString("rw-------"));

        assertThat(store.loadAppRole()).hasValueSatisfying(credential -> {
            assertThat(credential.roleId()).isEqualTo("r-1");
            assertThat(credential.secretId()).isEqualTo("s-1");
            assertThat(credential.toString()).doesNotContain("s-1");
        });
    }

    /** Kubernetes 里信任包由 ConfigMap 挂在私有目录之外：读它，证书与私钥仍在私有目录。 */
    @Test
    void anExternalBundleFileReplacesTheOneInThePrivateDirectory(@TempDir Path root, @TempDir Path mounted) {
        Path bundle = mounted.resolve("bundle.pem");
        pki.writeBundle(bundle);
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user", bundle);
        WorkloadIdentity identity = identity(pki.issue("user", Duration.ofHours(24)));

        store.store(identity);

        assertThat(store.bundleFile()).isEqualTo(bundle);
        assertThat(store.loadBundle()).containsExactly(pki.root());
        assertThat(store.load(id("user")).trustBundlePem()).isEqualTo(identity.trustBundlePem());
        assertThat(store.certificateFile()).isEqualTo(root.resolve("github-dev/user/cert.pem"));
        assertThat(Files.exists(root.resolve("github-dev/bundle.pem"))).isFalse();
    }

    @Test
    void noExternalBundleFileKeepsTheOneInThePrivateDirectory(@TempDir Path root) {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user", (Path) null);

        assertThat(store.bundleFile()).isEqualTo(root.resolve("github-dev/bundle.pem"));
    }

    /** Kubernetes 里私有目录是 Pod 新建的内存盘，启动时还没有信任域与服务两层：建成 0700，已有的不动。 */
    @Test
    void createsThePrivateDirectoriesWhenAsked(@TempDir Path root) throws Exception {
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");

        store.createPrivateDirectories();
        store.createPrivateDirectories();

        assertThat(permissions(root.resolve("github-dev"))).isEqualTo("rwx------");
        assertThat(permissions(root.resolve("github-dev/user"))).isEqualTo("rwx------");
    }

    @Test
    void creatingThePrivateDirectoriesLeavesAnExistingLooseOneForTheValidatorToRefuse(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("github-dev"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));
        IdentityFileStore store = new IdentityFileStore(root, "github-dev", "user");

        store.createPrivateDirectories();

        assertThat(permissions(root.resolve("github-dev"))).isEqualTo("rwxr-xr-x");
        assertThat(permissions(root.resolve("github-dev/user"))).isEqualTo("rwx------");
    }

    @Test
    void identityToStringDoesNotPrintThePrivateKey() {
        WorkloadIdentity identity = identity(pki.issue("user", Duration.ofHours(24)));
        assertThat(identity.toString()).contains("spiffe://github-dev/user")
                .doesNotContain(new String(identity.privateKeyPem(), StandardCharsets.US_ASCII).lines().skip(1).findFirst().orElseThrow());
    }

    private WorkloadIdentity identity(TestPki.IssuedIdentity issued) {
        return new WorkloadIdentity(id("user"), issued.chain(), issued.privateKey(), List.of(pki.root()));
    }

    private static byte[] publicKeyOf(WorkloadIdentity identity) {
        try {
            java.security.interfaces.ECPrivateKey key = (java.security.interfaces.ECPrivateKey) identity.privateKey();
            java.security.Signature signer = java.security.Signature.getInstance("SHA256withECDSA");
            signer.initSign(key);
            signer.update(new byte[]{1, 2, 3});
            byte[] signature = signer.sign();
            java.security.Signature verifier = java.security.Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(identity.chain().get(0).getPublicKey());
            verifier.update(new byte[]{1, 2, 3});
            return verifier.verify(signature) ? identity.chain().get(0).getPublicKey().getEncoded() : new byte[0];
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String permissions(Path path) {
        try {
            return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }
}
