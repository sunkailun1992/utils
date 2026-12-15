package com.kellen.test.containers;

import com.jayway.jsonpath.JsonPath;
import com.kellen.test.containers.SharedKeycloak.KeycloakConnection;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 共用 Keycloak 的探针：模板里的占位符在导入时换成了本次运行现生成的值。测试用户经网关客户端（授权码加 PKCE，
 * 与网关正式用的流程相同）拿到令牌；user 管理客户端的服务账号能调管理接口；容器日志里没有凭据。
 *
 * <p>登录步骤与根项目的 {@code KeycloakBrowserlessLogin} 相同；本模块看不到根项目的测试代码，这里只留断言要用的最小写法。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class SharedKeycloakIT {

    /** 网关客户端在 realm 里登记的回调地址之一；只从跳转里取授权码，不需要真有服务在监听。 */
    private static final String REDIRECT_URI = "http://localhost:8000/login/oauth2/code/keycloak";
    private static final Pattern LOGIN_FORM = Pattern.compile("<form\\b[^>]*\\bid=\"kc-form-login\"[^>]*>");
    private static final Pattern ACTION = Pattern.compile("\\baction=\"([^\"]+)\"");
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    void testUserGetsTokenThroughGatewayClient() throws Exception {
        KeycloakConnection keycloak = SharedKeycloak.shared();

        Map<String, Object> claims = claims(loginThroughGateway(keycloak));

        assertThat(claims).containsEntry("iss", keycloak.issuer())
                .containsEntry("azp", "github-gateway")
                .containsEntry("user_id", keycloak.testUserId());
    }

    /**
     * Keycloak 26.8.2 起管理接口要求令牌的受众含本域的管理接口地址，由 {@code kc-admin-api} 作用域加上；
     * 模板给 {@code github-user-admin} 配了它，这里以管理接口真的放行为准，不看令牌里的作用域写法。
     */
    @Test
    void userAdminServiceAccountReadsUsersThroughAdminApi() throws Exception {
        KeycloakConnection keycloak = SharedKeycloak.shared();
        String token = clientCredentialsToken(keycloak, "github-user-admin", keycloak.userAdminClientSecret());
        URI users = URI.create(keycloak.issuer().replace("/realms/", "/admin/realms/") + "/users?exact=true&username="
                + URLEncoder.encode(keycloak.testUsername(), StandardCharsets.UTF_8));

        HttpResponse<String> response = send(HttpRequest.newBuilder(users).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token).GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(response.body(), "$[*].username")).containsExactly(keycloak.testUsername());
    }

    @Test
    void containerLogsCarryNoSecret() throws Exception {
        KeycloakConnection keycloak = SharedKeycloak.shared();
        // 先登录、换令牌，再用错的密钥试一次，让登录与客户端认证相关的日志都出现过，再核对。
        loginThroughGateway(keycloak);
        clientCredentialsToken(keycloak, "github-user-admin", keycloak.userAdminClientSecret());
        assertThat(tokenRequest(keycloak, "github-ai", TestSecrets.token(32)).statusCode()).isEqualTo(401);

        TestSecrets.assertAbsent(SharedKeycloak.logs());
    }

    /** 授权码加 PKCE：取登录页、提交用户名口令表单、从回调地址取授权码、用网关的客户端密钥换令牌。 */
    private static String loginThroughGateway(KeycloakConnection keycloak) throws Exception {
        String verifier = TestSecrets.token(32);
        String state = TestSecrets.name("state-");
        Map<String, String> authorize = new LinkedHashMap<>();
        authorize.put("client_id", "github-gateway");
        authorize.put("redirect_uri", REDIRECT_URI);
        authorize.put("response_type", "code");
        authorize.put("scope", "openid");
        authorize.put("state", state);
        authorize.put("code_challenge", Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII))));
        authorize.put("code_challenge_method", "S256");
        HttpResponse<String> page = send(HttpRequest.newBuilder(URI.create(keycloak.issuer() + "/protocol/openid-connect/auth?"
                + form(authorize))).timeout(TIMEOUT).GET().build());
        assertThat(page.statusCode()).as("登录页").isEqualTo(200);

        // 登录页种下的会话 Cookie 带 Secure，JDK 的 CookieManager 对 http 地址不返回，显式带回。
        String cookies = page.headers().allValues("Set-Cookie").stream()
                .map(header -> header.split(";", 2)[0].trim())
                .filter(pair -> pair.contains("=") && !pair.endsWith("="))
                .collect(Collectors.joining("; "));
        HttpResponse<String> submitted = send(HttpRequest.newBuilder(URI.create(loginAction(page.body()))).timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded").header("Cookie", cookies)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("username", keycloak.testUsername(),
                        "password", keycloak.testPassword(), "credentialId", ""))))
                .build());
        String location = submitted.headers().firstValue("Location").orElse("");
        assertThat(submitted.statusCode()).as("登录后跳回回调地址").isEqualTo(302);
        assertThat(location).startsWith(REDIRECT_URI);
        Map<String, String> callback = query(URI.create(location).getRawQuery());
        assertThat(callback).containsEntry("state", state).containsKey("code");

        Map<String, String> exchange = new LinkedHashMap<>();
        exchange.put("grant_type", "authorization_code");
        exchange.put("code", callback.get("code"));
        exchange.put("redirect_uri", REDIRECT_URI);
        exchange.put("code_verifier", verifier);
        HttpResponse<String> token = send(tokenEndpoint(keycloak, "github-gateway", keycloak.gatewayClientSecret())
                .POST(HttpRequest.BodyPublishers.ofString(form(exchange))).build());
        assertThat(token.statusCode()).as("换令牌").isEqualTo(200);
        return JsonPath.read(token.body(), "$.access_token");
    }

    private static String clientCredentialsToken(KeycloakConnection keycloak, String clientId, String secret) throws Exception {
        HttpResponse<String> token = tokenRequest(keycloak, clientId, secret);
        assertThat(token.statusCode()).as(clientId + " 的客户端凭据换令牌").isEqualTo(200);
        return JsonPath.read(token.body(), "$.access_token");
    }

    private static HttpResponse<String> tokenRequest(KeycloakConnection keycloak, String clientId, String secret) throws Exception {
        return send(tokenEndpoint(keycloak, clientId, secret)
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("grant_type", "client_credentials")))).build());
    }

    private static HttpRequest.Builder tokenEndpoint(KeycloakConnection keycloak, String clientId, String secret) {
        return HttpRequest.newBuilder(URI.create(keycloak.issuer() + "/protocol/openid-connect/token")).timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString((clientId + ":" + secret).getBytes(StandardCharsets.UTF_8)));
    }

    /** 只为断言解出令牌的声明，不校验签名。 */
    private static Map<String, Object> claims(String token) {
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        return JsonPath.parse(payload).read("$");
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        try (HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(TIMEOUT).build()) {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String loginAction(String html) {
        Matcher loginForm = LOGIN_FORM.matcher(html);
        assertThat(loginForm.find()).as("登录页里有 kc-form-login 表单").isTrue();
        Matcher action = ACTION.matcher(loginForm.group());
        assertThat(action.find()).as("登录表单有 action").isTrue();
        return action.group(1).replace("&amp;", "&");
    }

    private static String form(Map<String, String> values) {
        return values.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static Map<String, String> query(String rawQuery) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String pair : rawQuery == null ? new String[0] : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            values.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return values;
    }
}
