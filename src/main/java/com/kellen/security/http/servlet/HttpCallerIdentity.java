package com.kellen.security.http.servlet;

import com.kellen.security.identity.SpiffeId;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Optional;

/**
 * 当前请求经身份过滤器放行的调用方身份（TLS 握手验过的客户端证书，不取请求头）。第三期的令牌端点用它核对 {@code client_id}。
 */
public final class HttpCallerIdentity {

    /** 请求属性名。 */
    static final String ATTRIBUTE = HttpCallerIdentity.class.getName();

    private HttpCallerIdentity() {
    }

    /**
     * @param request 当前请求
     * @return 调用方身份；没经身份过滤器放行（HTTP 模式 off、permissive 下本该拒绝的请求）为空
     */
    public static Optional<SpiffeId> of(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof SpiffeId id ? Optional.of(id) : Optional.empty();
    }
}
