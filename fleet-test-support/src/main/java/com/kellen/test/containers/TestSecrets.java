package com.kellen.test.containers;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 容器测试的凭据与资源名：每次运行现生成，不写进仓库，也不复用中间件的默认口令。
 *
 * <p>{@link #password()}、{@link #token(int)} 与 {@link #base64Key(int)} 发出的值都登记在本 JVM 里，
 * {@link #assertAbsent(String)} 用来核对日志、报错或响应里没有带出它们。{@link #name(String)} 生成的是资源名，
 * 不算机密，不登记。</p>
 */
public final class TestSecrets {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] ALPHANUMERIC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final int PASSWORD_LENGTH = 32;
    /** 128 位：短于它的随机值既不够当机密，也会让 {@link #assertAbsent(String)} 误报。 */
    private static final int MIN_TOKEN_BYTES = 16;
    /** 256 位：HMAC-SHA256 密钥的下限（RFC 7518 第 3.2 节）。 */
    private static final int MIN_KEY_BYTES = 32;
    private static final int NAME_SUFFIX_BYTES = 6;
    /** S3 桶名的上限；用户名、主题名比它宽。 */
    private static final int NAME_MAX_LENGTH = 63;
    private static final Pattern NAME_PREFIX = Pattern.compile("[a-z0-9][a-z0-9-]*");
    private static final Set<String> ISSUED = ConcurrentHashMap.newKeySet();

    private TestSecrets() {
    }

    /**
     * 32 位字母数字口令，适合中间件的管理员口令、访问密钥等不允许特殊字符的地方。
     *
     * @return 新口令
     */
    public static String password() {
        char[] chars = new char[PASSWORD_LENGTH];
        for (int i = 0; i < chars.length; i++) {
            chars[i] = ALPHANUMERIC[RANDOM.nextInt(ALPHANUMERIC.length)];
        }
        return issue(new String(chars));
    }

    /**
     * 随机字节的 base64url 编码（不补等号），可直接放进 URL、表单、环境变量与 YAML。
     *
     * @param bytes 随机字节数，至少 16
     * @return 新令牌
     */
    public static String token(int bytes) {
        if (bytes < MIN_TOKEN_BYTES) {
            throw new IllegalArgumentException("令牌至少 " + MIN_TOKEN_BYTES + " 字节，实际 " + bytes);
        }
        byte[] random = new byte[bytes];
        RANDOM.nextBytes(random);
        return issue(Base64.getUrlEncoder().withoutPadding().encodeToString(random));
    }

    /**
     * 随机字节的标准 base64 编码（字母表含 {@code + /}，按 4 的倍数补等号），给只认标准 base64 的签名密钥，
     * 如 Nacos 的令牌密钥；要放进 URL 或表单的值用 {@link #token(int)}。
     *
     * @param bytes 随机字节数，至少 32
     * @return 新密钥
     */
    public static String base64Key(int bytes) {
        if (bytes < MIN_KEY_BYTES) {
            throw new IllegalArgumentException("密钥至少 " + MIN_KEY_BYTES + " 字节，实际 " + bytes);
        }
        byte[] random = new byte[bytes];
        RANDOM.nextBytes(random);
        return issue(Base64.getEncoder().encodeToString(random));
    }

    /**
     * 前缀加 12 位小写十六进制，可作桶名、用户名、主题名；前缀要自带分隔符（如 {@code "bucket-"}）。
     *
     * @param prefix 小写字母或数字开头，只含小写字母、数字与连字符，最长 51 个字符
     * @return 新名字
     */
    public static String name(String prefix) {
        if (prefix == null || !NAME_PREFIX.matcher(prefix).matches()
                || prefix.length() + NAME_SUFFIX_BYTES * 2 > NAME_MAX_LENGTH) {
            throw new IllegalArgumentException("名字前缀须为小写字母或数字开头、只含小写字母数字与连字符，且不超过 "
                    + (NAME_MAX_LENGTH - NAME_SUFFIX_BYTES * 2) + " 个字符");
        }
        byte[] random = new byte[NAME_SUFFIX_BYTES];
        RANDOM.nextBytes(random);
        return prefix + HexFormat.of().formatHex(random);
    }

    /**
     * 核对文本里没有本 JVM 里 {@link #password()}、{@link #token(int)} 或 {@link #base64Key(int)} 发出过的值；
     * 有就失败，消息里不回显值。
     *
     * @param text 要核对的日志、报错或响应；{@code null} 视为没有
     */
    public static void assertAbsent(String text) {
        if (text == null) {
            return;
        }
        long hits = ISSUED.stream().filter(text::contains).count();
        if (hits > 0) {
            throw new AssertionError("文本里出现了 " + hits + " 个测试凭据（值不回显）");
        }
    }

    private static String issue(String secret) {
        ISSUED.add(secret);
        return secret;
    }
}
