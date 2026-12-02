package com.kellen.security.identity;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;

/**
 * PEM 编解码：证书（可多张）与 PKCS#8 私钥。
 */
public final class Pem {

    private static final String KEY_BEGIN = "-----BEGIN PRIVATE KEY-----";

    private static final String KEY_END = "-----END PRIVATE KEY-----";

    private Pem() {
    }

    /**
     * 解析证书。
     *
     * @param pem 一张或多张 {@code CERTIFICATE}
     * @return 证书，顺序同文件
     */
    public static List<X509Certificate> certificates(byte[] pem) {
        try {
            return CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(pem)).stream()
                    .map(X509Certificate.class::cast)
                    .toList();
        } catch (CertificateException e) {
            throw new IllegalArgumentException("证书 PEM 无法解析", e);
        }
    }

    /**
     * 解析私钥。
     *
     * @param pem {@code PRIVATE KEY}（PKCS#8），EC 或 RSA
     * @return 私钥
     */
    public static PrivateKey privateKey(byte[] pem) {
        String text = new String(pem, StandardCharsets.US_ASCII);
        int begin = text.indexOf(KEY_BEGIN);
        int end = text.indexOf(KEY_END);
        if (begin < 0 || end < begin) {
            throw new IllegalArgumentException("私钥不是 PKCS#8 PEM");
        }
        byte[] der = Base64.getMimeDecoder().decode(text.substring(begin + KEY_BEGIN.length(), end));
        for (String algorithm : List.of("EC", "RSA")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (GeneralSecurityException ignored) {
                // 换下一种算法
            }
        }
        throw new IllegalArgumentException("私钥既不是 EC 也不是 RSA");
    }

    /**
     * 编码证书。
     *
     * @param certificates 证书
     * @return 依次排列的 {@code CERTIFICATE}
     */
    public static byte[] encodeCertificates(List<X509Certificate> certificates) {
        StringBuilder pem = new StringBuilder();
        for (X509Certificate certificate : certificates) {
            try {
                pem.append(block("CERTIFICATE", certificate.getEncoded()));
            } catch (CertificateEncodingException e) {
                throw new IllegalArgumentException("证书无法编码", e);
            }
        }
        return pem.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * 编码私钥。
     *
     * @param privateKey 私钥
     * @return {@code PRIVATE KEY}（PKCS#8）
     */
    public static byte[] encodePrivateKey(PrivateKey privateKey) {
        return block("PRIVATE KEY", privateKey.getEncoded()).getBytes(StandardCharsets.US_ASCII);
    }

    private static String block(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }
}
