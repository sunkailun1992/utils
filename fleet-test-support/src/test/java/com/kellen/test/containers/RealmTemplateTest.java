package com.kellen.test.containers;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 容器 Keycloak 导入的测试 realm 模板：密钥与口令只写占位符，导入时由容器的环境变量填入本次运行现生成的值；
 * user 服务的账号管理客户端照 {@code ops/github-dev/keycloak/terraform} 的定义抄。
 */
class RealmTemplateTest {

    /** Keycloak 导入时用同名环境变量替换的占位符，SharedKeycloak 每次启动都给这四个现生成值。 */
    private static final List<String> PLACEHOLDERS = List.of("REALM_GATEWAY_CLIENT_SECRET", "REALM_AI_CLIENT_SECRET",
            "REALM_USER_ADMIN_CLIENT_SECRET", "REALM_TEST_USER_PASSWORD");

    /** 只认不带缺省值的写法：{@code ${名字:缺省值}} 在环境变量缺失时会导入一个写死的值。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{REALM_[A-Z_]+}");

    /**
     * 模板里的 {@code ${REALM_…}}，连带写了缺省值的。用户资料配置里的 {@code ${username}} 等是 Keycloak 自己的显示名文案键，
     * 导入时没有同名环境变量就原样保留，不算在内。
     */
    private static final Pattern REALM_PLACEHOLDER = Pattern.compile("\\$\\{(REALM_[^}]*)}");

    /** 测试任务的工作目录是本模块目录，与其他读 ops 目录的测试同一写法。 */
    private static final Path TERRAFORM_CLIENTS = Path.of("../ops/github-dev/keycloak/terraform/clients.tf");
    private static final Path TERRAFORM_REALM = Path.of("../ops/github-dev/keycloak/terraform/realm.tf");

    private static final String TEMPLATE = template();

    private final DocumentContext realm = JsonPath.parse(TEMPLATE);

    @Test
    void secretsAreOnlyPlaceholders() {
        List<String> clientSecrets = realm.read("$.clients[*].secret");
        List<String> userCredentials = realm.read("$.users[*].credentials[*].value");

        assertThat(clientSecrets).isNotEmpty().allSatisfy(secret -> assertThat(secret).matches(PLACEHOLDER));
        assertThat(userCredentials).isNotEmpty().allSatisfy(value -> assertThat(value).matches(PLACEHOLDER));
        List<String> used = new ArrayList<>();
        Matcher matcher = REALM_PLACEHOLDER.matcher(TEMPLATE);
        while (matcher.find()) {
            used.add(matcher.group(1));
        }
        assertThat(used).as("模板里的占位符正好是这四个，各出现一次").containsExactlyInAnyOrderElementsOf(PLACEHOLDERS);
    }

    @Test
    void userAdminClientMatchesTerraform() throws IOException {
        Map<String, Map<String, String>> terraform = terraformResources(Files.readString(TERRAFORM_CLIENTS));
        Map<String, Object> client = only(realm.read("$.clients[?(@.clientId == 'github-user-admin')]"));
        Map<String, Object> serviceAccount = only(realm.read("$.users[?(@.serviceAccountClientId == 'github-user-admin')]"));

        assertThat(client)
                .containsEntry("publicClient", false)
                .containsEntry("serviceAccountsEnabled", true)
                .containsEntry("standardFlowEnabled", false)
                .containsEntry("implicitFlowEnabled", false)
                .containsEntry("directAccessGrantsEnabled", false)
                .containsEntry("fullScopeAllowed", true)
                .doesNotContainEntry("bearerOnly", true);
        Map<String, String> terraformClient = terraform.get("keycloak_openid_client.user_admin");
        assertThat(terraformClient).containsEntry("client_id", "\"github-user-admin\"")
                .containsEntry("access_type", "\"CONFIDENTIAL\"")
                .containsEntry("service_accounts_enabled", "true")
                .containsEntry("standard_flow_enabled", "false")
                .containsEntry("implicit_flow_enabled", "false")
                .containsEntry("direct_access_grants_enabled", "false")
                .containsEntry("full_scope_allowed", "true");

        List<String> terraformRoles = terraform.entrySet().stream()
                .filter(resource -> resource.getKey().startsWith("keycloak_openid_client_service_account_role."))
                .map(Map.Entry::getValue)
                .filter(role -> role.get("service_account_user_id").equals("keycloak_openid_client.user_admin.service_account_user_id"))
                .map(role -> unquote(role.get("role")))
                .toList();
        assertThat(terraformRoles).containsExactlyInAnyOrder("manage-users", "view-users");
        assertThat(JsonPath.<List<String>>read(serviceAccount, "$.clientRoles['realm-management']"))
                .containsExactlyInAnyOrderElementsOf(terraformRoles);

        Map<String, String> scopes = terraform.get("keycloak_client_scope_assignments.user_admin");
        assertThat(JsonPath.<List<String>>read(client, "$.defaultClientScopes"))
                .containsExactlyInAnyOrderElementsOf(stringList(scopes.get("default_scopes")));
        assertThat(JsonPath.<List<String>>read(client, "$.optionalClientScopes"))
                .containsExactlyInAnyOrderElementsOf(stringList(scopes.get("optional_scopes")));
    }

    /** user 服务改用户名时经 Admin API 同步过来；Keycloak 缺省不许改（error-user-attribute-read-only），域里要显式打开。 */
    @Test
    void usernameCanBeChangedLikeInTerraform() throws IOException {
        Map<String, String> terraformRealm = terraformResources(Files.readString(TERRAFORM_REALM)).get("keycloak_realm.github_dev");
        Map<String, Object> templateRealm = realm.read("$");

        assertThat(terraformRealm).containsEntry("edit_username_allowed", "true");
        assertThat(templateRealm.get("editUsernameAllowed")).as("editUsernameAllowed").isEqualTo(true);
    }

    private static String template() {
        try (InputStream in = RealmTemplateTest.class.getResourceAsStream("/fleet-test-support/keycloak/github-dev-realm.json")) {
            assertThat(in).as("realm 模板在类路径上").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, Object> only(List<Map<String, Object>> matches) {
        assertThat(matches).hasSize(1);
        return matches.getFirst();
    }

    /**
     * 按 {@code terraform fmt} 的排版取顶层资源块：{@code resource "类型" "名字" {} 开头，顶格的 {@code }} 结束；
     * 块里只取 {@code 键 = 值} 的单行属性，值原样保留（字符串带引号）。
     */
    private static Map<String, Map<String, String>> terraformResources(String hcl) {
        Map<String, Map<String, String>> resources = new LinkedHashMap<>();
        Matcher block = Pattern.compile("(?ms)^resource \"([^\"]+)\" \"([^\"]+)\" \\{\\n(.*?)^}").matcher(hcl);
        while (block.find()) {
            Map<String, String> attributes = new LinkedHashMap<>();
            Matcher attribute = Pattern.compile("(?m)^\\s+([a-z_]+)\\s+=\\s+(.+?)\\s*$").matcher(block.group(3));
            while (attribute.find()) {
                attributes.put(attribute.group(1), attribute.group(2));
            }
            resources.put(block.group(1) + "." + block.group(2), attributes);
        }
        return resources;
    }

    private static List<String> stringList(String hclList) {
        assertThat(hclList).startsWith("[").endsWith("]");
        String body = hclList.substring(1, hclList.length() - 1).strip();
        return body.isEmpty() ? List.of() : Pattern.compile("\\s*,\\s*").splitAsStream(body).map(RealmTemplateTest::unquote).toList();
    }

    private static String unquote(String value) {
        assertThat(value).startsWith("\"").endsWith("\"");
        return value.substring(1, value.length() - 1);
    }
}
