package com.kellen.security.identity;

import com.kellen.security.identity.InvalidWorkloadIdentityException.Reason;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 校验一份服务身份（设计第一期第 2 节“启动时检查”）：恰好一个 URI SAN 且等于本服务身份、私钥与证书是一对、
 * 在有效期内、能链到信任包；另有文件权限与信任包指纹的检查。
 */
public class WorkloadIdentityValidator {

    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------");

    private static final Set<PosixFilePermission> PRIVATE_FILE = PosixFilePermissions.fromString("rw-------");

    private static final byte[] PROBE = "fleet-service-identity".getBytes(StandardCharsets.US_ASCII);

    /**
     * @param identity 身份
     * @param expected 本服务的身份
     * @param now      校验时刻
     * @throws InvalidWorkloadIdentityException 不符时带原因
     */
    public void validate(WorkloadIdentity identity, SpiffeId expected, Instant now) {
        X509Certificate leaf = identity.leaf();
        SpiffeId actual = SpiffeId.fromCertificate(leaf).orElseThrow(() -> new InvalidWorkloadIdentityException(
                Reason.URI_SAN_COUNT, "证书不是恰好一个合法的 SPIFFE URI SAN"));
        if (!actual.equals(expected)) {
            throw new InvalidWorkloadIdentityException(Reason.IDENTITY_MISMATCH,
                    "证书身份是 " + actual + "，本服务是 " + expected);
        }
        if (!isPair(identity.privateKey(), leaf.getPublicKey())) {
            throw new InvalidWorkloadIdentityException(Reason.KEY_MISMATCH, "私钥与证书不是一对：" + expected);
        }
        if (now.isBefore(identity.notBefore())) {
            throw new InvalidWorkloadIdentityException(Reason.NOT_YET_VALID, "证书还没生效，生效时间 " + identity.notBefore());
        }
        if (now.isAfter(identity.notAfter())) {
            throw new InvalidWorkloadIdentityException(Reason.EXPIRED, "证书已于 " + identity.notAfter() + " 过期");
        }
        try {
            PKIXParameters parameters = new PKIXParameters(identity.trustBundle().stream()
                    .map(root -> new TrustAnchor(root, null)).collect(Collectors.toSet()));
            parameters.setRevocationEnabled(false);
            parameters.setDate(Date.from(now));
            CertPathValidator.getInstance("PKIX").validate(
                    CertificateFactory.getInstance("X.509").generateCertPath(identity.chain()), parameters);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new InvalidWorkloadIdentityException(Reason.UNTRUSTED_CHAIN, "证书链不到信任包：" + e.getMessage(), e);
        }
    }

    /**
     * @param store 身份文件
     * @throws InvalidWorkloadIdentityException 目录不是 0700，或证书、私钥、AppRole 凭据不是 0600
     */
    public void validatePermissions(IdentityFileStore store) {
        for (Path directory : store.privateDirectories()) {
            requirePermissions(directory, PRIVATE_DIRECTORY);
        }
        for (Path file : List.of(store.certificateFile(), store.privateKeyFile(), store.appRoleFile())) {
            if (Files.exists(file)) {
                requirePermissions(file, PRIVATE_FILE);
            }
        }
    }

    /**
     * 信任包只能有一张根证书，且它的 SHA-256（DER，十六进制）等于配置值，防止信任包文件被换掉。
     *
     * @param bundle         信任包
     * @param expectedSha256 配置的指纹，大小写不限
     * @throws InvalidWorkloadIdentityException 不符时原因为 {@code BUNDLE_FINGERPRINT_MISMATCH}
     */
    public void validateBundle(List<X509Certificate> bundle, String expectedSha256) {
        if (bundle.size() != 1 || expectedSha256 == null
                || !sha256(bundle.get(0)).equals(expectedSha256.toLowerCase(Locale.ROOT))) {
            throw new InvalidWorkloadIdentityException(Reason.BUNDLE_FINGERPRINT_MISMATCH,
                    "信任包与配置的指纹不符（信任包应只有一张根证书）");
        }
    }

    private static void requirePermissions(Path path, Set<PosixFilePermission> expected) {
        try {
            Set<PosixFilePermission> actual = Files.getPosixFilePermissions(path);
            if (!actual.equals(expected)) {
                throw new InvalidWorkloadIdentityException(Reason.INSECURE_PERMISSIONS,
                        path + " 的权限是 " + PosixFilePermissions.toString(actual) + "，应为 "
                                + PosixFilePermissions.toString(expected));
            }
        } catch (NoSuchFileException e) {
            throw new InvalidWorkloadIdentityException(Reason.MISSING, path + " 不存在（本服务还没登记？）", e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isPair(PrivateKey privateKey, PublicKey publicKey) {
        String algorithm = "EC".equals(privateKey.getAlgorithm()) ? "SHA256withECDSA" : "SHA256withRSA";
        try {
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(privateKey);
            signer.update(PROBE);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(publicKey);
            verifier.update(PROBE);
            return verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static String sha256(X509Certificate certificate) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
