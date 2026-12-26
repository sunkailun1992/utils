"""网关迁移反例：重复前缀、缺少重写和路由优先级不能被单仓编译发现。"""
import sys
import copy
import json
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from verify_configuration import check_route, route_destination, check_catalog, check_parameter_comments
import verify_configuration as configuration
from render_nacos import yaml_json, render_document
from fleet_environment import read_template


class RouteContractTests(unittest.TestCase):
    def setUp(self):
        self.routes = [
            {"id": "rag", "uri": "lb://rag", "order": 1, "predicates": ["Path=/api/rag/**"]},
            {"id": "ai", "uri": "lb://ai", "order": 2, "predicates": ["Path=/api/**"]},
            {"id": "message", "uri": "lb://message", "predicates": ["Path=/message/**"],
             "filters": ["StripPrefix=1"]},
        ]

    def test_direct_rag_and_prefixed_message_reach_their_controllers(self):
        check_route("/api/rag/documents", "rag", {"/api/rag/documents"}, self.routes)
        check_route("/message/messages/user-messages", "message", {"/messages/user-messages"}, self.routes)

    def test_old_rag_prefix_reproduces_the_migration_404(self):
        with self.assertRaisesRegex(AssertionError, "没有网关路由"):
            check_route("/rag/api/rag/documents", "rag", {"/api/rag/documents"}, self.routes)

    def test_missing_strip_prefix_cannot_reach_message_controller(self):
        self.routes[2]["filters"] = []
        with self.assertRaises(AssertionError):
            check_route("/message/messages/user-messages", "message", {"/messages/user-messages"}, self.routes)

    def test_general_ai_route_cannot_take_priority_over_rag(self):
        self.routes[1]["order"] = 0
        with self.assertRaises(AssertionError):
            check_route("/api/rag/documents", "rag", {"/api/rag/documents"}, self.routes)

    def test_path_segment_boundary_is_not_a_prefix_match(self):
        self.assertEqual(route_destination("/api/ragged/documents", self.routes),
                         ("lb://ai", "/api/ragged/documents"))

    def test_unsupported_rewrites_fail_instead_of_claiming_validation(self):
        self.routes[0]["filters"] = ["RewritePath=/api/rag/(?<segment>.*), /${segment}"]
        with self.assertRaisesRegex(AssertionError, "未支持的路径过滤器"):
            route_destination("/api/rag/documents", self.routes)


class FrontendRouteContractTests(unittest.TestCase):
    # 有限语法的合成夹具，照 admin-web 1.2.5 起的多应用结构（apps/<应用>/src/services 与 packages/auth），
    # 不在单仓 CI 中读取相邻仓库；真实跨仓源码由完整 fleet 上的 verify_configuration.py 独立核对。
    FILES = {
        "admin-web/apps/system/src/services/api.ts": """
import { createServiceClient } from '@admin-web/api';
import { client } from '../http.ts';
export const api = createServiceClient(client);
""",
        "admin-web/apps/system/src/services/user.ts": """
import { api } from './api.ts';
export const queryUsers = (query: unknown) => api.getPage<unknown>('/auth/manage/users', query);
export const removeUser = ({ id }: { id: string }) => api.remove<boolean>(`/auth/manage/users/${id}`, {});
""",
        "admin-web/apps/message/src/services/message.ts": """
import { createServiceClient } from '@admin-web/api';
import { client } from '../http.ts';
const PREFIX = '/message';
const api = createServiceClient(client);
export const queryUserMessages = (query: unknown) =>
  api.getPage<unknown>(`${PREFIX}/messages/user-messages`, query);
export async function countCurrentUnreadMessages(query: unknown) {
  const response = await client.get<ApiResponse<number | null>>(
    `${PREFIX}/messages/user-messages/current/unread-count`,
    { params: query, skipErrorHandler: true },
  );
  return response.data;
}
export const listReceivers = (tenantId: string) =>
  api.getList<{ id: string }>('/auth/manage/users/options', { tenantId });
""",
        "admin-web/apps/ai/src/services/controlPlane.ts": """
import { client } from '../http.ts';
export async function getModelControlPlane() {
  const response = await client.get<unknown>('/api/ai/model-control-plane', {});
  return response.data;
}
""",
        "admin-web/apps/ai/src/services/model.ts": """
import { client } from '../http.ts';
const MODEL_SELECTION_URL = '/api/ai/model-selection';
export async function getModelSelection() {
  return (await client.get<unknown>(MODEL_SELECTION_URL, {})).data;
}
export async function updateModelSelection(body: unknown) {
  return (await client.put<unknown>(MODEL_SELECTION_URL, body, {})).data;
}
""",
        "admin-web/apps/ai/src/services/storage.ts": """
import { client } from '../http.ts';
const ROOT = '/api/ai';
const INVALID = 'INVALID_STORAGE_RESPONSE';
async function storage(config: AxiosRequestConfig & { url: string }, options: RequestOptions): Promise<unknown> {
  const response = await client.request<unknown>({ ...config, url: `${ROOT}${config.url}`, signal: options.signal });
  return strictData(response.data, INVALID);
}
const segment = (value: string) => encodeURIComponent(value);
export const listStorageConfigurations = (options: RequestOptions = {}) =>
  storage({ method: 'GET', url: '/storage-configurations' }, options);
export const getStorageSettings = (options: RequestOptions = {}) =>
  storage({ method: 'GET', url: '/storage-settings' }, options);
export const updateStorageConfiguration = (id: string, options: RequestOptions = {}) =>
  storage({ method: 'PUT', url: `/storage-configurations/${segment(id)}` }, options);
export const probeStorageConfiguration = (id: string, options: RequestOptions = {}) =>
  storage({ method: 'POST', url: `/storage-configurations/${segment(id)}/probes` }, options);
""",
        "admin-web/apps/rag/src/services/rag.ts": """
import { client } from '../http.ts';
const segment = (value: string) => encodeURIComponent(value);
async function rag<T>(config: AxiosRequestConfig & { url: string }) {
  return (await client.request<ApiResponse<T>>(config)).data;
}
export const listRagDocuments = () => rag<unknown>({ method: 'GET', url: '/api/rag/documents' });
export const removeRagDocument = (documentId: string) =>
  rag<unknown>({ method: 'DELETE', url: `/api/rag/documents/${segment(documentId)}` });
""",
        "admin-web/packages/auth/src/endpoints.ts": """
export async function fetchCurrentResources(client: AxiosInstance) {
  const response = await client.get<ApiResponse<AuthCurrentResourceVO>>(
    '/auth/current/resources',
    {},
  );
  return response.data;
}
export function logout(client: AxiosInstance) {
  return client.post('/logout', undefined, { skipErrorHandler: true });
}
""",
    }
    CONTROLLERS = {
        "user/src/main/java/AuthUserController.java": """
@RestController @RequestMapping("/auth/manage/users")
class AuthUserController {
  @GetMapping Object page() { return null; }
  @DeleteMapping("/{id}") Object remove() { return null; }
  @GetMapping("/options") Object options() { return null; }
}
""",
        "user/src/main/java/AuthCurrentController.java": """
@RestController @RequestMapping("/auth/current")
class AuthCurrentController { @GetMapping("/resources") Object resources() { return null; } }
""",
        "message/src/main/java/UserMessageController.java": """
@RestController @RequestMapping("/messages/user-messages")
class UserMessageController {
  @GetMapping Object page() { return null; }
  @GetMapping("/current/unread-count") Object unread() { return null; }
}
""",
        "ai/src/main/java/ModelControlPlaneController.java": """
@RestController @RequestMapping("/api/ai/model-control-plane")
class ModelControlPlaneController { @GetMapping Object current() { return null; } }
""",
        "ai/src/main/java/AiModelSelectionController.java": """
@RestController @RequestMapping("/api/ai/model-selection")
class AiModelSelectionController { @GetMapping Object current() { return null; } @PutMapping Object update() { return null; } }
""",
        "ai/src/main/java/StorageConfigurationController.java": """
@RestController @RequestMapping("/api/ai")
class StorageConfigurationController {
  @GetMapping("/storage-configurations") Object list() { return null; }
  @PutMapping("/storage-configurations/{id}") Object update() { return null; }
  @GetMapping("/storage-settings") Object settings() { return null; }
  @PostMapping("/storage-configurations/{id}/probes") Object probe() { return null; }
}
""",
        "rag/src/main/java/RagDocumentController.java": """
@RestController @RequestMapping("/api/rag/documents")
class RagDocumentController { @GetMapping Object list() { return null; } @DeleteMapping("/{documentId}") Object remove() { return null; } }
""",
    }

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="fleet-route-contract-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.routes = [
            {"id": "user", "uri": "lb://user", "predicates": ["Path=/auth/**"]},
            {"id": "rag", "uri": "lb://rag", "order": 1, "predicates": ["Path=/api/rag/**"]},
            {"id": "ai", "uri": "lb://ai", "order": 2, "predicates": ["Path=/api/**"]},
            {"id": "message", "uri": "lb://message", "predicates": ["Path=/message/**"], "filters": ["StripPrefix=1"]},
        ]
        for relative, source in {**self.FILES, **self.CONTROLLERS}.items():
            self.put(relative, source)
        self.storage = self.root / "admin-web/apps/ai/src/services/storage.ts"

    def put(self, relative, value):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value)

    def edit(self, relative, old, new):
        path = self.root / relative
        source = path.read_text()
        self.assertIn(old, source)
        path.write_text(source.replace(old, new))

    def check(self):
        return configuration.check_frontend_routes(self.root, self.routes)

    def test_every_fixture_request_is_checked_and_the_gateway_logout_is_local(self):
        self.assertEqual(self.check(), 14)

    def test_wrong_storage_root_is_not_silently_ignored(self):
        self.edit("admin-web/apps/ai/src/services/storage.ts", "const ROOT = '/api/ai';", "const ROOT = '/api/rag';")
        with self.assertRaises(AssertionError): self.check()

    def test_wrong_control_plane_path_does_not_escape_the_ai_route_scope(self):
        self.edit("admin-web/apps/ai/src/services/controlPlane.ts", "'/api/ai/model-control-plane'", "'/api/rag/model-control-plane'")
        with self.assertRaises(AssertionError): self.check()

    def test_wrong_path_constant_is_checked_like_a_literal(self):
        self.edit("admin-web/apps/ai/src/services/model.ts", "'/api/ai/model-selection'", "'/api/ai/model-selections'")
        with self.assertRaisesRegex(AssertionError, "控制器注解"): self.check()

    def test_message_prefix_comes_from_the_constant_and_must_match_the_gateway(self):
        self.edit("admin-web/apps/message/src/services/message.ts", "const PREFIX = '/message';", "const PREFIX = '/msg';")
        with self.assertRaises(AssertionError): self.check()

    def test_session_paths_are_checked_while_only_the_gateway_logout_stays_local(self):
        self.edit("admin-web/packages/auth/src/endpoints.ts", "'/auth/current/resources'", "'/auth/current/resource'")
        with self.assertRaisesRegex(AssertionError, "控制器注解"): self.check()

    def test_comments_and_string_messages_are_not_additional_network_calls(self):
        self.storage.write_text(self.storage.read_text() + "\n// export const ignored = () => storage({ url: '/not-a-route' }, {});\nconst note = \"client.get('/not-a-route')\";\n")
        self.assertEqual(self.check(), 14)

    def test_existing_same_root_media_type_annotations_do_not_hide_valid_paths(self):
        self.put("ai/src/main/java/Dialogue.java", '@RestController @RequestMapping("/api/ai") class Dialogue { @PostMapping(value="/chat/stream", consumes=MediaType.APPLICATION_JSON_VALUE, produces=MediaType.TEXT_EVENT_STREAM_VALUE) Object chat(){return null;} }')
        self.assertEqual(self.check(), 14)

    def test_unknown_controller_path_expression_is_not_guessed(self):
        self.put("ai/src/main/java/Unknown.java", '@RestController @RequestMapping("/api/ai") class Unknown { @GetMapping(UNKNOWN_ROUTE) Object current(){return null;} }')
        with self.assertRaisesRegex(AssertionError, "控制器路径"): self.check()

    def test_request_parameter_and_header_conditions_do_not_change_the_path(self):
        # user 的管理接口在同一路径上按 params 区分分页与列表；params、headers 只是请求条件，不改变路径。
        self.put("user/src/main/java/AuthUserController.java", """
@RestController @RequestMapping("/auth/manage/users")
class AuthUserController {
  @GetMapping(params = {"current", "size"}) Object page() { return null; }
  @GetMapping(value = "/options", headers = "X-Tenant-Id") Object options() { return null; }
  @DeleteMapping("/{id}") Object remove() { return null; }
}
""")
        self.assertEqual(self.check(), 14)
        self.edit("user/src/main/java/AuthUserController.java", 'params = {"current", "size"}', "params = PAGE_PARAMS")
        with self.assertRaisesRegex(AssertionError, "控制器"): self.check()

    def test_unparsed_paths_and_dynamic_parameters_fail_closed(self):
        for relative, old, new in (
                ("admin-web/apps/ai/src/services/storage.ts", "url: '/storage-settings'", "url: resolveStoragePath()"),
                ("admin-web/apps/ai/src/services/storage.ts", "segment(id)}/probes", "segment(id + suffix)}/probes"),
                ("admin-web/apps/ai/src/services/storage.ts", "${ROOT}${config.url}", "${ROOT}${config.path}"),
                ("admin-web/apps/message/src/services/message.ts", "`${PREFIX}/messages/user-messages`", "`${prefix()}/messages/user-messages`"),
                ("admin-web/apps/system/src/services/user.ts", "'/auth/manage/users', query", "pathFromCaller, query"),
                ("admin-web/apps/rag/src/services/rag.ts", "(await client.request<ApiResponse<T>>(config))", "(await client.request<ApiResponse<T>>(otherConfig))")):
            with self.subTest(new=new):
                self.setUp()
                self.edit(relative, old, new)
                with self.assertRaises(AssertionError): self.check()

    def test_unknown_request_method_or_network_expression_fails_closed(self):
        for relative, addition in (
                ("admin-web/apps/system/src/services/user.ts", "\nexport const download = () => api.download<Blob>('/auth/manage/users/export', {});\n"),
                ("admin-web/apps/ai/src/services/storage.ts", "\nexport const bypass = () => fetch('/api/ai/storage-new');\n")):
            with self.subTest(addition=addition):
                self.setUp()
                path = self.root / relative
                path.write_text(path.read_text() + addition)
                with self.assertRaises(AssertionError): self.check()

    def test_new_path_is_extracted_and_checked_against_controller_annotations(self):
        self.storage.write_text(self.storage.read_text() + "\nexport const added = () => storage({ method: 'GET', url: '/storage-new' }, {});\n")
        with self.assertRaisesRegex(AssertionError, "控制器注解"): self.check()
        self.edit("ai/src/main/java/StorageConfigurationController.java", '@GetMapping("/storage-settings")',
                  '@GetMapping("/storage-new") Object added() { return null; }\n  @GetMapping("/storage-settings")')
        self.assertEqual(self.check(), 15)

    def test_a_frontend_app_without_requests_is_a_layout_change_not_a_pass(self):
        (self.root / "admin-web/apps/rag/src/services/rag.ts").unlink()
        with self.assertRaisesRegex(AssertionError, "apps/rag"): self.check()


class NacosOrganizationTests(unittest.TestCase):
    def test_shared_model_configuration_is_retired_and_cannot_return(self):
        directory = Path(__file__).resolve().parents[1] / "nacos"
        active = {file.name: file.read_text() for file in (directory / "DEFAULT_GROUP").iterdir()}
        catalog = json.loads(read_template(directory / "catalog.json"))
        retired = json.loads((directory / "retired-dataids.json").read_text())
        self.assertNotIn("ai-model-secrets.yaml", set(active))
        self.assertNotIn("ai-model-secrets.yaml", {entry["dataId"] for entry in catalog["entries"]})
        self.assertIn({"dataId": "ai-model-secrets.yaml", "replacement": None},
                      [{"dataId": entry["dataId"], "replacement": entry["replacement"]} for entry in retired["retired"]])
        self.assertFalse((directory / "rollback-examples").exists())
        configuration.check_model_credential_scope(active, catalog, retired)

    def test_storage_connections_are_console_owned_and_old_storage_is_retired(self):
        directory = configuration.CONFIG.parent
        active = {file.name: read_template(file) for file in configuration.CONFIG.iterdir()}
        catalog = json.loads(read_template(directory / "catalog.json"))
        retired = json.loads((directory / "retired-dataids.json").read_text())
        self.assertNotIn("storage.yaml", set(active))
        self.assertNotIn("storage.yaml", {entry["dataId"] for entry in catalog["entries"]})
        self.assertIn("storage.yaml", {entry["dataId"] for entry in retired["retired"]})
        self.assertNotIn("oss", yaml_json(active["ai-spring.yaml"])["ai"])
        configuration.check_storage_credential_scope(active, catalog, retired)
        without_storage = {"retired": [entry for entry in retired["retired"] if entry["dataId"] != "storage.yaml"]}
        for changed, changed_catalog, changed_retired in (
            ({**active, "storage.yaml": "{}"}, catalog, retired),
            (active, {"entries": [*catalog["entries"], {"dataId": "storage.yaml"}]}, retired),
            (active, catalog, without_storage),
            ({**active, "ai-spring.yaml": "ai:\n  oss:\n    base-dir: old\n"}, catalog, retired),
        ):
            with self.assertRaises(AssertionError):
                configuration.check_storage_credential_scope(changed, changed_catalog, changed_retired)

    def test_agent_model_template_renders_its_google_credentials_and_optional_native_origin(self):
        source = read_template(configuration.CONFIG / "ai-agent-spring.yaml")
        template = yaml_json(source)
        self.assertIn("google", template["spring"]["ai"])
        google = template["spring"]["ai"]["google"]["genai"]
        self.assertEqual(google["api-key"], "${GITHUB_GOOGLE_API_KEY}")
        self.assertEqual(google["chat"]["model"], "${GITHUB_GOOGLE_CHAT_MODEL:gemini-3.1-flash-lite}")
        self.assertNotIn("options", google["chat"])
        self.assertEqual(template["ai"]["agent"]["google"], {"base-url": "${custom.model-google-base-url}"})
        environment = {"GITHUB_GOOGLE_API_KEY": "SYNTHETIC_GOOGLE_KEY", "GITHUB_DEEPSEEK_API_KEY": "SYNTHETIC_DEEPSEEK_KEY", "GITHUB_QWEN_API_KEY": "SYNTHETIC_QWEN_KEY",
                       "GITHUB_POSTGRESQL_AI_AGENT_USERNAME": "synthetic_agent_user", "GITHUB_POSTGRESQL_AI_AGENT_PASSWORD": "SYNTHETIC_AGENT_DB"}
        rendered = yaml_json(render_document(source, environment))
        # 第5阶段起 ai-agent 与其他服务一样有自己的库（只放 Seata AT 的 undo_log），灰度池复用主库。
        master = rendered["spring"]["datasource"]["dynamic"]["datasource"]["master"]
        self.assertTrue(master["url"].endswith("/github_dev_ai_agent?tcpKeepAlive=true"))
        self.assertEqual((master["username"], master["password"]), ("synthetic_agent_user", "SYNTHETIC_AGENT_DB"))
        self.assertEqual(rendered["spring"]["datasource"]["dynamic"]["datasource"]["gray"]["url"], "${spring.datasource.dynamic.datasource.master.url}")
        # 模型 key 只在服务进程里解析，环境文件里有直连凭据也不写进 Nacos。
        self.assertEqual(rendered["spring"]["ai"]["google"]["genai"]["api-key"], "${GITHUB_GOOGLE_API_KEY}")
        self.assertEqual(rendered["spring"]["ai"]["google"]["genai"]["chat"]["model"], "gemini-3.1-flash-lite")
        table = read_template(configuration.CONFIG / configuration.ADDRESS_TABLE)
        required = {f"GITHUB_{name}": "synthetic" for name in (
            "POSTGRESQL_HOST", "REDIS_HOST", "SEATA_HOST", "ROCKETMQ_HOST", "QDRANT_HOST", "KEYCLOAK_ISSUER_URI",
            "OPENBAO_URI", "GATEWAY_PUBLIC_URL", "ADMIN_WEB_ORIGINS")}
        self.assertEqual(yaml_json(render_document(table, required))["custom"]["model-google-base-url"], "")
        proxied = yaml_json(render_document(table, {**required, "GITHUB_GOOGLE_BASE_URL": "http://127.0.0.1:4567/gemini"}))
        self.assertEqual(proxied["custom"]["model-google-base-url"], "http://127.0.0.1:4567/gemini")

    def test_shared_model_scope_guard_rejects_reactivation_and_missing_retirement(self):
        active = {name: read_template(configuration.CONFIG / name) for name in ("ai-agent-spring.yaml", configuration.ADDRESS_TABLE)}
        catalog = {"entries": [{"dataId": "ai-agent-spring.yaml"}]}
        retired = {"retired": [{"dataId": "ai-model-secrets.yaml", "replacement": None}]}
        configuration.check_model_credential_scope(active, catalog, retired)
        with self.assertRaisesRegex(AssertionError, "历史共享模型"):
            configuration.check_model_credential_scope({**active, "ai-model-secrets.yaml": "{}"}, catalog, retired)
        altered = copy.deepcopy(catalog)
        altered["entries"].append({"dataId": "ai-model-secrets.yaml"})
        with self.assertRaisesRegex(AssertionError, "历史共享模型"):
            configuration.check_model_credential_scope(active, altered, retired)
        with self.assertRaisesRegex(AssertionError, "退役项"):
            configuration.check_model_credential_scope(active, catalog, {"retired": []})
        with self.assertRaisesRegex(AssertionError, "退役项"):
            configuration.check_model_credential_scope(active, catalog, {"retired": [
                {"dataId": "ai-model-secrets.yaml", "replacement": "ai-agent-spring.yaml"}]})

    def test_yaml_duplicate_keys_are_rejected(self):
        with self.assertRaises(ValueError):
            yaml_json("enabled: true\nenabled: false\n")

    def test_each_leaf_and_list_requires_an_adjacent_comment(self):
        check_parameter_comments("service:\n  # 毫秒超时。\n  timeout: 500\n  # 有序目标。\n  hosts: [a, b]\n")
        with self.assertRaisesRegex(AssertionError, "参数缺少说明"):
            check_parameter_comments("# 文件说明不能代替参数说明。\nservice:\n  timeout: 500\n")
        with self.assertRaisesRegex(AssertionError, "参数缺少说明"):
            check_parameter_comments("service:\n  hosts:\n    # 列表项说明不能代替完整列表语义。\n    - a\n")

    def test_fleet_security_is_the_only_cross_group_exception(self):
        self.assertEqual(configuration.import_target("optional:nacos:a.yaml?refreshEnabled=true"), ("DEFAULT_GROUP", "a.yaml"))
        self.assertEqual(configuration.import_target(
            "nacos:fleet-security-policy.yaml?group=FLEET_SECURITY&refreshEnabled=true"),
            ("FLEET_SECURITY", "fleet-security-policy.yaml"))
        with self.assertRaisesRegex(AssertionError, "分组"):
            configuration.import_target("nacos:a.yaml?group=OTHER_GROUP&refreshEnabled=true")
        header = ("# 配置分类：安全与可观测性\n# dataId：policy.yaml | group：FLEET_SECURITY | namespace：github-dev\n"
                  "# 用途：示例策略。\n# 导入服务：service。\n")
        catalog = {"namespace": "github-dev", "group": "DEFAULT_GROUP", "entries": [
            {"dataId": "policy.yaml", "group": "FLEET_SECURITY", "description": "示例策略；个人配置",
             "category": "安全与可观测性", "consumers": ["service"]}]}
        retired = {"namespace": "github-dev", "group": "DEFAULT_GROUP", "retired": []}
        check_catalog({"policy.yaml": header}, catalog, retired, {"policy.yaml": {"service"}}, {"policy.yaml": "FLEET_SECURITY"})
        with self.assertRaisesRegex(AssertionError, "分组"):
            check_catalog({"policy.yaml": header}, catalog, retired, {"policy.yaml": {"service"}}, {"policy.yaml": "DEFAULT_GROUP"})
        catalog["entries"][0]["group"] = "OTHER_GROUP"
        with self.assertRaisesRegex(AssertionError, "分组"):
            check_catalog({"policy.yaml": header}, catalog, retired, {"policy.yaml": {"service"}}, {"policy.yaml": "OTHER_GROUP"})

    def test_fleet_security_policy_template_matches_the_design(self):
        text = read_template(configuration.NACOS / "FLEET_SECURITY" / "fleet-security-policy.yaml")
        check_parameter_comments(text)
        security = yaml_json(text)["fleet"]["security"]
        # 共用的信任域（第二期起 RPC 与 HTTP 都读它）
        self.assertEqual(security["trust-domain"], "github-dev")
        # 用户上下文模式（第三期，utils 2.2.5 起读它）：上线时逐档改（off → permissive → strict，第三期计划任务 18），模板与这里一起改；
        # 写成带引号的字符串，否则 off 在 YAML 1.1 里读成布尔值、绑不到枚举
        self.assertEqual(security["user-context"], {"mode": "strict"})
        rpc = security["rpc"]
        # 模板里的 mode 就是当前发布阶段，改阶段时模板与这里一起改
        self.assertEqual(rpc["mode"], "strict")
        # rpc 下的旧信任域键第二期已从 Nacos 删掉，第三期删模板（计划取舍 18）
        self.assertNotIn("trust-domain", rpc)
        everyone = ["ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report"]
        self.assertEqual(rpc["services"], {
            # 凭事务令牌取签名的业务上下文（第三期）：只要 fleet.context
            "[com.kellen.security.oauth2.UserContextRpcService]": {
                "provider": "user", "callers": everyone, "user-context": "required", "scope": "fleet.context"},
            # 旧接口 SecurityContextRpcService（resolve）第三期计划任务 18 第 5 步已删：不登记就不可达；
            # 回到用户上下文模式 permissive 或 off 之前先把它加回（off 走的就是它，permissive 的技术故障也退回它，见 AUTH_SPEC「回滚」；
            # verify_configuration 核对模式不是 strict 时有这一行）
            "[com.kellen.rpc.user.UserRpcService]": {"provider": "user", "callers": ["message"], "user-context": "required"},
            "[com.kellen.rpc.rag.RagRetrievalRpcService]": {"provider": "rag", "callers": ["ai"], "user-context": "required"},
            "[com.kellen.rpc.memory.MemoryRetrievalRpcService]": {
                "provider": "ai-memory", "callers": ["ai-agent"], "user-context": "required"}})
        http = security["http"]
        # 运行中早已是 strict（计划取舍 18：模板跟上）
        self.assertEqual(http["mode"], "strict")
        # 令牌服务的两个端点只给登记的申请方与 dev-tools
        self.assertEqual(http["routes"]["user-tts"], {
            "service": "user", "paths": ["/internal/tts/**"], "callers": everyone + ["dev-tools"]})

    def test_catalog_rejects_missing_consumers_and_reintroduced_retired_files(self):
        templates = {"service.yaml": "# 配置分类：服务配置\n# dataId：service.yaml | group：DEFAULT_GROUP | namespace：github-dev\n# 用途：示例用途。\n# 导入服务：service。\n"}
        catalog = {"namespace": "github-dev", "group": "DEFAULT_GROUP", "entries": [
            {"dataId": "service.yaml", "description": "示例用途；个人配置", "category": "服务配置", "consumers": ["service"]}]}
        retired = {"namespace": "github-dev", "group": "DEFAULT_GROUP", "retired": [
            {"dataId": "old.yaml", "replacement": "service.yaml"}]}
        check_catalog(templates, catalog, retired, {"service.yaml": {"service"}})
        with self.assertRaisesRegex(AssertionError, "消费者说明未同步"):
            check_catalog(templates, catalog, retired, {"service.yaml": {"other"}})
        retired["retired"][0]["dataId"] = "service.yaml"
        with self.assertRaisesRegex(AssertionError, "仍在模板目录"):
            check_catalog(templates, catalog, retired, {"service.yaml": {"service"}})


class SingleProfileTests(unittest.TestCase):
    """每个服务只有一份 application-prod.yml：公共段给正常实例，canary 段（APP_ENV=prod,canary）只写灰度实例的差别；网关没有灰度实例。"""

    TAG = "${traffic.governance.canary.tag}"
    PROVIDERS = {"user", "rag", "ai-memory"}
    # 各服务的 canary 段除了注册名与泳道之外还要写什么。
    EXTRA = {
        "message": {}, "report": {},
        "user": {"dubbo": {"provider": {"tag": TAG}}},
        "rag": {"dubbo": {"provider": {"tag": TAG}}},
        "ai-memory": {"dubbo": {"provider": {"tag": TAG}}},
        "ai": {"ai": {"bootstrap": {"seed-demo-content": False}}},
        "ai-agent": {"ai": {"agent": {"registry": {"enabled": False}}, "prompts": {"sync": {"enabled": False}}}},
        "mcp": {"mcp": {"server": {"registry": {"enabled": False}}, "agent": {"registry": {"enabled": False}}}},
    }

    def documents(self, service):
        common = {"spring": {"config": {"import": ["nacos:reuse-configuration.yaml?refreshEnabled=true",
                                                   "nacos:canary.yaml?refreshEnabled=true",
                                                   "nacos:traffic-governance.yaml?refreshEnabled=true"]}}}
        if service == "gateway":
            return [common]
        section = {"spring": {"config": {"activate": {"on-profile": "canary"}},
                              "cloud": {"nacos": {"discovery": {
                                  "service": "${spring.application.name}-canary-" + self.TAG,
                                  "metadata": {"[traffic.lane]": "canary", "[canary.tag]": self.TAG}}}}}}
        return copy.deepcopy([common, {**section, **self.EXTRA[service]}])

    def check(self, service, documents):
        configuration.check_canary_profile(service, documents, self.PROVIDERS)

    def test_every_service_passes_with_its_own_canary_section(self):
        self.assertEqual(set(configuration.SERVICES), set(self.EXTRA) | {"gateway"})
        for service in configuration.SERVICES:
            with self.subTest(service=service):
                self.check(service, self.documents(service))

    def test_the_gateway_has_no_canary_section_and_the_others_must_have_one(self):
        with self.assertRaisesRegex(AssertionError, "gateway"):
            self.check("gateway", self.documents("gateway") + self.documents("message")[1:])
        with self.assertRaisesRegex(AssertionError, "message"):
            self.check("message", self.documents("message")[:1])

    def test_a_canary_provider_without_its_dubbo_tag_is_rejected(self):
        # 没有标签的提供方会被普通请求选中。
        documents = self.documents("user")
        del documents[1]["dubbo"]
        with self.assertRaisesRegex(AssertionError, "user"):
            self.check("user", documents)

    def test_a_canary_instance_never_registers_or_seeds_what_the_normal_instance_owns(self):
        for service, path in (("ai", ("ai", "bootstrap", "seed-demo-content")), ("ai-agent", ("ai", "agent", "registry", "enabled")),
                              ("ai-agent", ("ai", "prompts", "sync", "enabled")), ("mcp", ("mcp", "server", "registry", "enabled")),
                              ("mcp", ("mcp", "agent", "registry", "enabled"))):
            for value in (True, None):
                documents = self.documents(service)
                node = documents[1]
                for part in path[:-1]:
                    node = node[part]
                if value is None:
                    del node[path[-1]]
                else:
                    node[path[-1]] = value
                with self.subTest(service=service, path=path, value=value), self.assertRaisesRegex(AssertionError, service):
                    self.check(service, documents)

    def test_anything_else_in_the_canary_section_is_rejected(self):
        # 灰度实例只有身份不同，其余配置与正常实例相同，差别不许藏在这一段里。
        documents = self.documents("message")
        documents[1]["server"] = {"port": 7401}
        with self.assertRaisesRegex(AssertionError, "message"):
            self.check("message", documents)

    def test_the_rules_must_be_imported_with_refresh_and_not_as_optional(self):
        for replacement in ("nacos:canary.yaml?refreshEnabled=false", "optional:nacos:canary.yaml?refreshEnabled=true", None):
            documents = self.documents("message")
            imports = documents[0]["spring"]["config"]["import"]
            if replacement is None:
                imports.pop(1)
            else:
                imports[1] = replacement
            with self.subTest(replacement=replacement), self.assertRaisesRegex(AssertionError, "canary.yaml"):
                self.check("message", documents)

    def test_another_profile_file_or_default_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            resources = Path(directory)
            for name in ("application.yml", "application-prod.yml", "logback-spring.xml"):
                (resources / name).write_text("")
            configuration.check_profile_files(resources)
            for name in ("application-dev.yml", "application-test.yaml", "application-canary.properties"):
                (resources / name).write_text("")
                with self.subTest(name=name), self.assertRaisesRegex(AssertionError, name):
                    configuration.check_profile_files(resources)
                (resources / name).unlink()
        configuration.check_default_profile({"spring": {"profiles": {"active": "${APP_ENV:prod}"}}}, "svc/application.yml")
        for active in ("${APP_ENV:dev}", "prod", "${APP_ENV}"):
            with self.subTest(active=active), self.assertRaisesRegex(AssertionError, r"svc/application\.yml"):
                configuration.check_default_profile({"spring": {"profiles": {"active": active}}}, "svc/application.yml")


class CanaryTemplateTests(unittest.TestCase):
    """提交的灰度模板缺省没有灰度：名单和比例只从私有输入文件来，签名密钥没有缺省值。"""

    def setUp(self):
        self.source = read_template(configuration.CONFIG / configuration.CANARY_DATA_ID)

    def test_the_committed_template_passes(self):
        configuration.check_canary_template(self.source)

    def test_rules_written_into_the_repository_are_rejected(self):
        for old, new in (("services: ${GITHUB_CANARY_SERVICES:}", "services: message"),
                         ("users: ${GITHUB_CANARY_USERS:}", "users: someone"),
                         ("percent: ${GITHUB_CANARY_PERCENT:0}", "percent: 5"),
                         ("signing-key: ${GITHUB_PERSONAL_CANARY_SIGNING_KEY}", "signing-key: ${GITHUB_PERSONAL_CANARY_SIGNING_KEY:}"),
                         ("enabled: true", "enabled: 1"), ("tag: gray", "tag: stable"),
                         ("tag: gray", "tag: gray\n      routes: {}")):
            self.assertIn(old, self.source)
            with self.subTest(new=new), self.assertRaisesRegex(AssertionError, "canary.yaml"):
                configuration.check_canary_template(self.source.replace(old, new))

    def test_normal_instances_register_in_the_stable_lane(self):
        template = yaml_json(read_template(configuration.CONFIG / "traffic-governance.yaml"))
        self.assertEqual(template["spring"]["cloud"]["nacos"]["discovery"]["metadata"], {"traffic.lane": "stable"})

    def test_a_private_list_is_rendered_into_the_template(self):
        key = "A" * 43
        values = {"GITHUB_PERSONAL_CANARY_SIGNING_KEY": key, "GITHUB_CANARY_SERVICES": "message,user", "GITHUB_CANARY_USERS": "1001"}
        canary = yaml_json(render_document(self.source, values))["traffic"]["governance"]["canary"]
        # 全是数字的登录名渲染后带引号，不会读成整数。
        self.assertEqual(canary, {"enabled": True, "tag": "gray", "signing-key": key, "services": "message,user", "users": "1001",
                                  "percent": "0"})
        with self.assertRaisesRegex(ValueError, "GITHUB_PERSONAL_CANARY_SIGNING_KEY"):
            render_document(self.source, {})


class ObservabilityTemplateTests(unittest.TestCase):
    """指标与结构化日志只许出现已核准的键、类型和值：多一个输出字段就可能把正文写进日志。"""

    def setUp(self):
        self.templates = {name: read_template(configuration.CONFIG / name) for name in ("actuator.yaml", "logging.yml")}

    def rejects(self, name, path, value, message):
        document = yaml_json(self.templates[name])
        node = document
        for part in path[:-1]:
            node = node.setdefault(part, {})
        node[path[-1]] = value
        with self.subTest(name=name, path=path, value=value), self.assertRaisesRegex(AssertionError, message):
            configuration.check_observability_templates({**self.templates, name: json.dumps(document)})

    def test_the_committed_templates_pass(self):
        configuration.check_observability_templates(self.templates)

    def test_unapproved_log_output_is_rejected(self):
        include = configuration.APPROVED_STRUCTURED_INCLUDE
        for path, value in ((("extra",), "unapproved"), (("format", "file"), "logstash"), (("json", "add"), {"sensitive": "x"}),
                            (("format", "console"), ["ecs"]), (("format", "console"), "ecs"), (("json", "include"), ["@timestamp"]),
                            (("json", "include"), include + ",message"), (("json", "include"), include + ",ai_input"),
                            (("json", "context", "include"), True), (("json", "context", "include"), "false"),
                            (("json", "context", "include"), 0), (("json",), []), (("format",), "ecs"), (("ecs",), []),
                            (("ecs", "service", "version"), "unapproved"), (("ecs", "service", "environment"), ["github-dev"]),
                            (("ecs", "service", "extra"), "unapproved")):
            self.rejects("logging.yml", ("logging", "structured", *path), value, "structured logging")

    def test_model_payload_loggers_stay_off(self):
        for logger in ("org.springframework.ai.chat.model.MessageAggregator",
                       "org.springframework.ai.model.observation.ErrorLoggingObservationHandler"):
            self.rejects("logging.yml", ("logging", "level", logger), "ERROR", "Spring AI")

    def test_only_the_approved_histogram_and_endpoints_are_accepted(self):
        for distribution in ({"percentiles-histogram": {"http.server.requests": False}},
                             {"percentiles-histogram": {"http.server.requests": "true"}},
                             {"percentiles-histogram": {"http.server.requests": 1}},
                             {"percentiles-histogram": {"http.server.requests": True, "all": True}},
                             {"percentiles-histogram": {"http.server.requests": True}, "percentiles": {"all": 0.95}}):
            self.rejects("actuator.yaml", ("management", "metrics", "distribution"), distribution, "metrics")
        self.rejects("actuator.yaml", ("management", "endpoints", "web", "exposure", "include"), "health,info,prometheus,env", "端点")


class NacosCredentialTests(unittest.TestCase):
    """连 Nacos 的账号口令写在引导配置里当缺省值、同名变量可覆盖；缺省账号是缺省环境的应用账号，不能是管理员 nacos。"""

    PASSWORD = "probe-Password_0123456789"

    @staticmethod
    def profile(username, password):
        return {"custom": {"nacos-username": username, "nacos-password": password},
                "spring": {"cloud": {"nacos": {kind: {"username": "${custom.nacos-username}",
                                                      "password": "${custom.nacos-password}"}
                                               for kind in ("config", "discovery")}}}}

    def test_the_default_is_the_application_account(self):
        self.assertEqual(configuration.check_nacos_credentials(
            self.profile("${GITHUB_NACOS_USERNAME:github-dev-app}", "${GITHUB_NACOS_PASSWORD:" + self.PASSWORD + "}"),
            "svc/application-prod.yml"), ("github-dev-app", self.PASSWORD))

    def test_the_administrator_or_another_environments_account_is_rejected(self):
        for username in ("${GITHUB_NACOS_USERNAME:nacos}", "${GITHUB_NACOS_USERNAME:github-test-app}",
                         "${GITHUB_NACOS_USERNAME}", "github-dev-app"):
            with self.subTest(username=username), self.assertRaisesRegex(AssertionError, r"custom\.nacos-username"):
                configuration.check_nacos_credentials(
                    self.profile(username, "${GITHUB_NACOS_PASSWORD:" + self.PASSWORD + "}"), "svc/application-prod.yml")

    def test_a_missing_default_or_weak_password_is_rejected_without_printing_it(self):
        for password in ("${GITHUB_NACOS_PASSWORD}", "${GITHUB_NACOS_PASSWORD:}", "${GITHUB_NACOS_PASSWORD:nacos}",
                         "${GITHUB_NACOS_PASSWORD:short-Secret1}", self.PASSWORD):
            with self.subTest(password=password), self.assertRaisesRegex(AssertionError, r"custom\.nacos-password") as raised:
                configuration.check_nacos_credentials(
                    self.profile("${GITHUB_NACOS_USERNAME:github-dev-app}", password), "svc/application-prod.yml")
            self.assertNotIn("short-Secret1", str(raised.exception))
            self.assertNotIn(self.PASSWORD, str(raised.exception))

    def test_connection_blocks_must_reuse_the_profile_credentials(self):
        value = self.profile("${GITHUB_NACOS_USERNAME:github-dev-app}", "${GITHUB_NACOS_PASSWORD:" + self.PASSWORD + "}")
        value["spring"]["cloud"]["nacos"]["discovery"]["password"] = "${GITHUB_NACOS_PASSWORD}"
        with self.assertRaisesRegex(AssertionError, r"spring\.cloud\.nacos\.discovery\.password"):
            configuration.check_nacos_credentials(value, "svc/application-prod.yml")


class NacosAddressTests(unittest.TestCase):
    """连 Nacos 的地址写在引导配置里当缺省值，GITHUB_NACOS_SERVER_ADDR 可覆盖：拉下代码就能启动，换服务器不用改代码。"""

    @staticmethod
    def profile(address):
        return {"custom": {"nacos-ip": address}}

    def test_an_overridable_default_address_passes(self):
        for address in ("nacos.invalid:8848", "192.0.2.10:8848", "nacos:8848"):
            with self.subTest(address=address):
                self.assertEqual(configuration.check_nacos_address(
                    self.profile("${GITHUB_NACOS_SERVER_ADDR:" + address + "}"), "svc/application-prod.yml"), address)

    def test_an_address_without_a_default_or_without_an_override_is_rejected(self):
        for value in ("${GITHUB_NACOS_SERVER_ADDR}", "${GITHUB_NACOS_SERVER_ADDR:}", "nacos.invalid:8848",
                      "${GITHUB_NACOS_SERVER_ADDR:nacos.invalid}", "${GITHUB_NACOS_SERVER_ADDR:http://nacos.invalid:8848}"):
            with self.subTest(value=value), self.assertRaisesRegex(AssertionError, r"svc/application-prod\.yml：custom\.nacos-ip"):
                configuration.check_nacos_address(self.profile(value), "svc/application-prod.yml")

    def test_the_old_development_only_variable_is_rejected(self):
        with self.assertRaisesRegex(AssertionError, r"custom\.nacos-ip"):
            configuration.check_nacos_address(
                self.profile("${GITHUB_NACOS_DEV_SERVER_ADDR:${GITHUB_NACOS_SERVER_ADDR}}"), "svc/application-prod.yml")


class NacosNamespaceTests(unittest.TestCase):
    """命名空间就是环境名：引导配置缺省连 github-dev 这一个环境，变量可覆盖；文件里不出现别的环境名。"""

    @staticmethod
    def profile(namespace):
        return {"custom": {"namespace": namespace}}

    def test_the_default_is_the_only_environment(self):
        line = "${GITHUB_NACOS_NAMESPACE:github-dev}"
        configuration.check_nacos_namespace(self.profile(line), "namespace: " + line, "svc/application-prod.yml")

    def test_another_environment_or_a_fixed_namespace_is_rejected(self):
        for value in ("${GITHUB_NACOS_NAMESPACE:github-prod}", "${GITHUB_NACOS_NAMESPACE}",
                      "${GITHUB_NACOS_DEV_NAMESPACE:github-dev}", "github-dev"):
            with self.subTest(value=value), self.assertRaisesRegex(
                    AssertionError, r"svc/application-prod\.yml：custom\.namespace"):
                configuration.check_nacos_namespace(self.profile(value), "", "svc/application-prod.yml")

    def test_old_variables_and_other_environment_names_in_the_profile_text_are_rejected(self):
        ok = self.profile("${GITHUB_NACOS_NAMESPACE:github-dev}")
        with self.assertRaisesRegex(AssertionError, "GITHUB_NACOS_DEV_"):
            configuration.check_nacos_namespace(ok, "# 先读 GITHUB_NACOS_DEV_SERVER_ADDR", "svc/application-prod.yml")
        with self.assertRaisesRegex(AssertionError, "github-test"):
            configuration.check_nacos_namespace(ok, "# 仅在 github-test 启动时读取", "svc/application-prod.yml")
        configuration.check_nacos_namespace(ok, "# 应用账号 github-dev-app", "svc/application-prod.yml")


class BootstrapDefaultConsistencyTests(unittest.TestCase):
    """各服务连同一个 Nacos、同一个账号：缺省值逐项相同，换地址或口令时漏改的服务会被点名。"""

    @staticmethod
    def defaults(**overrides):
        values = {service: ("nacos.invalid:8848", "github-dev-app", "probe-Password_0123456789")
                  for service in ("gateway", "user", "message")}
        values.update(overrides)
        return values

    def test_identical_defaults_pass(self):
        configuration.check_bootstrap_defaults_consistent(self.defaults())

    def test_a_service_left_behind_is_named_without_printing_the_values(self):
        cases = {"Nacos 地址": ("nacos-old.invalid:8848", "github-dev-app", "probe-Password_0123456789"),
                 "口令": ("nacos.invalid:8848", "github-dev-app", "probe-Password_previous_01")}
        for name, stale in cases.items():
            with self.subTest(name=name), self.assertRaisesRegex(
                    AssertionError, rf"application-prod\.yml：{name}的缺省值不一致.*user") as raised:
                configuration.check_bootstrap_defaults_consistent(self.defaults(user=stale))
            self.assertNotIn("probe-Password", str(raised.exception))
            self.assertNotIn("nacos-old.invalid", str(raised.exception))


class ResourceServerAudienceTests(unittest.TestCase):
    """配了签发方的服务模板必须写明受众；utils 2.0.6 起漏配时回落到 github-api，但模板仍要显式写出，避免依赖缺省值。"""

    def test_templates_with_an_issuer_declare_their_audiences(self):
        templates = {file.name: read_template(file) for file in configuration.CONFIG.iterdir()}
        configuration.check_resource_server_audiences(templates)

    def test_an_issuer_without_audiences_is_reported_by_data_id(self):
        templates = {
            "ok-spring.yaml": "spring:\n  security:\n    oauth2:\n      resourceserver:\n        jwt:\n"
                              "          issuer-uri: x\n          audiences: github-api\n",
            "missing-spring.yaml": "spring:\n  security:\n    oauth2:\n      resourceserver:\n        jwt:\n"
                                   "          issuer-uri: x\n",
            "plain.yaml": "a: 1\n",
        }
        with self.assertRaisesRegex(AssertionError, r"missing-spring\.yaml"):
            configuration.check_resource_server_audiences(templates)


class RetiredKeyTests(unittest.TestCase):
    """第5阶段退役的键（自签令牌、共享密钥、服务签名与旧 OAuth 设置）不得留在模板里。"""

    def test_phase5_retired_keys_are_absent_from_the_templates(self):
        templates = {file.name: read_template(file) for group in configuration.GROUPS
                     for file in (configuration.NACOS / group).iterdir()}
        configuration.check_retired_keys(templates)

    def test_the_old_rpc_trust_domain_key_is_retired(self):
        # 第二期起各服务读共用的 fleet.security.trust-domain，rpc 下的旧键已从 Nacos 删掉（第三期计划取舍 18）
        templates = {name: "kept: 1\n" for name in configuration.RETIRED_KEYS}
        templates["fleet-security-policy.yaml"] = "fleet:\n  security:\n    rpc:\n      trust-domain: github-dev\n"
        with self.assertRaisesRegex(AssertionError, r"fleet-security-policy\.yaml:fleet\.security\.rpc\.trust-domain"):
            configuration.check_retired_keys(templates)

    def test_a_retired_key_left_in_a_template_is_reported_by_path(self):
        templates = {name: "kept: 1\n" for name in configuration.RETIRED_KEYS}
        templates["rag-spring.yaml"] = "rag:\n  engine:\n    base-url: x\n    api-key: y\n"
        with self.assertRaisesRegex(AssertionError, r"rag-spring\.yaml:rag\.engine\.api-key"):
            configuration.check_retired_keys(templates)


if __name__ == "__main__":
    unittest.main()
