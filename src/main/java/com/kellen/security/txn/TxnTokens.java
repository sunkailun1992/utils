package com.kellen.security.txn;

import com.kellen.security.identity.SpiffeId;

import java.time.Duration;
import java.util.Set;

/**
 * 事务令牌（draft-ietf-oauth-transaction-tokens-11）与签名业务上下文的常量和小工具。草案以后改名时只改这里。
 *
 * <p>令牌格式见设计第三期第 2 节：头部 {@code typ} 为 {@value #TYPE}、{@code alg} 为 ES256；载荷有 {@code iss}、{@code aud}、
 * {@code iat}、{@code exp}、{@value #TXN}、{@code sub}、{@value #SCOPE}、{@value #REQUESTING_WORKLOAD}、
 * {@value #TRANSACTION_CONTEXT}、{@value #REQUEST_CONTEXT}。</p>
 */
public final class TxnTokens {

    /** 事务令牌的 {@code typ}（草案第 7.1 节；省略 {@code application/} 前缀的写法，RFC 7515 第 4.1.9 节）。 */
    public static final String TYPE = "txntoken+jwt";

    /** 事务令牌的媒体类型（草案登记的 {@code application/txntoken+jwt}）；{@code typ} 写成这样也接受。 */
    public static final String MEDIA_TYPE = "application/txntoken+jwt";

    /** 签名业务上下文的 {@code typ}：与事务令牌靠显式类型区分，互不接受（RFC 8725 第 3.11 节）。 */
    public static final String CONTEXT_TYPE = "fleet-ctx+jwt";

    /** 换取事务令牌的授权类型（RFC 8693 第 2.1 节）。 */
    public static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:token-exchange";

    /** 事务令牌的令牌类型（草案第 7.2 节，{@code requested_token_type} 与 {@code issued_token_type}）。 */
    public static final String TOKEN_TYPE = "urn:ietf:params:oauth:token-type:txn_token";

    /** 访问令牌的令牌类型（RFC 8693 第 3 节），网关拿用户的访问令牌换事务令牌时的 {@code subject_token_type}。 */
    public static final String ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";

    /** 自签令牌的令牌类型（草案第 7.3 节）。 */
    public static final String SELF_SIGNED_TYPE = "urn:ietf:params:oauth:token-type:self_signed";

    /** 不签名 JSON 的令牌类型（草案第 7.3 节）。 */
    public static final String UNSIGNED_JSON_TYPE = "urn:ietf:params:oauth:token-type:unsigned_json";

    /** HTTP 传递事务令牌的请求头（草案第 8 节）。 */
    public static final String HTTP_HEADER = "Txn-Token";

    /** Dubbo 传递事务令牌的附件名。 */
    public static final String ATTACHMENT = "txn-token";

    /** 服务间调用的范围：带它的事务令牌也可以取签名的业务上下文。 */
    public static final String SCOPE_RPC = "fleet.rpc";

    /** 只取签名业务上下文的范围。 */
    public static final String SCOPE_CONTEXT = "fleet.context";

    /** 事务 ID 声明。 */
    public static final String TXN = "txn";

    /** 范围声明：空格分隔的字符串（RFC 8693 第 4.2 节）。 */
    public static final String SCOPE = "scope";

    /** 请求方工作负载声明：发起换取的服务的 SPIFFE ID。 */
    public static final String REQUESTING_WORKLOAD = "req_wl";

    /** 事务上下文声明（对象）。 */
    public static final String TRANSACTION_CONTEXT = "tctx";

    /** 请求上下文声明（对象）。 */
    public static final String REQUEST_CONTEXT = "rctx";

    /** {@value #TRANSACTION_CONTEXT} 里的租户 ID。 */
    public static final String TENANT_ID = "tenant_id";

    /** {@value #TRANSACTION_CONTEXT} 里的 Keycloak 用户 ID（访问令牌的 {@code sub}）。 */
    public static final String IDP_SUBJECT = "idp_sub";

    /** {@value #REQUEST_CONTEXT} 里的请求来源地址。 */
    public static final String REQUEST_IP = "req_ip";

    /** {@value #REQUEST_CONTEXT} 里的认证方式。 */
    public static final String AUTHN = "authn";

    /** {@value #REQUEST_CONTEXT} 里的传输方式。 */
    public static final String TRANSPORT = "transport";

    /** 签发事务令牌的接口（user）。 */
    public static final String TOKEN_PATH = "/internal/tts/token";

    /** 发布签名公钥集合的接口（user）。 */
    public static final String JWKS_PATH = "/internal/tts/jwks";

    /** {@code exp}、{@code iat} 各留的时钟偏差。 */
    public static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

    /** 签发事务令牌、发布公钥集合的服务。 */
    static final String TOKEN_SERVICE = "user";

    /**
     * 调 user 的令牌端点与公钥集合，每次调用的总时限（与内部 HTTP 客户端的连接超时相同）：签一张令牌要多一次到 OpenBao 的来回，
     * user 或 OpenBao 卡住时，到时限按暂不可用处理，请求线程不再一直等（设计：OpenBao 不可用时签不出新令牌，外部请求失败并告警）。
     */
    static final Duration SERVICE_TIMEOUT = Duration.ofSeconds(5);

    private TxnTokens() {
    }

    /**
     * 事务令牌的签发方。
     *
     * @param trustDomain 信任域
     * @return 签发方：user 的 SPIFFE ID，{@code spiffe://<信任域>/user}
     * @throws IllegalArgumentException 信任域不合法
     */
    public static String issuer(String trustDomain) {
        return SpiffeId.forService(trustDomain, TOKEN_SERVICE).toString();
    }

    /**
     * 令牌带的范围是否满足要求。
     *
     * @param granted  令牌带的范围
     * @param required 要求的范围
     * @return 带了要求的范围；{@value #SCOPE_RPC} 包含 {@value #SCOPE_CONTEXT}
     */
    public static boolean satisfies(Set<String> granted, String required) {
        return granted.contains(required) || SCOPE_CONTEXT.equals(required) && granted.contains(SCOPE_RPC);
    }

    /**
     * 签名钥在公钥集合与令牌头部里的标识。
     *
     * @param keyName Transit 钥名
     * @param version 钥的版本（从 1 起）
     * @return 公钥集合与令牌头部里的 {@code kid}：{@code <钥名>.v<版本>}
     * @throws IllegalArgumentException 版本小于 1
     */
    public static String keyId(String keyName, int version) {
        if (version < 1) {
            throw new IllegalArgumentException("钥的版本从 1 起");
        }
        return keyName + ".v" + version;
    }
}
