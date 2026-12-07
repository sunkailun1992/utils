package com.kellen.security.oauth2;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

/**
 * {@link UserContextRpcService#current()} 的结果：状态，以及状态为 {@link SecurityContextResult.Status#OK} 时 user 签的业务上下文
 * （紧凑序列化的 JWS）。
 *
 * <p>经 Dubbo 传输，写法与 {@link SecurityContextResult} 相同：可序列化的普通类，不用 record。{@link #toString()} 不带 JWS。</p>
 */
public final class SignedSecurityContext implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 加载状态。
     */
    private final SecurityContextResult.Status status;

    /**
     * 签名的业务上下文，只在状态为 {@link SecurityContextResult.Status#OK} 时有值。
     */
    private final String jws;

    /**
     * 构造结果。
     *
     * @param status 加载状态
     * @param jws    签名的业务上下文，状态不是 OK 时忽略
     */
    @JsonCreator
    public SignedSecurityContext(@JsonProperty("status") SecurityContextResult.Status status, @JsonProperty("jws") String jws) {
        this.status = Objects.requireNonNull(status, "status");
        this.jws = status == SecurityContextResult.Status.OK ? requireText(jws) : null;
    }

    /**
     * 加载成功。
     *
     * @param jws 签名的业务上下文
     * @return 结果
     */
    public static SignedSecurityContext ok(String jws) {
        return new SignedSecurityContext(SecurityContextResult.Status.OK, jws);
    }

    /**
     * 不带业务上下文的结果（用户不存在、已停用或无权访问令牌的租户）。
     *
     * @param status 加载状态，不能是 OK
     * @return 结果
     */
    public static SignedSecurityContext of(SecurityContextResult.Status status) {
        if (status == SecurityContextResult.Status.OK) {
            throw new IllegalArgumentException("加载成功的结果必须带签名的业务上下文");
        }
        return new SignedSecurityContext(status, null);
    }

    /**
     * 加载状态。
     *
     * @return 加载状态
     */
    public SecurityContextResult.Status getStatus() {
        return status;
    }

    /**
     * 签名的业务上下文。
     *
     * @return 紧凑序列化的 JWS；状态不是 OK 时为 null
     */
    public String getJws() {
        return jws;
    }

    /**
     * @return 只带状态，不带 JWS
     */
    @Override
    public String toString() {
        return "SignedSecurityContext[status=" + status + "]";
    }

    private static String requireText(String jws) {
        Objects.requireNonNull(jws, "jws");
        if (jws.isBlank()) {
            throw new IllegalArgumentException("签名的业务上下文不能是空白");
        }
        return jws;
    }
}
