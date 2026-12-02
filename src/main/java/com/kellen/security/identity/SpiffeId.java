package com.kellen.security.identity;

import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 服务身份，格式照 SPIFFE ID 标准：{@code spiffe://<信任域><路径>}。
 *
 * <p>只接受带路径的工作负载身份。信任域只含小写字母、数字、{@code .}、{@code -}、{@code _}；路径每一段非空、
 * 不是 {@code .} 或 {@code ..}，只含字母、数字、{@code .}、{@code -}、{@code _}；不允许端口、用户信息、查询和片段；
 * 整体不超过 2048 字节。
 *
 * @param trustDomain 信任域，例如 {@code github-dev}
 * @param path        以 {@code /} 开头的路径，例如 {@code /user}
 */
public record SpiffeId(String trustDomain, String path) {

    private static final String PREFIX = "spiffe://";

    private static final int MAX_BYTES = 2048;

    /** {@link X509Certificate#getSubjectAlternativeNames()} 里 URI 的类型号（RFC 5280 GeneralName）。 */
    private static final int URI_NAME = 6;

    /**
     * 校验信任域与路径。
     *
     * @throws IllegalArgumentException 不合法
     */
    public SpiffeId {
        requireTrustDomain(trustDomain);
        requirePath(path);
        if ((PREFIX + trustDomain + path).getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("SPIFFE ID 超过 " + MAX_BYTES + " 字节");
        }
    }

    /**
     * 解析 {@code spiffe://<信任域><路径>}。
     *
     * @param value 身份字符串
     * @return 身份
     * @throws IllegalArgumentException 不合法
     */
    public static SpiffeId parse(String value) {
        if (value == null || !value.startsWith(PREFIX)) {
            throw new IllegalArgumentException("SPIFFE ID 必须以 spiffe:// 开头");
        }
        String rest = value.substring(PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("SPIFFE ID 缺少路径：" + value);
        }
        return new SpiffeId(rest.substring(0, slash), rest.substring(slash));
    }

    /**
     * 服务的身份 {@code spiffe://<信任域>/<服务名>}。
     *
     * @param trustDomain 信任域
     * @param serviceName 服务名，取 {@code spring.application.name}
     * @return 身份
     */
    public static SpiffeId forService(String trustDomain, String serviceName) {
        return new SpiffeId(trustDomain, "/" + serviceName);
    }

    /**
     * 路径恰好一段时，这一段就是服务名。
     *
     * @return 服务名
     * @throws IllegalStateException 路径不止一段
     */
    public String serviceName() {
        String name = path.substring(1);
        if (name.indexOf('/') >= 0) {
            throw new IllegalStateException("身份的路径不是恰好一段：" + this);
        }
        return name;
    }

    /**
     * 从证书取身份：恰好一个 URI SAN、且它是合法的 SPIFFE ID 时才有值（X.509-SVID 标准）。
     *
     * @param certificate 证书
     * @return 身份；没有、多于一个或不合法时为空
     */
    public static Optional<SpiffeId> fromCertificate(X509Certificate certificate) {
        Collection<List<?>> names;
        try {
            names = certificate.getSubjectAlternativeNames();
        } catch (CertificateParsingException e) {
            return Optional.empty();
        }
        if (names == null) {
            return Optional.empty();
        }
        List<String> uris = names.stream()
                .filter(name -> Integer.valueOf(URI_NAME).equals(name.get(0)))
                .map(name -> String.valueOf(name.get(1)))
                .toList();
        if (uris.size() != 1) {
            return Optional.empty();
        }
        try {
            return Optional.of(parse(uris.get(0)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Override
    public String toString() {
        return PREFIX + trustDomain + path;
    }

    private static void requireTrustDomain(String trustDomain) {
        if (trustDomain == null || trustDomain.isEmpty()) {
            throw new IllegalArgumentException("SPIFFE ID 的信任域不能为空");
        }
        for (int i = 0; i < trustDomain.length(); i++) {
            char c = trustDomain.charAt(i);
            if (!(isLowerAlphaNumeric(c) || c == '.' || c == '-' || c == '_')) {
                throw new IllegalArgumentException("信任域只能含小写字母、数字、点、短横线、下划线：" + trustDomain);
            }
        }
    }

    private static void requirePath(String path) {
        if (path == null || path.length() < 2 || path.charAt(0) != '/') {
            throw new IllegalArgumentException("SPIFFE ID 的路径必须以 / 开头且非空：" + path);
        }
        for (String segment : path.substring(1).split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("SPIFFE ID 的路径段不能为空、. 或 ..：" + path);
            }
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (!(isLowerAlphaNumeric(c) || (c >= 'A' && c <= 'Z') || c == '.' || c == '-' || c == '_')) {
                    throw new IllegalArgumentException("SPIFFE ID 的路径只能含字母、数字、点、短横线、下划线：" + path);
                }
            }
        }
    }

    private static boolean isLowerAlphaNumeric(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }
}
