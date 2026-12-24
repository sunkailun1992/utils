"""服务身份与用户上下文策略（FLEET_SECURITY）的离线核对：共用信任域、RPC 与内部 HTTP 两部分的调用方与路由（第二期计划任务 7）；
用户上下文三列与模式、user 令牌服务的调用方登记表与放行路径（第三期计划任务 9）；网关路由认得按方法拆开的长接口，
模板文件头与 catalog 同步（熔断限流计划 Task 11）。"""
import copy
import json
import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import verify_configuration as configuration
from render_nacos import render_document, yaml_json
from fleet_environment import read_template

TEMPLATE = configuration.NACOS / "FLEET_SECURITY" / "fleet-security-policy.yaml"
OAUTH2_PROPERTIES = (Path(__file__).resolve().parents[2]
                     / "src/main/java/com/kellen/security/oauth2/FleetOAuth2Properties.java")
CONTEXT = "[com.kellen.security.oauth2.UserContextRpcService]"
RAG = "[com.kellen.rpc.rag.RagRetrievalRpcService]"
USER_RPC = "[com.kellen.rpc.user.UserRpcService]"
RESOLVE = "[com.kellen.security.oauth2.SecurityContextRpcService]"

POLICY = """
fleet:
  security:
    trust-domain: github-dev
    user-context:
      mode: "off"
    rpc:
      mode: "strict"
      services:
        "[com.kellen.security.oauth2.UserContextRpcService]":
          provider: user
          callers: [ai, rag]
          user-context: required
          scope: fleet.context
        "[com.kellen.rpc.rag.RagRetrievalRpcService]":
          provider: rag
          callers: [ai]
          user-context: required
          methods:
            retrieve: {authority: "rag:retrieve"}
        "[com.kellen.rpc.user.UserRpcService]":
          provider: user
          callers: [message]
        "[com.kellen.security.oauth2.SecurityContextRpcService]":
          provider: user
          callers: [ai, rag]
    http:
      mode: "strict"
      management-callers: [prometheus, dev-tools]
      default-callers: [gateway, dev-tools]
      routes:
        ai-agent-api: {service: ai-agent, paths: ["/api/agents/**"], callers: [gateway, ai, dev-tools]}
        user-tts: {service: user, paths: ["/internal/tts/**"], callers: [ai, rag, dev-tools]}
"""

# user-spring.yaml 的 fleet.security.tts：ai 调 fleet.rpc 接口（检索），rag 只取自己的业务上下文。
TTS = """
requesters:
  ai: {audiences: [github-api], scopes: [fleet.rpc]}
  rag: {audiences: [github-api], scopes: [fleet.context]}
"""

AUDIENCES = {"ai": ["github-api"], "rag": ["github-api"], "ai-agent": ["github-ai-agent"]}


class FleetSecurityPolicyTests(unittest.TestCase):

    def policy(self, text=POLICY):
        return yaml_json(text)

    def test_valid_policy_and_the_template_pass(self):
        configuration.check_fleet_security_policy(self.policy())
        configuration.check_fleet_security_policy(yaml_json(read_template(TEMPLATE)))

    def test_shared_trust_domain_key_is_present(self):
        policy = self.policy()
        del policy["fleet"]["security"]["trust-domain"]
        with self.assertRaisesRegex(AssertionError, "fleet.security.trust-domain"):
            configuration.check_fleet_security_policy(policy)
        self.assertEqual(yaml_json(read_template(TEMPLATE))["fleet"]["security"]["trust-domain"], "github-dev")

    def test_http_policy_callers_must_be_valid_spiffe_names(self):
        for where, mutate in (
                ("management-callers", lambda http: http["management-callers"].append("Not A Service")),
                ("default-callers", lambda http: http["default-callers"].append("a/b")),
                ("routes.ai-agent-api.callers", lambda http: http["routes"]["ai-agent-api"]["callers"].append("..")),
                ("routes.ai-agent-api.service", lambda http: http["routes"]["ai-agent-api"].update(service=""))):
            policy = self.policy()
            mutate(policy["fleet"]["security"]["http"])
            with self.subTest(where=where), self.assertRaisesRegex(AssertionError, where):
                configuration.check_fleet_security_policy(policy)

    def test_http_route_names_are_unique(self):
        duplicated = POLICY + "        ai-agent-api: {service: ai, paths: [\"/x/**\"], callers: [gateway]}\n"
        with self.assertRaises(Exception):
            configuration.check_fleet_security_policy(yaml_json(duplicated))
        for reserved in ("management", "default"):
            policy = self.policy()
            policy["fleet"]["security"]["http"]["routes"][reserved] = {"service": "user", "paths": ["/x/**"], "callers": ["gateway"]}
            with self.subTest(reserved=reserved), self.assertRaisesRegex(AssertionError, reserved):
                configuration.check_fleet_security_policy(policy)

    def test_http_mode_must_be_a_quoted_known_value(self):
        policy = self.policy()
        policy["fleet"]["security"]["http"]["mode"] = False
        with self.assertRaisesRegex(AssertionError, "mode"):
            configuration.check_fleet_security_policy(policy)
        policy["fleet"]["security"]["http"]["mode"] = "stirct"
        with self.assertRaisesRegex(AssertionError, "mode"):
            configuration.check_fleet_security_policy(policy)

    def test_anonymous_probes_is_a_boolean_or_the_default_off_placeholder(self):
        """匿名探针开关：手写的布尔值、渲染器写回的 "true"/"false"、模板里缺省关的占位符；别的写法（缺省开的占位符、yes、数字）都拒绝。"""
        for good in (True, False, "true", "false", configuration.ANONYMOUS_PROBES):
            policy = self.policy()
            policy["fleet"]["security"]["http"]["anonymous-probes"] = good
            with self.subTest(good=good):
                configuration.check_fleet_security_policy(policy)
        for bad in ("True", "yes", "", 1, 0, None, "${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES:true}",
                    "${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES}"):
            policy = self.policy()
            policy["fleet"]["security"]["http"]["anonymous-probes"] = bad
            with self.subTest(bad=bad), self.assertRaisesRegex(AssertionError, "anonymous-probes"):
                configuration.check_fleet_security_policy(policy)

    def test_the_template_keeps_anonymous_probes_off_behind_a_placeholder(self):
        """模板各环境共用：开关只能是缺省关的占位符，哪个环境要开由它自己的私有环境文件给 true。"""
        self.assertEqual(configuration.ANONYMOUS_PROBES, "${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES:false}")
        template = yaml_json(read_template(TEMPLATE))
        configuration.check_anonymous_probes_template(template)
        http = template["fleet"]["security"]["http"]
        for bad in (True, False, "${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES:true}"):
            http["anonymous-probes"] = bad
            with self.subTest(bad=bad), self.assertRaisesRegex(AssertionError, "anonymous-probes"):
                configuration.check_anonymous_probes_template(template)
        del http["anonymous-probes"]
        with self.assertRaisesRegex(AssertionError, "anonymous-probes"):
            configuration.check_anonymous_probes_template(template)

    def test_rendering_gives_the_switch_off_unless_the_environment_file_turns_it_on(self):
        """私有环境文件没有这一项时渲染成 false，给了 true 才开。渲染器把占位符标量写回成带引号的字符串（与 swagger.enabled
        等既有布尔占位符一样），服务绑定时转成布尔；渲染结果要过得了策略校验。"""
        source = read_template(TEMPLATE)
        base = {"GITHUB_NACOS_NAMESPACE": "github-dev"}
        off = yaml_json(render_document(source, base))
        on = yaml_json(render_document(source, base | {"GITHUB_FLEET_HTTP_ANONYMOUS_PROBES": "true"}))
        self.assertEqual(off["fleet"]["security"]["http"]["anonymous-probes"], "false")
        self.assertEqual(on["fleet"]["security"]["http"]["anonymous-probes"], "true")
        configuration.check_fleet_security_policy(off)
        configuration.check_fleet_security_policy(on)

    def test_route_paths_must_be_absolute_patterns(self):
        policy = self.policy()
        policy["fleet"]["security"]["http"]["routes"]["ai-agent-api"]["paths"] = []
        with self.assertRaisesRegex(AssertionError, "paths"):
            configuration.check_fleet_security_policy(policy)
        policy["fleet"]["security"]["http"]["routes"]["ai-agent-api"]["paths"] = ["api/agents/**"]
        with self.assertRaisesRegex(AssertionError, "paths"):
            configuration.check_fleet_security_policy(policy)

    def test_rpc_mode_must_be_a_quoted_known_value(self):
        for bad in (False, "stirct", None):
            policy = self.policy()
            policy["fleet"]["security"]["rpc"]["mode"] = bad
            with self.subTest(bad=bad), self.assertRaisesRegex(AssertionError, r"rpc\.mode 必须是带引号"):
                configuration.check_fleet_security_policy(policy)

    def test_rpc_callers_and_providers_are_valid_spiffe_names(self):
        for where, mutate in (
                ("provider", lambda rows: rows[RAG].update(provider="Rag Service")),
                ("provider", lambda rows: rows[RAG].pop("provider")),
                ("callers", lambda rows: rows[RAG]["callers"].append("a/b")),
                ("callers", lambda rows: rows[RAG]["callers"].append("..")),
                ("callers", lambda rows: rows[RAG]["callers"].append(""))):
            policy = self.policy()
            mutate(policy["fleet"]["security"]["rpc"]["services"])
            with self.subTest(where=where), \
                    self.assertRaisesRegex(AssertionError, rf"RagRetrievalRpcService\]\.{where} 不是合法的服务身份"):
                configuration.check_fleet_security_policy(policy)

    def test_required_rows_have_known_scopes_and_non_blank_authorities(self):
        for message, mutate in (
                ("只认 required", lambda rows: rows[RAG].update({"user-context": "requried"})),
                ("scope 只许", lambda rows: rows[RAG].update(scope="fleet.all")),
                ("scope 只许", lambda rows: rows[CONTEXT].update(scope="")),
                ("缺少 authority", lambda rows: rows[RAG]["methods"].update(search={"authority": " "})),
                ("缺少 authority", lambda rows: rows[RAG]["methods"].update(search={})),
                ("缺少 authority", lambda rows: rows[RAG]["methods"].update(search=None)),
                ("没有标", lambda rows: rows[RAG].pop("user-context")),
                ("没有标", lambda rows: rows[CONTEXT].pop("user-context"))):
            policy = self.policy()
            mutate(policy["fleet"]["security"]["rpc"]["services"])
            with self.subTest(message=message), self.assertRaisesRegex(AssertionError, message):
                configuration.check_fleet_security_policy(policy)
        # 不写 scope 就是 fleet.rpc，两种范围都认；没标 required、也没写 scope 与 methods 的行照常
        policy = self.policy()
        rows = policy["fleet"]["security"]["rpc"]["services"]
        rows[RAG]["scope"] = "fleet.rpc"
        rows[USER_RPC]["user-context"] = None
        configuration.check_fleet_security_policy(policy)

    def test_user_context_mode_needs_strict_rpc_and_http(self):
        for mode in ("permissive", "strict"):
            policy = self.policy()
            policy["fleet"]["security"]["user-context"]["mode"] = mode
            configuration.check_fleet_security_policy(policy)
            for part in ("rpc", "http"):
                for relaxed_mode in ("permissive", "off"):
                    relaxed = self.policy()
                    relaxed["fleet"]["security"]["user-context"]["mode"] = mode
                    relaxed["fleet"]["security"][part]["mode"] = relaxed_mode
                    with self.subTest(mode=mode, part=part, relaxed=relaxed_mode), \
                            self.assertRaisesRegex(AssertionError, "都必须是 strict"):
                        configuration.check_fleet_security_policy(relaxed)
            missing = self.policy()
            missing["fleet"]["security"]["user-context"]["mode"] = mode
            del missing["fleet"]["security"]["http"]
            with self.subTest(mode=mode, part="没有 http 一节"), self.assertRaisesRegex(AssertionError, "都必须是 strict"):
                configuration.check_fleet_security_policy(missing)
        # off 不要求 RPC 与 HTTP 是 strict；没有 user-context 一节按 off
        policy = self.policy()
        policy["fleet"]["security"]["http"]["mode"] = "permissive"
        configuration.check_fleet_security_policy(policy)
        del policy["fleet"]["security"]["user-context"]
        configuration.check_fleet_security_policy(policy)
        for bad in (False, "stirct", None):
            policy = self.policy()
            policy["fleet"]["security"]["user-context"]["mode"] = bad
            with self.subTest(bad=bad), self.assertRaisesRegex(AssertionError, r"user-context\.mode 必须是带引号"):
                configuration.check_fleet_security_policy(policy)

    def test_below_strict_the_resolve_row_must_stay(self):
        """用户上下文模式不是 strict（off、permissive，没有这一节按 off）时，策略表必须有旧接口 SecurityContextRpcService 那一行：
        off 下资源服务器认证走它，permissive 的技术故障也退回它，表里没有的接口消费方直接拒绝发起（终审 Important 3）。"""
        for mode in ("off", "permissive", None):
            policy = self.policy()
            security = policy["fleet"]["security"]
            if mode is None:
                del security["user-context"]
            else:
                security["user-context"]["mode"] = mode
            configuration.check_fleet_security_policy(policy)
            security["rpc"]["services"][RESOLVE]["provider"] = "rag"
            with self.subTest(mode=mode, row="提供方不是 user"), self.assertRaisesRegex(AssertionError, "SecurityContextRpcService"):
                configuration.check_fleet_security_policy(policy)
            del security["rpc"]["services"][RESOLVE]
            with self.subTest(mode=mode, row="没有这一行"), self.assertRaisesRegex(AssertionError, "SecurityContextRpcService"):
                configuration.check_fleet_security_policy(policy)
        # strict 不再用它（第三期任务 18 第 5 步已从模板删掉），RPC 是 off 时也没有接口白名单
        policy = self.policy()
        policy["fleet"]["security"]["user-context"]["mode"] = "strict"
        del policy["fleet"]["security"]["rpc"]["services"][RESOLVE]
        configuration.check_fleet_security_policy(policy)
        policy = self.policy()
        policy["fleet"]["security"]["rpc"]["mode"] = "off"
        del policy["fleet"]["security"]["rpc"]["services"][RESOLVE]
        configuration.check_fleet_security_policy(policy)


class TxnTokenServiceRegistryTests(unittest.TestCase):
    """user 令牌服务的调用方登记表（user-spring.yaml 的 fleet.security.tts）与策略表推出的申请方、各服务资源服务器的受众一致；
    user-tts 路由与 user 的放行路径（计划取舍 7、21）。"""

    def setUp(self):
        self.policy = yaml_json(POLICY)
        self.tts = yaml_json(TTS)

    def check(self, policy=None, tts=None, audiences=None):
        configuration.check_tts_registry(self.policy if policy is None else policy, self.tts if tts is None else tts,
                                         AUDIENCES if audiences is None else audiences)

    def test_the_templates_pass(self):
        templates = {file.name: read_template(file) for group in configuration.GROUPS
                     for file in (configuration.NACOS / group).iterdir()}
        user = yaml_json(templates["user-spring.yaml"])
        configuration.check_tts_registry(yaml_json(templates["fleet-security-policy.yaml"]), user["fleet"]["security"]["tts"],
                                         configuration.resource_server_audiences(templates))
        configuration.check_user_permit_paths(user)

    def test_tts_registry_matches_the_policy_requesters(self):
        self.check()
        # 行的先后不影响推导：fleet.rpc 的行排在 fleet.context 的行前面，ai 照样要 fleet.rpc
        policy = copy.deepcopy(self.policy)
        rows = policy["fleet"]["security"]["rpc"]["services"]
        policy["fleet"]["security"]["rpc"]["services"] = {RAG: rows[RAG], **{key: rows[key] for key in rows if key != RAG}}
        self.assertEqual(next(iter(policy["fleet"]["security"]["rpc"]["services"])), RAG)
        self.check(policy=policy)
        for message, mutate in (
                # fleet.rpc 接口的调用方只登记了 fleet.context：申请不到
                (r"ai\.scopes 应为 \[fleet\.rpc\]", lambda tts: tts["requesters"]["ai"].update(scopes=["fleet.context"])),
                # 只取业务上下文的服务登记了 fleet.rpc：多给
                (r"rag\.scopes 应为 \[fleet\.context\]", lambda tts: tts["requesters"]["rag"].update(scopes=["fleet.rpc"])),
                (r"rag\.scopes 应为 \[fleet\.context\]",
                 lambda tts: tts["requesters"]["rag"].update(scopes=["fleet.context", "fleet.rpc"])),
                ("没有登记.*rag", lambda tts: tts["requesters"].pop("rag")),
                ("多登记.*message", lambda tts: tts["requesters"].update(
                    message={"audiences": ["github-api"], "scopes": ["fleet.rpc"]}))):
            tts = copy.deepcopy(self.tts)
            mutate(tts)
            with self.subTest(message=message), self.assertRaisesRegex(AssertionError, message):
                self.check(tts=tts)
        # 策略表把一个接口标成要求用户上下文，它的调用方没登记也报出来
        policy = copy.deepcopy(self.policy)
        policy["fleet"]["security"]["rpc"]["services"][USER_RPC]["user-context"] = "required"
        with self.assertRaisesRegex(AssertionError, "没有登记.*message"):
            self.check(policy=policy)

    def test_tts_audiences_match_each_services_resource_server(self):
        for mutate in (
                lambda tts: tts["requesters"]["ai"].update(audiences=["github-ai-agent"]),
                lambda tts: tts["requesters"]["ai"].update(audiences=[]),
                lambda tts: tts["requesters"]["rag"].update(audiences=["github-api", "github-mcp"])):
            tts = copy.deepcopy(self.tts)
            mutate(tts)
            with self.subTest(requesters=tts["requesters"]), self.assertRaisesRegex(AssertionError, "audiences"):
                self.check(tts=tts)
        # rag 没配资源服务器
        with self.assertRaisesRegex(AssertionError, r"rag\.audiences"):
            self.check(audiences={"ai": ["github-api"]})
        jwt = "spring:\n  security:\n    oauth2:\n      resourceserver:\n        jwt:\n          audiences: {}\n"
        templates = {"ai-spring.yaml": jwt.format("github-api, github-ai"), "mcp-spring.yaml": jwt.format("[github-mcp]"),
                     "gateway-spring.yaml": "spring: {}\n", "logging.yml": "logging: {}\n"}
        self.assertEqual(configuration.resource_server_audiences(templates),
                         {"ai": ["github-api", "github-ai"], "mcp": ["github-mcp"]})

    def test_user_tts_route_callers_are_the_registry_plus_dev_tools(self):
        def routes(policy):
            return policy["fleet"]["security"]["http"]["routes"]
        for message, mutate in (
                ("callers 应为", lambda policy: routes(policy)["user-tts"]["callers"].remove("dev-tools")),
                ("callers 应为", lambda policy: routes(policy)["user-tts"]["callers"].remove("rag")),
                ("callers 应为", lambda policy: routes(policy)["user-tts"]["callers"].append("gateway")),
                ("callers 应为", lambda policy: routes(policy)["user-tts"]["callers"].append("ai")),
                ("只给 user", lambda policy: routes(policy)["user-tts"].update(service="ai")),
                ("只给 user", lambda policy: routes(policy)["user-tts"].update(paths=["/internal/**"])),
                ("user-tts 缺失", lambda policy: routes(policy).pop("user-tts"))):
            policy = copy.deepcopy(self.policy)
            mutate(policy)
            with self.subTest(message=message), self.assertRaisesRegex(AssertionError, message):
                self.check(policy=policy)

    def test_user_permit_paths_keep_the_defaults_and_add_tts(self):
        # 缺省四项照 utils 的 FleetOAuth2Properties：Spring Boot 绑定列表时整体替换，所以 user 要连同缺省项写全
        java = re.search(r"permitPaths = new ArrayList<>\(List\.of\(([^)]*)\)\)", OAUTH2_PROPERTIES.read_text())
        defaults = re.findall(r'"([^"]+)"', java[1])
        self.assertEqual(list(configuration.DEFAULT_PERMIT_PATHS), defaults)

        def user(paths):
            return {"fleet": {"security": {"oauth2": {"permit-paths": paths}}}}
        configuration.check_user_permit_paths(user(defaults + ["/internal/tts/**"]))
        configuration.check_user_permit_paths(user(",".join(["/internal/tts/**"] + defaults)))
        for paths in (defaults, defaults[1:] + ["/internal/tts/**"], defaults + ["/internal/tts/**", "/api/**"],
                      defaults + ["/internal/tts/**", "/error"], None):
            with self.subTest(paths=paths), self.assertRaisesRegex(AssertionError, "permit-paths"):
                configuration.check_user_permit_paths(user(paths))


class GatewayRouteMatchingTests(unittest.TestCase):
    """网关按 Spring Cloud Gateway 的规则选路由：order 升序，断言全部满足才算。长接口按方法单独拆出路由后（熔断限流计划 Task 11），
    同一路径不同方法落到不同路由，核对时要认得 Method 断言和整段的 *。"""

    ROUTES = [
        {"id": "upload", "uri": "lb://rag", "order": 1, "predicates": ["Path=/api/rag/documents", "Method=POST"]},
        {"id": "validation", "uri": "lb://rag", "order": 2,
         "predicates": ["Path=/api/rag/documents/*/validation", "Method=POST"]},
        {"id": "rag", "uri": "lb://rag", "order": 3, "predicates": ["Path=/api/rag/**"]},
        {"id": "ai", "uri": "lb://ai", "order": 4, "predicates": ["Path=/api/**"]},
    ]

    def route(self, method, path, routes=None):
        return configuration.matching_route(path, routes or self.ROUTES, method)["id"]

    def test_a_method_route_takes_only_its_method(self):
        self.assertEqual(self.route("POST", "/api/rag/documents"), "upload")
        self.assertEqual(self.route("post", "/api/rag/documents"), "upload")
        self.assertEqual(self.route("GET", "/api/rag/documents"), "rag")
        self.assertEqual(self.route("POST", "/api/rag/documents/42"), "rag")

    def test_a_star_is_exactly_one_segment(self):
        self.assertEqual(self.route("POST", "/api/rag/documents/42/validation"), "validation")
        self.assertEqual(self.route("POST", "/api/rag/documents/42/7/validation"), "rag")
        self.assertEqual(self.route("POST", "/api/rag/documents//validation"), "rag")
        self.assertEqual(self.route("GET", "/api/ragged"), "ai")
        self.assertIsNone(configuration.matching_route("/other", self.ROUTES, "GET"))

    def test_without_a_method_every_split_must_agree(self):
        # 前端静态核对不知道请求方法：按方法拆开的路由与其余方法落到同一服务、同一下游路径才算数
        self.assertEqual(configuration.route_destination("/api/rag/documents", self.ROUTES),
                         ("lb://rag", "/api/rag/documents"))
        routes = copy.deepcopy(self.ROUTES)
        routes[0]["uri"] = "lb://ai"
        with self.assertRaisesRegex(AssertionError, "请求方法"):
            configuration.route_destination("/api/rag/documents", routes)
        self.assertEqual(configuration.route_destination("/api/rag/documents", routes, "GET"),
                         ("lb://rag", "/api/rag/documents"))
        self.assertEqual(configuration.route_destination("/api/rag/documents", routes, "POST"),
                         ("lb://ai", "/api/rag/documents"))

    def test_unknown_predicates_and_patterns_fail_instead_of_guessing(self):
        for predicate in ("Host=**.example.org", "Path=/api/{id}/x", "Path=/api/**/x", "Path=/api/x*"):
            routes = [{"id": "x", "uri": "lb://x", "order": 0, "predicates": [predicate]}]
            with self.subTest(predicate=predicate), self.assertRaisesRegex(AssertionError, "未支持"):
                configuration.route_destination("/api/1/x", routes)


class CatalogTemplateHeaderTests(unittest.TestCase):
    def test_every_template_header_matches_the_catalog(self):
        # 完整的 check() 还要九个服务仓库，核对实际导入；单仓 CI 用 catalog 自己登记的消费者，至少核对文件头（用途、导入服务）与 catalog 同步
        manifests = configuration.NACOS
        catalog = json.loads(read_template(manifests / "catalog.json"))
        retired = json.loads(read_template(manifests / "retired-dataids.json"))
        templates, groups = {}, {}
        for group in configuration.GROUPS:
            for file in sorted((manifests / group).iterdir()):
                templates[file.name] = read_template(file)
                groups[file.name] = group
        consumers = {entry["dataId"]: set(entry["consumers"]) for entry in catalog["entries"]}
        configuration.check_catalog(templates, catalog, retired, consumers, groups)


if __name__ == "__main__":
    unittest.main()
