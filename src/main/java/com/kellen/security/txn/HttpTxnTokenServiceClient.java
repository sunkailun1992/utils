package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.traffic.CanaryContext;
import com.kellen.utils.json.JsonUtil;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 经内部 HTTP 客户端向 user 的令牌服务申请事务令牌（设计第三期“令牌服务”；草案第 11 版第 11.1、11.4 节，RFC 8693 第 2 节）。
 *
 * <p>表单 POST 到 {@value TxnTokens#TOKEN_PATH}，客户端身份由 mTLS 证明，访问令牌只在表单里（不带 {@code Authorization} 头）。
 * {@code request_details}、{@code request_context} 是 JSON 对象原文（第 11.1 节，不另做 base64）。请求在
 * {@code CanaryContext.callWith(request.canary(), …)} 里发出：按外部请求的灰度选 user，那个灰度没有实例时失败，不回落稳定实例。</p>
 *
 * <p>范围由策略表推出（{@link RpcAccessPolicy#requesterScope}），推不出就不发请求。每次申请的总时限是 5 秒（{@code TxnTokens#SERVICE_TIMEOUT}）。
 * 结果按 {@value #METRIC}{@code {result}} 计数：{@code issued}、{@code denied}（400、401）或 {@code unavailable}（其余状态、网络错误、
 * 超时、应答不是事务令牌、推不出范围）。日志只写状态码与原因码，不写令牌与来源地址。</p>
 */
public final class HttpTxnTokenServiceClient implements TxnTokenServiceClient {

    /** 申请事务令牌的计数器。 */
    static final String METRIC = "fleet.txn.token.acquisitions";

    /** 本平台的外部访问令牌都由 Keycloak 签发。 */
    private static final String AUTHN = "keycloak";

    /** 令牌端点应答读取的上限：事务令牌只有一两千字节，更大的应答按不是事务令牌处理。 */
    private static final int MAX_BODY_BYTES = 64 * 1024;

    private static final Logger log = LoggerFactory.getLogger(HttpTxnTokenServiceClient.class);

    private final RestClient client;

    private final String clientId;

    private final String trustDomain;

    private final RpcAccessPolicy policy;

    /**
     * 用内部 HTTP 客户端调 user 的令牌端点。
     *
     * @param http        内部 HTTP 客户端
     * @param clientId    本服务名（{@code client_id}，与 mTLS 证书里的服务名相同）
     * @param trustDomain 信任域（{@code audience}）
     * @param policy      策略表（推出要申请的范围）
     */
    public HttpTxnTokenServiceClient(FleetInternalHttp http, String clientId, String trustDomain, RpcAccessPolicy policy) {
        this.client = Objects.requireNonNull(http, "http").restClient(TxnTokens.TOKEN_SERVICE, TxnTokens.SERVICE_TIMEOUT).build();
        this.clientId = Objects.requireNonNull(clientId, "clientId");
        this.trustDomain = Objects.requireNonNull(trustDomain, "trustDomain");
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    @Override
    public String request(TxnTokenRequest request) {
        Optional<String> scope = policy.requesterScope(clientId);
        if (scope.isEmpty()) {
            count("unavailable");
            log.warn("申请事务令牌失败：策略表里 {} 不调要求用户上下文的接口，推不出范围", clientId);
            throw new TxnTokenUnavailableException("策略表里 " + clientId + " 不调要求用户上下文的接口，不申请事务令牌");
        }
        Reply reply;
        try {
            reply = CanaryContext.callWith(request.canary(), () -> client.post().uri(TxnTokens.TOKEN_PATH)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).accept(MediaType.APPLICATION_JSON)
                    .body(form(request, scope.get())).exchange((ignored, response) -> Reply.read(response)));
        } catch (RuntimeException e) {
            count("unavailable");
            log.warn("申请事务令牌失败：user 的令牌服务连不上或没有按时应答（{}）", causeName(e));
            throw new TxnTokenUnavailableException("user 的令牌服务连不上或没有按时应答", e);
        }
        return outcome(reply);
    }

    private MultiValueMap<String, String> form(TxnTokenRequest request, String scope) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", TxnTokens.GRANT_TYPE);
        form.add("requested_token_type", TxnTokens.TOKEN_TYPE);
        form.add("audience", trustDomain);
        form.add("scope", scope);
        form.add("subject_token", request.subjectToken());
        form.add("subject_token_type", TxnTokens.ACCESS_TOKEN_TYPE);
        form.add("client_id", clientId);
        if (request.requestedTenantId() != null) {
            form.add("request_details", JsonUtil.toJsonStr(Map.of(TxnTokens.TENANT_ID, request.requestedTenantId())));
        }
        Map<String, String> context = new LinkedHashMap<>();
        if (request.clientIp() != null) {
            context.put(TxnTokens.REQUEST_IP, request.clientIp());
        }
        context.put(TxnTokens.AUTHN, AUTHN);
        context.put(TxnTokens.TRANSPORT, request.transport());
        form.add("request_context", JsonUtil.toJsonStr(context));
        return form;
    }

    private static String outcome(Reply reply) {
        if (reply.status() == 200) {
            JsonNode body = reply.json();
            String token = text(body, "access_token");
            if (TxnTokens.TOKEN_TYPE.equals(text(body, "issued_token_type")) && "N_A".equalsIgnoreCase(text(body, "token_type"))
                    && token != null && !token.isBlank()) {
                count("issued");
                return token;
            }
            count("unavailable");
            log.warn("申请事务令牌失败：令牌服务的应答不是事务令牌");
            throw new TxnTokenUnavailableException("令牌服务的应答不是事务令牌");
        }
        if (reply.status() == 400 || reply.status() == 401) {
            JsonNode body = reply.json();
            TxnTokenDeniedException denied = new TxnTokenDeniedException(text(body, "error"), text(body, "error_description"));
            count("denied");
            log.warn("令牌服务拒绝签发事务令牌：状态 {}，error={}，reason={}", reply.status(), denied.error(), denied.reason());
            throw denied;
        }
        count("unavailable");
        log.warn("申请事务令牌失败：令牌服务返回 {}", reply.status());
        throw new TxnTokenUnavailableException("令牌服务返回 " + reply.status());
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static String causeName(Throwable e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        return cause.getClass().getSimpleName();
    }

    private static void count(String result) {
        Metrics.globalRegistry.counter(METRIC, "result", result).increment();
    }

    /**
     * 令牌端点的应答：状态码与（至多 {@value #MAX_BODY_BYTES} 字节的）正文。
     *
     * @param status 状态码
     * @param body   正文
     */
    private record Reply(int status, byte[] body) {

        static Reply read(ClientHttpResponse response) throws IOException {
            try (InputStream in = response.getBody()) {
                return new Reply(response.getStatusCode().value(), in.readNBytes(MAX_BODY_BYTES));
            }
        }

        /** 正文按 JSON 对象解析；解析不了或不是对象时为空。 */
        JsonNode json() {
            try {
                JsonNode node = JsonUtil.getJsonMapper().readTree(body);
                return node != null && node.isObject() ? node : null;
            } catch (RuntimeException e) {
                return null;
            }
        }
    }
}
