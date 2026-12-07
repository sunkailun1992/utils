package com.kellen.security.txn;

import com.kellen.security.oauth2.SecurityContextResult;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 令牌服务明确拒绝签发（400、401；RFC 6749 第 5.2 节）。
 *
 * <p>{@code error_description} 里只放 ASCII 原因码（计划取舍 6）。两个字段都按原因码的样子收：不是小写字母开头、只含小写字母数字与
 * 下划线的值（可能带了用户数据）一律当作没有，不进异常与日志。</p>
 */
public class TxnTokenDeniedException extends RuntimeException {

    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{0,63}");

    /** 错误码（{@code error}），不是原因码的样子时为空。 */
    private final String error;

    /** 原因码（{@code error_description}），不是原因码的样子时为空。 */
    private final String reason;

    /**
     * 按令牌端点的错误应答构造；两个字段不是原因码的样子时当作没有。
     *
     * @param error  应答的 {@code error}
     * @param reason 应答的 {@code error_description}
     */
    public TxnTokenDeniedException(String error, String reason) {
        super("令牌服务拒绝签发事务令牌（error=" + orDash(code(error)) + "，reason=" + orDash(code(reason)) + "）");
        this.error = code(error);
        this.reason = code(reason);
    }

    /**
     * 错误码。
     *
     * @return {@code error}，例如 {@code invalid_request}、{@code invalid_client}；不是原因码的样子时为空
     */
    public String error() {
        return error;
    }

    /**
     * 原因码。
     *
     * @return {@code error_description}，例如 {@code user_disabled}；不是原因码的样子时为空
     */
    public String reason() {
        return reason;
    }

    /**
     * 拒绝是不是用户的状态造成的。
     *
     * @return {@code user_not_found}、{@code user_disabled}、{@code tenant_denied}、{@code subject_mismatch} 对应的业务上下文状态；
     * 其余为空，表示两边配置不一致（客户端、受众、范围等）
     */
    public Optional<SecurityContextResult.Status> status() {
        if (reason == null) {
            return Optional.empty();
        }
        return switch (reason) {
            case "user_not_found" -> Optional.of(SecurityContextResult.Status.USER_NOT_FOUND);
            case "user_disabled" -> Optional.of(SecurityContextResult.Status.DISABLED);
            case "tenant_denied" -> Optional.of(SecurityContextResult.Status.TENANT_DENIED);
            case "subject_mismatch" -> Optional.of(SecurityContextResult.Status.SUBJECT_MISMATCH);
            default -> Optional.empty();
        };
    }

    private static String code(String value) {
        return value != null && CODE.matcher(value).matches() ? value : null;
    }

    private static String orDash(String value) {
        return value == null ? "-" : value;
    }
}
