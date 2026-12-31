"""置备逻辑：名字派生、环境参数文件、建库 SQL、RocketMQ 期望状态、Nacos 账号与授权、服务进程的环境变量。"""
import base64
import email.message
import email.utils
import hashlib
import io
import json
import os
import re
import shlex
import sys
import tempfile
import time
import unittest
import urllib.error
import urllib.parse
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
import fleet_environment
import fleet_provision as provision
from nacos_groups import GROUPS
from render_nacos import RUNTIME_ONLY, yaml_documents
from start_service import SERVICES, private_environment

SERVER = {
    "MW_ADVERTISE_HOST": "192.0.2.10", "MW_POSTGRES_PORT": "5432", "MW_REDIS_PORT": "6379", "MW_NACOS_PORT": "8848",
    "MW_ROCKETMQ_NAMESRV_PORT": "9876", "MW_SEATA_PORT": "7091", "MW_KEYCLOAK_PORT": "8443", "MW_OPENBAO_PORT": "8200",
    "MW_QDRANT_PORT": "6333", "MW_REDIS_PASSWORD": "redis-secret", "MW_NACOS_ADMIN_PASSWORD": "nacos-admin-secret",
}
# 开了分组 ai 才要的。
GATEWAY = {"MW_LITELLM_PORT": "14000", "MW_LITELLM_AGENT_SECRET": "agent-secret", "MW_LITELLM_RAG_VECTOR_SECRET": "vector-secret",
           "MW_LITELLM_CATALOG_SECRET": "catalog-secret"}
# 开了分组 monitoring 才要的。
MONITORING = {"MW_OTLP_PORT": "14318", "MW_OTLP_TOKEN": "otlp-secret", "MW_ACTUATOR_TOKEN": "actuator-secret"}
# 开了分组 engine 才要的；它离不开的 ai 另外还要 GATEWAY。
ENGINE = {"MW_RAG_ENGINE_PORT": "18091", "MW_NEO4J_BOLT_PORT": "17687", "MW_NEO4J_PASSWORD": "neo4j-secret",
          "MW_LITELLM_RAG_ENGINE_SECRET": "engine-secret", "MW_KEYCLOAK_PROMETHEUS_SECRET": "scrape-secret"}
# 开了分组 web 才要的。
WEB = {"MW_WEB_PORT": "10443"}
PLACEHOLDER = re.compile(r"\$\{(GITHUB_[A-Z0-9_]+)(?::([^{}]*))?\}")
TEMPLATES = {file.name: file.read_text(encoding="utf-8")
             for group in GROUPS for file in sorted((OPS / "nacos" / group).iterdir())}


def filled(name="github-test", **settings):
    """一份首次生成的环境参数文件的值。"""
    return provision.build_environment(name, {}, provision.derived_values(name, SERVER), settings, "0")[0]


def generated(values):
    """随机生成的那些私有值。"""
    return [values[key] for key, how, _ in provision.OWN if how.startswith("random:")]


def take_over(existing, server):
    """与 bootstrap.py env-file 一样：先照服务器参数算出派生键，再看手填的会不会被换掉。"""
    provision.check_taken_over(existing, server, provision.derived_values("github-test", server))


def certificate(content):
    """样子像 PEM 证书的一段：这里只核对指纹与张数，不解析证书内容。"""
    return ("-----BEGIN CERTIFICATE-----\n" + base64.encodebytes(content).decode("ascii") + "-----END CERTIFICATE-----\n")


class NameTests(unittest.TestCase):
    def test_names_are_spelt_exactly_as_the_rendering_side_spells_them(self):
        for name in ("github-dev", "github-test", "github-ci", "a", "prod2-eu-1", "a" * 32):
            with self.subTest(name=name):
                self.assertEqual(fleet_environment.environment_names(name), provision.environment_names(name))

    def test_both_sides_refuse_the_same_names(self):
        for name in ("", "Github-dev", "1dev", "dev-", "-dev", "dev_test", "dev.test", "a" * 33, "环境", None, 7):
            for module in (fleet_environment, provision):
                with self.subTest(name=name, module=module.__name__), self.assertRaises(ValueError):
                    module.environment_names(name)

    def test_service_list_is_the_one_the_start_script_uses(self):
        self.assertEqual(SERVICES, provision.SERVICES)
        self.assertEqual(set(SERVICES) - {"gateway"}, set(provision.DATABASE_SERVICES))

    def test_derived_names_are_the_ones_the_templates_use(self):
        names = provision.derived_names("github-ci")
        text = "\n".join(fleet_environment.apply_environment_name(template, "github-ci") for template in TEMPLATES.values())
        self.assertEqual(["github_ci_user", "github_ci_message", "github_ci_report", "github_ci_ai", "github_ci_ai_agent",
                          "github_ci_ai_memory", "github_ci_rag", "github_ci_mcp"], names["databases"])
        for database in names["databases"]:
            self.assertIn(f"/{database}?", text)
        for line in (f"dubbo-group: {names['dubboGroup']}", f"tx-service-group: {names['seataTxGroup']}",
                     f"user-account-created: {names['rocketmqTopics'][0]}",
                     f"user-account-created: {names['rocketmqConsumerGroups'][0]}",
                     f"group: {names['rocketmqProducerGroups'][0]}", f"collection-name: {names['qdrantCollection']}",
                     f"trust-domain: {names['trustDomain']}"):
            self.assertIn(line + "\n", text)

    def test_the_canary_consumer_group_is_named_after_the_tag_in_the_template(self):
        """灰度实例的消费组是正常组名加 -canary-<标签>（utils MqLaneSelector）；broker 不许自动建组，要先建好。"""
        tag = yaml_documents(TEMPLATES["canary.yaml"])[0]["traffic"]["governance"]["canary"]["tag"]
        normal, canary = provision.derived_names("github-ci")["rocketmqConsumerGroups"]
        self.assertEqual(f"{normal}-canary-{tag}", canary)


class KeyTableTests(unittest.TestCase):
    """逐键表与 ops/nacos 模板对得上：模板加了占位符而表没跟上，新环境渲染时才会发现缺键。"""

    def placeholders(self):
        found = {}
        for text in TEMPLATES.values():
            for match in PLACEHOLDER.finditer(text):
                found.setdefault(match.group(1), set()).add(match.group(2))
        self.assertGreaterEqual(len(found), 50)
        return found

    def test_every_template_placeholder_is_in_exactly_one_table(self):
        self.assertEqual(set(), set(self.placeholders()) - set(provision.KNOWN_KEYS))
        self.assertEqual(len(provision.KNOWN_KEYS), len(set(provision.KNOWN_KEYS)))

    def test_table_defaults_are_the_template_defaults(self):
        table = {key: default for key, _, default, _ in provision.DERIVED}
        table.update({key: first for key, first, _, _ in provision.EXTERNAL})
        for key, defaults in self.placeholders().items():
            if defaults != {None} and key in table:
                with self.subTest(key=key):
                    self.assertEqual({table[key]}, defaults)

    def test_external_keys_without_a_template_default_are_the_ones_the_operator_is_reminded_of(self):
        placeholders = self.placeholders()
        self.assertEqual({key for key in provision.EXTERNAL_KEYS if None in placeholders.get(key, ())},
                         {key for key, _, remind, _ in provision.EXTERNAL if remind})

    def test_runtime_secrets_go_to_the_service_whose_template_reads_them(self):
        for service in provision.SERVICES:
            found = {match.group(1) for match in PLACEHOLDER.finditer(TEMPLATES[service + "-spring.yaml"])
                     if RUNTIME_ONLY.fullmatch(match.group(1))}
            with self.subTest(service=service):
                self.assertEqual(found, set(provision.RUNTIME_KEYS.get(service, ())))

    def test_server_keys_are_all_that_derived_values_need(self):
        self.assertEqual(set(provision.DERIVED_KEYS), set(provision.derived_values("github-test", SERVER)))
        for key in SERVER:
            with self.subTest(key=key), self.assertRaisesRegex(provision.ProvisionError, key):
                provision.derived_values("github-test", dict(SERVER, **{key: ""}))

    def test_a_derived_key_of_an_optional_group_waits_for_the_group(self):
        """没开对象存储就没有它的地址：键留空，也不提醒去填。老的 .env 里还没有那个端口键，不能因此报错。"""
        key, address = "GITHUB_RUSTFS_URL", "https://192.0.2.10:18900"
        for profiles, more, expected in (("", {}, ""), ("vector,graph", {}, ""), ("storage", {"MW_RUSTFS_PORT": "18900"}, address),
                                         ("all", {"MW_RUSTFS_PORT": "18900", **GATEWAY, **MONITORING, **ENGINE, **WEB}, address)):
            with self.subTest(profiles=profiles):
                self.assertEqual(expected, provision.derived_values("github-test", dict(SERVER, MW_PROFILES=profiles, **more))[key])
        report = provision.build_environment("github-test", {}, provision.derived_values("github-test", SERVER))[1]
        self.assertNotIn(key, report.needed)
        self.assertIn(key, report.blank)
        with self.assertRaisesRegex(provision.ProvisionError, "MW_RUSTFS_PORT"):
            provision.derived_values("github-test", dict(SERVER, MW_PROFILES="storage"))

    def test_only_what_a_browser_opens_uses_the_public_name(self):
        """服务连数据库这些仍走内网地址。登录页、对象存储与后台浏览器也要打开，有公开域名就用它。"""
        server = {**SERVER, **GATEWAY, **MONITORING, **ENGINE, **WEB, "MW_RUSTFS_PORT": "18900", "MW_PROFILES": "all"}
        before = provision.derived_values("github-test", server)
        self.assertEqual(before, provision.derived_values("github-test", {**server, "MW_PUBLIC_HOST": ""}))
        after = provision.derived_values("github-test", {**server, "MW_PUBLIC_HOST": "fleet.example.test"})
        web = "https://fleet.example.test:10443"
        self.assertEqual({"GITHUB_KEYCLOAK_ISSUER_URI": "https://fleet.example.test:8443/realms/github-test",
                          "GITHUB_RUSTFS_URL": "https://fleet.example.test:18900",
                          "GITHUB_ADMIN_WEB_URL": web, "GITHUB_GATEWAY_PUBLIC_URL": web, "GITHUB_ADMIN_WEB_ORIGINS": web},
                         {key: value for key, value in after.items() if value != before[key]})


class ModelGatewayTests(unittest.TestCase):
    """开了分组 ai，服务用的模型地址、密钥与模型名都由本套的模型网关给，不再由人填。"""

    OPEN, CLOSED = {**SERVER, **GATEWAY, "MW_PROFILES": "ai"}, {**SERVER, **GATEWAY, "MW_PROFILES": "vector", "MW_QDRANT_PORT": "6333"}
    ADDRESS = "http://192.0.2.10:14000"
    TYPED_BY_HAND = {
        "GITHUB_DEEPSEEK_API_KEY": "sk-agent-secret", "GITHUB_DEEPSEEK_BASE_URL": ADDRESS + "/v1", "GITHUB_DEEPSEEK_MODEL": "deepseek-v4-flash",
        "GITHUB_QWEN_API_KEY": "sk-agent-secret", "GITHUB_QWEN_BASE_URL": ADDRESS + "/v1", "GITHUB_QWEN_CHAT_MODEL": "qwen-plus",
        "GITHUB_RAG_QWEN_API_KEY": "sk-vector-secret", "GITHUB_RAG_QWEN_BASE_URL": ADDRESS + "/v1"}
    CATALOG = {"GITHUB_AI_MODEL_CATALOG_URL": ADDRESS, "GITHUB_AI_MODEL_CATALOG_KEY": "sk-catalog-secret",
               "GITHUB_AI_MODEL_CONSOLE_URL": ADDRESS + "/ui"}

    def build(self, server, existing=None, **settings):
        existing = provision.without_closed_groups(existing or {}, server)[0]
        return provision.build_environment("github-test", existing, provision.derived_values("github-test", server), settings, "0")

    def test_the_gateway_gives_everything_but_the_google_key(self):
        values, report = self.build(self.OPEN)
        self.assertEqual({**self.TYPED_BY_HAND, **self.CATALOG}, {key: values[key] for key in (*self.TYPED_BY_HAND, *self.CATALOG)})
        self.assertEqual(["GITHUB_GOOGLE_API_KEY"], [key for key in report.needed if key.endswith("_API_KEY")])

    def test_without_the_group_they_are_filled_in_by_hand(self):
        values, report = self.build(self.CLOSED)
        self.assertEqual({""}, {values[key] for key in self.CATALOG})
        self.assertLessEqual({"GITHUB_DEEPSEEK_API_KEY", "GITHUB_QWEN_API_KEY", "GITHUB_RAG_QWEN_API_KEY"}, set(report.needed))
        self.assertEqual(set(), set(self.CATALOG) & set(report.needed))

    def test_they_follow_the_server_file_and_cannot_be_set(self):
        values = self.build(self.OPEN)[0]
        moved, report = self.build({**self.OPEN, "MW_LITELLM_PORT": "4000"}, values)
        self.assertEqual("http://192.0.2.10:4000/v1", moved["GITHUB_QWEN_BASE_URL"])
        self.assertEqual({"GITHUB_DEEPSEEK_BASE_URL", "GITHUB_QWEN_BASE_URL", "GITHUB_RAG_QWEN_BASE_URL", "GITHUB_AI_MODEL_CATALOG_URL",
                          "GITHUB_AI_MODEL_CONSOLE_URL"}, set(report.refreshed))
        self.assertEqual("typed-by-hand", self.build(self.CLOSED, GITHUB_QWEN_API_KEY="typed-by-hand")[0]["GITHUB_QWEN_API_KEY"])
        for key in self.TYPED_BY_HAND:
            with self.subTest(key=key), self.assertRaisesRegex(provision.ProvisionError, key) as caught:
                self.build(self.OPEN, **{key: "typed-by-hand"})
            self.assertNotIn("typed-by-hand", str(caught.exception))

    def test_closing_the_group_gives_the_keys_back(self):
        self.assertEqual(self.build(self.CLOSED)[0]["GITHUB_DEEPSEEK_MODEL"], "deepseek-chat")
        opened = self.build(self.OPEN)[0]
        closed, fresh = self.build(self.CLOSED, opened)[0], self.build(self.CLOSED)[0]
        self.assertEqual({key: fresh[key] for key in self.TYPED_BY_HAND}, {key: closed[key] for key in self.TYPED_BY_HAND})
        self.assertEqual(opened["GITHUB_NACOS_PASSWORD"], closed["GITHUB_NACOS_PASSWORD"])

    def closed(self, existing, **changes):
        """关掉分组再刷新一次，返回 (网关给过的那几项现在的值, 当成人填的留着的)。"""
        server = {**self.CLOSED, **changes}
        rest, kept = provision.without_closed_groups(existing, server)
        values = provision.build_environment("github-test", rest, provision.derived_values("github-test", server), {}, "0")[0]
        return {key: values[key] for key in self.TYPED_BY_HAND}, kept

    def test_what_is_typed_while_closing_stays_and_the_rest_goes_back(self):
        """关掉的同时填了自己的上游密钥：别的照样退回，不然这把密钥会发到关掉的网关去。留着的点名，免得认错。"""
        fresh, opened = self.closed({})[0], self.build(self.OPEN)[0]
        for typed in ({"GITHUB_QWEN_API_KEY": "own-key"}, {"GITHUB_RAG_QWEN_BASE_URL": "https://own.example/v1"},
                      {"GITHUB_DEEPSEEK_API_KEY": "own-key", "GITHUB_DEEPSEEK_MODEL": "own-model"}):
            with self.subTest(typed=list(typed)):
                self.assertEqual(({**fresh, **typed}, list(typed)), self.closed({**opened, **typed}))

    def test_closing_the_group_can_go_with_other_changes(self):
        """同一次里还换了主机、端口或访问密钥，或者把网关的键从 .env 里删了：地址按上次刷新时的认。"""
        fresh, opened = self.closed({})[0], self.build(self.OPEN)[0]
        for changes in ({"MW_ADVERTISE_HOST": "192.0.2.99"}, {"MW_LITELLM_PORT": "4000"}):
            with self.subTest(changes=list(changes)):
                self.assertEqual((fresh, []), self.closed(opened, **changes))
        # 访问密钥对不上了，认不出是谁的，留着并点名；地址照样退回官方的。
        keys = {key: opened[key] for key in self.TYPED_BY_HAND if key.endswith("_API_KEY")}
        for title, value in (("换了访问密钥", "another-secret"), ("从 .env 里删了", "")):
            with self.subTest(title):
                self.assertEqual(({**fresh, **keys}, list(keys)), self.closed(opened, **dict.fromkeys(GATEWAY, value)))

    def test_values_typed_by_hand_stay_when_the_group_was_never_on(self):
        """自己另起过一个模型网关，填的碰巧与这里给的一样。"""
        existing = {**self.build(self.CLOSED)[0], **self.TYPED_BY_HAND}
        self.assertEqual((self.TYPED_BY_HAND, []), self.closed(existing))

    def test_what_was_typed_by_hand_is_not_lost_when_the_group_opens(self):
        """手填的上游密钥与接口地址会换成网关给的：和 .env 里对应的不一样就停下，只点名，不带出内容。"""
        own = {"GITHUB_DEEPSEEK_API_KEY": "own-deepseek-key", "GITHUB_DEEPSEEK_BASE_URL": "https://own.example/v1",
               "GITHUB_QWEN_API_KEY": "own-qwen-key", "GITHUB_RAG_QWEN_API_KEY": "own-rag-key"}
        existing = {**self.build(self.CLOSED)[0], **own}
        copied = {"MW_DEEPSEEK_API_KEY": "own-deepseek-key", "MW_DEEPSEEK_BASE_URL": "https://own.example/v1", "MW_QWEN_API_KEY": "own-qwen-key"}
        for title, server, named in (
                ("还没抄", {}, set(own)),
                (".env 里是以前的", dict.fromkeys(copied, "older"), set(own)),
                ("两处的千问密钥不是同一把", copied, {"GITHUB_RAG_QWEN_API_KEY"})):
            with self.subTest(title):
                with self.assertRaises(provision.ProvisionError) as caught:
                    take_over(existing, {**self.OPEN, **server})
                message = str(caught.exception)
                self.assertEqual(named, set(re.findall(r"GITHUB_[A-Z_]+", message)))
                self.assertEqual({provision.TAKEN_OVER[key] for key in named}, set(re.findall(r"MW_[A-Z_]+", message)))
                self.assertNotRegex(message, "own|older")
        for title, existing, server in (
                ("抄过了，不要的清空了", {**existing, "GITHUB_RAG_QWEN_API_KEY": ""}, {**self.OPEN, **copied}),
                ("没开分组", existing, self.CLOSED),
                ("上次就开着，文件里的是网关给的", self.build(self.OPEN)[0], {**self.OPEN, "MW_LITELLM_AGENT_SECRET": "rotated"}),
                ("自己没填过，.env 里换了地域", self.build(self.CLOSED)[0], {**self.OPEN, "MW_QWEN_BASE_URL": "https://abroad.example/v1"}),
                ("第一次装", {}, self.OPEN)):
            with self.subTest(title):
                take_over(existing, server)

    def test_everything_taken_over_has_a_place_to_copy_it_to(self):
        """两边的缺省也要一样：不然没动过的人开了分组，请求就换了一个入口。"""
        taken = {key: provision.TAKEN_OVER[key] for key, _ in provision.SUPPLIED["ai"] if key in provision.TAKEN_OVER}
        self.assertEqual({key for key in self.TYPED_BY_HAND if not key.endswith("_MODEL")}, set(taken))
        first = {key: value for key, value, _, _ in provision.EXTERNAL}
        for host in ("linux", "nas"):
            sample = (OPS / "compose/middleware/hosts" / (host + ".env.example")).read_text(encoding="utf-8")
            for key, target in taken.items():
                with self.subTest(host=host, key=key):
                    self.assertIn("\n{}={}\n".format(target, first[key]), sample)

    def test_a_server_file_from_before_the_group_existed_is_fine(self):
        values = filled()
        self.assertEqual((values, []), provision.without_closed_groups(values, SERVER))
        with self.assertRaisesRegex(provision.ProvisionError, "MW_LITELLM_PORT"):
            provision.derived_values("github-test", dict(SERVER, MW_PROFILES="ai"))

    def test_the_file_says_which_keys_the_gateway_fills_in(self):
        lines = provision.environment_text("github-test", self.build(self.CLOSED)[0]).splitlines()
        for key in self.TYPED_BY_HAND:
            index, = [number for number, line in enumerate(lines) if line.startswith(key + "=")]
            with self.subTest(key=key):
                self.assertIn("分组 ai", lines[index - 1])


class MonitoringTests(unittest.TestCase):
    """开了分组 monitoring，服务把链路报到哪里、管理端点的运维令牌是什么，都由它给。"""

    OPEN, CLOSED = {**SERVER, **MONITORING, "MW_PROFILES": "monitoring"}, {**SERVER, **MONITORING, "MW_PROFILES": ""}
    GIVEN = {"GITHUB_OTLP_URL": "http://192.0.2.10:14318", "GITHUB_OTLP_TOKEN": "otlp-secret", "GITHUB_ACTUATOR_TOKEN": "actuator-secret"}

    def build(self, server, existing=None):
        existing = provision.without_closed_groups(existing or {}, server)[0]
        return provision.build_environment("github-test", existing, provision.derived_values("github-test", server), {}, "0")

    def test_the_group_gives_the_collector_and_the_token_of_the_management_endpoints(self):
        """运维令牌两头要一样：服务从 Nacos 的 actuator.yaml 拿它核对，Prometheus 拿它去抓。"""
        opened = self.build(self.OPEN)[0]
        self.assertEqual(self.GIVEN, {key: opened[key] for key in self.GIVEN})
        closed, report = self.build(self.CLOSED, opened)
        self.assertEqual({""}, {closed[key] for key in self.GIVEN})
        self.assertEqual(set(), set(self.GIVEN) & set(report.needed))

    def test_a_token_typed_before_is_not_replaced_silently(self):
        """换掉它，拿着旧令牌的脚本就进不去了。抄到 .env 就接着用同一个。"""
        typed = {**self.build(self.CLOSED)[0], "GITHUB_ACTUATOR_TOKEN": "typed-by-hand"}
        with self.assertRaises(provision.ProvisionError) as caught:
            take_over(typed, self.OPEN)
        self.assertIn("GITHUB_ACTUATOR_TOKEN（MW_ACTUATOR_TOKEN）", str(caught.exception))
        self.assertNotIn("typed-by-hand", str(caught.exception))
        take_over(typed, {**self.OPEN, "MW_ACTUATOR_TOKEN": "typed-by-hand"})
        for host in ("linux", "nas"):
            sample = (OPS / "compose/middleware/hosts" / (host + ".env.example")).read_text(encoding="utf-8")
            self.assertIn("\nMW_ACTUATOR_TOKEN= # generate:password\n", sample)


class EngineTests(unittest.TestCase):
    """开了分组 engine，rag 连哪个引擎、引擎自己要的地址与密钥，都由这台机器给，不再由人填。"""

    OPEN = {**SERVER, **GATEWAY, **ENGINE, "MW_PROFILES": "vector,graph,ai,engine"}
    CLOSED = {**OPEN, "MW_PROFILES": "vector,graph,ai"}
    TYPED_BY_HAND = {"GITHUB_RAG_ENGINE_URL": "https://192.0.2.10:18091", "GITHUB_RAG_HYBRID_WRITE_ENABLED": "true"}
    ITS_OWN = {"GITHUB_NEO4J_URL": "bolt://192.0.2.10:17687", "GITHUB_NEO4J_PASSWORD": "neo4j-secret",
               "GITHUB_RAG_ENGINE_MODEL_KEY": "sk-engine-secret"}
    SCRAPE = "GITHUB_KEYCLOAK_PROMETHEUS_CLIENT_SECRET"

    def build(self, server, existing=None, **settings):
        existing = provision.without_closed_groups(existing or {}, server)[0]
        return provision.build_environment("github-test", existing, provision.derived_values("github-test", server), settings, "0")

    def test_it_reads_from_three_other_groups(self):
        """向量库、图库、模型网关少一个，引擎起得来却什么都查不出：写分组的时候就说。"""
        self.assertEqual(["vector", "graph", "ai", "engine"], provision.chosen_groups("engine,ai,graph,vector"))
        for given, missing in (("engine", "vector、graph、ai"), ("engine,vector,ai", "graph"), ("engine,graph", "vector、ai")):
            with self.subTest(given=given), self.assertRaises(provision.ProvisionError) as caught:
                provision.chosen_groups(given)
            self.assertIn(f"engine 要和 {missing} 一起开", str(caught.exception))

    def test_the_group_gives_rag_its_engine_and_the_engine_its_connections(self):
        opened, report = self.build(self.OPEN)
        expected = {**self.TYPED_BY_HAND, **self.ITS_OWN, self.SCRAPE: "scrape-secret"}
        self.assertEqual(expected, {key: opened[key] for key in expected})
        self.assertEqual(set(), set(expected) & {*report.needed, *report.blank, *report.generated})
        # 引擎与 OCR 之间的密钥两头都在这里，随机生成一次，开关分组都不变。
        self.assertRegex(opened["GITHUB_RAG_OCR_KEY"], r"\A[A-Za-z0-9]{32}\Z")
        closed, report = self.build(self.CLOSED, opened)
        self.assertEqual({"GITHUB_RAG_ENGINE_URL": "", "GITHUB_RAG_HYBRID_WRITE_ENABLED": "false"}, {key: closed[key] for key in self.TYPED_BY_HAND})
        self.assertEqual({""}, {closed[key] for key in self.ITS_OWN})
        self.assertEqual(set(), set(expected) & set(report.needed))
        self.assertEqual(opened["GITHUB_RAG_OCR_KEY"], closed["GITHUB_RAG_OCR_KEY"])

    def test_prometheus_and_keycloak_hold_the_same_secret(self):
        """Prometheus 抓引擎要先向 Keycloak 取令牌。它那一份由 .env 给，Keycloak 的由这份文件给；没开分组时谁也不用，各环境自己生成。"""
        alone, report = self.build(self.CLOSED)
        self.assertRegex(alone[self.SCRAPE], r"\A[A-Za-z0-9]{32}\Z")
        self.assertIn(self.SCRAPE, report.generated)
        opened, report = self.build(self.OPEN, alone)
        self.assertEqual("scrape-secret", opened[self.SCRAPE])
        self.assertIn(self.SCRAPE, report.refreshed)
        self.assertEqual("rotated", self.build({**self.OPEN, "MW_KEYCLOAK_PROMETHEUS_SECRET": "rotated"}, opened)[0][self.SCRAPE])
        closed, report = self.build(self.CLOSED, opened)
        self.assertNotIn(closed[self.SCRAPE], ("", "scrape-secret"))
        self.assertIn(self.SCRAPE, report.generated)

    def test_what_the_group_gives_cannot_be_set(self):
        for key in (*self.TYPED_BY_HAND, self.SCRAPE):
            with self.subTest(key=key), self.assertRaisesRegex(provision.ProvisionError, key) as caught:
                self.build(self.OPEN, **{key: "typed-by-hand"})
            self.assertNotIn("typed-by-hand", str(caught.exception))
            self.assertEqual("typed-by-hand", self.build(self.CLOSED, **{key: "typed-by-hand"})[0][key])

    def test_an_engine_of_ones_own_stays_as_long_as_the_group_is_off(self):
        """引擎可以自己另起在别处：没开分组就不动人填的地址。关掉分组的同时填了别处的，也留着并点名。"""
        own = {"GITHUB_RAG_ENGINE_URL": "https://engine.example.test:18091"}
        self.assertEqual(own["GITHUB_RAG_ENGINE_URL"], self.build(self.CLOSED, {**self.build(self.CLOSED)[0], **own})[0]["GITHUB_RAG_ENGINE_URL"])
        rest, kept = provision.without_closed_groups({**self.build(self.OPEN)[0], **own, self.SCRAPE: "own-secret"}, self.CLOSED)
        self.assertEqual({"GITHUB_RAG_ENGINE_URL", self.SCRAPE}, set(kept))
        self.assertEqual("own-secret", rest[self.SCRAPE])

    def test_an_engine_elsewhere_is_not_replaced_when_the_group_opens(self):
        """ARM 的机器用不了自带的引擎，只能连别处的；写着 all 重跑，不能先换掉填好的地址再说架构不对。它没有地方可抄，只有换和不换两条路。"""
        own = "https://engine.example.test:18091"
        typed = {**self.build(self.CLOSED)[0], "GITHUB_RAG_ENGINE_URL": own, "GITHUB_RAG_HYBRID_WRITE_ENABLED": "true"}
        with self.assertRaises(provision.ProvisionError) as caught:
            take_over(typed, self.OPEN)
        message = str(caught.exception)
        self.assertEqual(({"GITHUB_RAG_ENGINE_URL"}, {"MW_PROFILES"}),
                         (set(re.findall(r"GITHUB_[A-Z_]+", message)), set(re.findall(r"MW_[A-Z_]+", message))))
        self.assertNotIn(own, message)
        moved = self.build({**self.OPEN, "MW_ADVERTISE_HOST": "192.0.2.99"})[0]
        for title, existing in (("清空了", {**typed, "GITHUB_RAG_ENGINE_URL": ""}), ("填的就是这台机器上的", {**typed, **self.TYPED_BY_HAND}),
                                ("上次就开着，这次换了主机", moved), ("第一次装", {})):
            with self.subTest(title):
                take_over(existing, self.OPEN)

    def test_the_file_says_which_keys_the_engine_fills_in(self):
        lines = provision.environment_text("github-test", self.build(self.CLOSED)[0]).splitlines()
        for key in (*self.TYPED_BY_HAND, self.SCRAPE):
            index, = [number for number, line in enumerate(lines) if line.startswith(key + "=")]
            with self.subTest(key=key):
                self.assertIn("分组 engine", lines[index - 1])


class WebTests(unittest.TestCase):
    """开了分组 web，浏览器只打开管理后台：网关对外的地址与管理台的来源都是它，不再由人填。"""

    OPEN, CLOSED = {**SERVER, **WEB, "MW_PROFILES": "web"}, {**SERVER, **WEB, "MW_PROFILES": ""}
    ITS_OWN, GIVEN = "GITHUB_ADMIN_WEB_URL", ("GITHUB_GATEWAY_PUBLIC_URL", "GITHUB_ADMIN_WEB_ORIGINS")

    def build(self, server, existing=None, **settings):
        existing = provision.without_closed_groups(existing or {}, server)[0]
        return provision.build_environment("github-test", existing, provision.derived_values("github-test", server), settings, "0")

    def test_the_addresses_are_spelt_the_way_browsers_send_them(self):
        """浏览器把主机名一律变成小写，也不带缺省端口；网关核对来源、Keycloak 核对回调都是逐字比对。"""
        for changes, address in (({}, "https://192.0.2.10:10443"), ({"MW_WEB_PORT": "443"}, "https://192.0.2.10"),
                                 ({"MW_WEB_PORT": "8443"}, "https://192.0.2.10:8443"),
                                 ({"MW_ADVERTISE_HOST": "DiskStation"}, "https://diskstation:10443"),
                                 ({"MW_PUBLIC_HOST": "fleet.example.test", "MW_WEB_PORT": "443"}, "https://fleet.example.test")):
            with self.subTest(changes=changes):
                values, report = self.build({**self.OPEN, **changes})
                self.assertEqual({address}, {values[key] for key in (self.ITS_OWN, *self.GIVEN)})
                self.assertEqual(set(), {self.ITS_OWN, *self.GIVEN} & {*report.needed, *report.blank})

    def test_closing_the_group_asks_for_the_addresses_again(self):
        closed, report = self.build(self.CLOSED, self.build(self.OPEN)[0])
        self.assertEqual({""}, {closed[key] for key in (self.ITS_OWN, *self.GIVEN)})
        self.assertLessEqual(set(self.GIVEN), set(report.needed))
        self.assertNotIn(self.ITS_OWN, report.needed)

    def test_the_addresses_cannot_be_set_and_need_the_port(self):
        for key in self.GIVEN:
            with self.subTest(key=key), self.assertRaisesRegex(provision.ProvisionError, key) as caught:
                self.build(self.OPEN, **{key: "https://typed.example.test"})
            self.assertNotIn("typed.example.test", str(caught.exception))
        with self.assertRaisesRegex(provision.ProvisionError, "MW_WEB_PORT"):
            provision.derived_values("github-test", dict(SERVER, MW_PROFILES="web"))

    def test_an_entrance_of_ones_own_is_not_replaced_silently(self):
        """换掉它，登录回调就登记到别处去了。一键安装替人填的那个不算手填的，同一次里换了主机也认得出来。"""
        before = self.build(self.CLOSED)[0]
        own = {**before, "GITHUB_GATEWAY_PUBLIC_URL": "https://app.example.test", "GITHUB_ADMIN_WEB_ORIGINS": "https://admin.example.test"}
        with self.assertRaises(provision.ProvisionError) as caught:
            take_over(own, self.OPEN)
        message = str(caught.exception)
        self.assertEqual((set(self.GIVEN), {"MW_PROFILES"}),
                         (set(re.findall(r"GITHUB_[A-Z_]+", message)), set(re.findall(r"MW_[A-Z_]+", message))))
        self.assertNotIn("example.test", message)
        typed = {title: {**before, **dict.fromkeys(self.GIVEN, address)}
                 for title, address in (("后台", "https://192.0.2.10:10443"), ("替人填的", provision.gateway_address("192.0.2.10")))}
        for title, existing, server in (
                ("第一次装", {}, self.OPEN), ("清空了", before, self.OPEN), ("填的就是后台", typed["后台"], self.OPEN),
                ("替人填的", typed["替人填的"], self.OPEN),
                ("以前替人填的，照着主机名的大小写", {**before, "GITHUB_POSTGRESQL_HOST": "DiskStation", **dict.fromkeys(self.GIVEN, "http://DiskStation:7100")},
                 {**self.OPEN, "MW_ADVERTISE_HOST": "DiskStation"}),
                ("替人填的，还换了主机", typed["替人填的"], {**self.OPEN, "MW_ADVERTISE_HOST": "192.0.2.99"}),
                ("上次就开着，这次换了端口", self.build(self.OPEN)[0], {**self.OPEN, "MW_WEB_PORT": "443"})):
            with self.subTest(title):
                take_over(existing, server)

    def test_the_file_says_which_keys_the_group_fills_in(self):
        lines = provision.environment_text("github-test", self.build(self.CLOSED)[0]).splitlines()
        for key in self.GIVEN:
            index, = [number for number, line in enumerate(lines) if line.startswith(key + "=")]
            with self.subTest(key=key):
                self.assertIn("分组 web", lines[index - 1])


class EnvironmentFileTests(unittest.TestCase):
    def test_first_file_reads_back_and_a_second_run_changes_nothing(self):
        values = filled()
        text = provision.environment_text("github-test", values)
        self.assertEqual(dict(values), dict(provision.parse_environment(text)))
        again, report = provision.build_environment("github-test", provision.parse_environment(text),
                                                    provision.derived_values("github-test", SERVER))
        self.assertEqual(text, provision.environment_text("github-test", again, text))
        self.assertEqual(([], []), (report.refreshed, report.generated))

    def test_two_environments_never_share_generated_values(self):
        first, second = generated(filled("github-dev")), generated(filled("github-test"))
        self.assertEqual(len(first) * 2, len(set(first) | set(second)))

    def test_a_new_address_refreshes_derived_keys_and_nothing_else(self):
        text = provision.environment_text("github-test", filled()).replace("# 含私有值", "# 自己写的备注\n# 含私有值", 1)
        text += "GITHUB_LOCAL_NOTE='表外的 键'\n"
        moved = dict(SERVER, MW_ADVERTISE_HOST="mw.example.test", MW_POSTGRES_PORT="15432")
        after, report = provision.build_environment("github-test", provision.parse_environment(text),
                                                    provision.derived_values("github-test", moved))
        updated = provision.environment_text("github-test", after, text)
        self.assertEqual(len(text.splitlines()), len(updated.splitlines()))
        changed = [new.partition("=")[0] for old, new in zip(text.splitlines(), updated.splitlines()) if old != new]
        self.assertEqual(sorted(report.refreshed), sorted(changed))
        self.assertLessEqual(set(changed), set(provision.DERIVED_KEYS))
        self.assertEqual([], report.generated)
        values = provision.parse_environment(updated)
        self.assertEqual("https://mw.example.test:8443/realms/github-test", values["GITHUB_KEYCLOAK_ISSUER_URI"])
        self.assertEqual(("mw.example.test", "15432"), (values["GITHUB_POSTGRESQL_HOST"], values["GITHUB_POSTGRESQL_PORT"]))

    def test_a_cleared_secret_is_generated_again_and_a_missing_key_is_appended(self):
        before = filled()
        lines = provision.environment_text("github-test", before).splitlines()
        lines = ["GITHUB_NACOS_PASSWORD=" if line.startswith("GITHUB_NACOS_PASSWORD=") else line
                 for line in lines if not line.startswith("GITHUB_ROCKETMQ_USER_SECRET_KEY=")]
        text = "\n".join(lines) + "\n"
        after, report = provision.build_environment("github-test", provision.parse_environment(text),
                                                    provision.derived_values("github-test", SERVER))
        self.assertEqual({"GITHUB_NACOS_PASSWORD", "GITHUB_ROCKETMQ_USER_SECRET_KEY"}, set(report.generated))
        self.assertNotEqual(before["GITHUB_NACOS_PASSWORD"], after["GITHUB_NACOS_PASSWORD"])
        self.assertEqual(before["GITHUB_POSTGRESQL_USER_PASSWORD"], after["GITHUB_POSTGRESQL_USER_PASSWORD"])
        updated = provision.environment_text("github-test", after, text)
        self.assertTrue(updated.splitlines()[-1].startswith("GITHUB_ROCKETMQ_USER_SECRET_KEY="))
        self.assertEqual(dict(after), dict(provision.parse_environment(updated)))

    def test_operator_input_is_kept_until_it_is_set_again(self):
        text = provision.environment_text("github-test", filled(GITHUB_DEEPSEEK_MODEL="own-model"))
        existing, derived = provision.parse_environment(text), provision.derived_values("github-test", SERVER)
        self.assertEqual("own-model", provision.build_environment("github-test", existing, derived)[0]["GITHUB_DEEPSEEK_MODEL"])
        changed = provision.build_environment("github-test", existing, derived, {"GITHUB_DEEPSEEK_MODEL": "other"})[0]
        self.assertEqual("other", changed["GITHUB_DEEPSEEK_MODEL"])

    def test_a_file_of_another_environment_is_never_rewritten(self):
        with self.assertRaisesRegex(provision.ProvisionError, "不属于 github-test"):
            provision.build_environment("github-test", filled("github-dev"), provision.derived_values("github-test", SERVER))

    def test_reports_name_keys_and_never_values(self):
        values, report = provision.build_environment("github-test", {}, provision.derived_values("github-test", SERVER))
        text = "\n".join(provision.report_lines(Path("/x/github-test.env"), True, True, report))
        self.assertIn("GITHUB_NACOS_PASSWORD", text)
        self.assertIn("GITHUB_GATEWAY_PUBLIC_URL", text)
        for value in generated(values) + [SERVER["MW_REDIS_PASSWORD"], SERVER["MW_NACOS_ADMIN_PASSWORD"], SERVER["MW_ADVERTISE_HOST"]]:
            self.assertNotIn(value, text)
        self.assertIn("GITHUB_REDIS_DATABASE", report.needed)
        self.assertIn("GITHUB_ACTUATOR_TOKEN", report.blank)

    def test_redis_database_must_be_a_number(self):
        with self.assertRaises(provision.ProvisionError):
            filled(GITHUB_REDIS_DATABASE="first")

    def test_the_report_says_where_the_empty_keys_are_explained(self):
        report = provision.build_environment("github-test", {}, provision.derived_values("github-test", SERVER), {}, "0")[1]
        lines = [line for line in provision.report_lines("x.env", True, True, report) if "GITHUB_GOOGLE_API_KEY" in line]
        self.assertEqual(1, len(lines))
        self.assertIn("README.adjust.md", lines[0])

    def test_storage_addresses_are_checked_before_ai_reads_them(self):
        """写错一个，ai 整个起不来，要等到重启那一刻才发现。规则与 ai 的 StorageValidation.origin 相同。"""
        key = "GITHUB_AI_STORAGE_ALLOWED_ORIGINS"
        for good in ("", "https://s3.example.test", "http://192.0.2.7:9000, https://s3.example.test:443/"):
            with self.subTest(good=good):
                self.assertEqual(good, filled(**{key: good})[key])
        for wrong in ("s3.example.test:9000", "ftp://s3.example.test", "https://", "https://s3.example.test/files",
                      "https://someone@s3.example.test", "https://s3.example.test?x=1", "https://s3.example.test:70000",
                      "https://s3.example.test:0", "https://s3.example.test;https://other.example.test"):
            with self.subTest(wrong=wrong), self.assertRaisesRegex(provision.ProvisionError, key):
                filled(**{key: wrong})

    def test_generated_values_have_the_length_their_readers_require(self):
        self.assertRegex(provision.random_value("password"), r"\A[A-Za-z0-9]{32}\Z")
        # Nacos 要求令牌密钥的原文不少于 32 字节。
        self.assertEqual(32, len(base64.b64decode(provision.random_value("base64"), validate=True)))
        self.assertRegex(provision.random_value("hex"), r"\A[0-9a-f]{64}\Z")
        signing_key = provision.random_value("base64url")
        self.assertRegex(signing_key, r"\A[A-Za-z0-9_-]{43}\Z")
        self.assertEqual(32, len(base64.urlsafe_b64decode(signing_key + "=")))
        with self.assertRaises(provision.ProvisionError):
            provision.random_value("uuid")


class PrivateFileTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def write(self, text, mode=0o600):
        path = self.root / "x.env"
        path.write_text(text, encoding="utf-8")
        path.chmod(mode)
        return path

    def test_values_are_read_the_way_the_other_scripts_read_them(self):
        values = filled(GITHUB_MYBATIS_LICENSE="a b#c$d'e\"f\\g", GITHUB_MYBATIS_GRANT="授权 人")
        path = self.write(provision.environment_text("github-test", values))
        self.assertEqual(dict(values), private_environment(path))
        path = self.write("# 注释\n\nGITHUB_A=plain\nGITHUB_B='带 空格 $x'\nGITHUB_C=\"# 不是注释\"\nGITHUB_D=\n")
        self.assertEqual(private_environment(path), dict(provision.read_environment(path)))

    def test_what_the_other_scripts_refuse_is_refused_here_too_without_showing_the_value(self):
        for line in ("MW_A=secret-value", "GITHUB_A", "GITHUB_A=secret-value two", "GITHUB_A='secret-value", "GITHUB-A=secret-value"):
            path = self.write(line + "\n")
            with self.subTest(line=line):
                with self.assertRaises(ValueError):
                    private_environment(path)
                with self.assertRaises(provision.ProvisionError) as caught:
                    provision.read_environment(path)
                self.assertNotIn("secret-value", str(caught.exception))
                self.assertIsNone(caught.exception.__cause__)

    def test_only_a_private_regular_file_of_this_environment_is_read(self):
        text = provision.environment_text("github-test", filled())
        path = self.write(text)
        self.assertEqual("github-test", provision.read_environment(path, "github-test")["GITHUB_NACOS_NAMESPACE"])
        with self.assertRaisesRegex(provision.ProvisionError, "github-dev"):
            provision.read_environment(path, "github-dev")
        with self.assertRaisesRegex(provision.ProvisionError, "旧键"):
            provision.read_environment(self.write(text + "GITHUB_NACOS_DEV_NAMESPACE=github-test\n"), "github-test")
        with self.assertRaisesRegex(provision.ProvisionError, "0600"):
            provision.read_environment(self.write(text, 0o640), "github-test")
        link = self.root / "link.env"
        link.symlink_to(self.write(text))
        with self.assertRaises(provision.ProvisionError):
            provision.read_environment(link, "github-test")

    def test_private_files_are_replaced_whole_and_only_when_they_change(self):
        path = self.root / "new" / "a.env"
        self.assertTrue(provision.write_private(path, "GITHUB_A=1\n"))
        self.assertEqual(0o600, path.stat().st_mode & 0o777)
        self.assertFalse(provision.write_private(path, "GITHUB_A=1\n"))
        path.chmod(0o644)
        self.assertFalse(provision.write_private(path, "GITHUB_A=1\n"))
        self.assertEqual(0o600, path.stat().st_mode & 0o777)
        self.assertTrue(provision.write_private(path, "GITHUB_A=2\n"))
        self.assertEqual(["a.env"], os.listdir(path.parent))
        link = self.root / "link.env"
        link.symlink_to(path)
        with self.assertRaises(provision.ProvisionError):
            provision.write_private(link, "GITHUB_A=3\n")
        self.assertEqual("GITHUB_A=2\n", path.read_text())


class SettingTests(unittest.TestCase):
    def test_only_known_keys_can_be_set(self):
        self.assertEqual({"GITHUB_MYBATIS_GRANT": "a=b"}, dict(provision.parse_settings(["GITHUB_MYBATIS_GRANT=a=b"])))
        for item in ("GITHUB_NOT_A_KEY=secret-value", "GITHUB_NACOS_NAMESPACE=secret-value", "MW_REDIS_PASSWORD=secret-value",
                     "GITHUB_MYBATIS_GRANT", "GITHUB_MYBATIS_GRANT=secret-value\nGITHUB_X=1"):
            with self.subTest(item=item):
                with self.assertRaises(provision.ProvisionError) as caught:
                    provision.parse_settings([item])
                self.assertNotIn("secret-value", str(caught.exception))

    def test_derived_keys_can_be_closed_to_settings(self):
        with self.assertRaisesRegex(provision.ProvisionError, "派生键"):
            provision.parse_settings(["GITHUB_REDIS_HOST=x"], provision.OWN_KEYS + provision.EXTERNAL_KEYS)


class SharedInfrastructureTests(unittest.TestCase):
    def test_addresses_and_admin_account_are_copied_but_the_environment_stays_its_own(self):
        source = filled("github-dev")
        derived = provision.shared_values("github-test", source)
        self.assertEqual(set(provision.DERIVED_KEYS), set(derived))
        different = {key for key in derived if derived[key] != source[key]}
        self.assertEqual({"GITHUB_NACOS_NAMESPACE", "GITHUB_KEYCLOAK_ISSUER_URI"}, different)
        self.assertEqual("https://192.0.2.10:8443/realms/github-test", derived["GITHUB_KEYCLOAK_ISSUER_URI"])
        # 管理后台一个环境一个，不是共用的中间件。
        source["GITHUB_ADMIN_WEB_URL"] = "https://192.0.2.10:10443"
        self.assertEqual("", provision.shared_values("github-test", source)["GITHUB_ADMIN_WEB_URL"])

    def test_an_issuer_that_cannot_be_rewritten_is_left_for_the_operator(self):
        source = dict(filled("github-dev"), GITHUB_KEYCLOAK_ISSUER_URI="https://login.example.test/realms/company")
        self.assertEqual("", provision.shared_values("github-test", source)["GITHUB_KEYCLOAK_ISSUER_URI"])

    def test_an_environment_cannot_share_with_itself_or_with_an_unnamed_file(self):
        for source in (filled("github-test"), dict(filled("github-dev"), GITHUB_NACOS_NAMESPACE="")):
            with self.assertRaises(provision.ProvisionError):
                provision.shared_values("github-test", source)


class PostgresTests(unittest.TestCase):
    def test_each_service_gets_an_empty_database_owned_by_its_own_role(self):
        values = filled()
        sql = provision.postgres_sql("github-test", values)
        expected = provision.derived_names("github-test")["databases"]
        self.assertEqual(expected, re.findall(r"WHERE datname = '(\w+)'\)\\gexec", sql))
        self.assertEqual(expected, re.findall(r"WHERE rolname = '(\w+)'\)\\gexec", sql))
        self.assertEqual(expected, re.findall(r'REVOKE ALL ON DATABASE "(\w+)" FROM PUBLIC;', sql))
        for service, database in zip(provision.DATABASE_SERVICES, expected):
            password = values["GITHUB_POSTGRESQL_" + service.replace("-", "_").upper() + "_PASSWORD"]
            self.assertIn(f"ALTER ROLE \"{database}\" WITH LOGIN PASSWORD '{password}';", sql)
            self.assertIn(f"TEMPLATE template0 ENCODING ''UTF8''', '{database}', '{database}')", sql)
        # 库里先有对象，Flyway 会拒绝在上面迁移。
        self.assertNotRegex(sql, r"(?i)create\s+(table|extension|schema)|\\connect|\\c\s")

    def test_passwords_stay_out_of_the_statement_log(self):
        values = filled()
        sql = provision.postgres_sql("github-test", values)
        first = min(sql.index(value) for value in generated(values) if value in sql)
        for setting in ("log_statement", "log_min_duration_statement", "log_min_error_statement"):
            self.assertLess(sql.index("SET " + setting), first)

    def test_quotes_in_a_password_cannot_end_the_literal(self):
        sql = provision.postgres_sql("github-test", filled(GITHUB_POSTGRESQL_USER_PASSWORD="a'; DROP ROLE x; --"))
        self.assertIn("PASSWORD 'a''; DROP ROLE x; --';", sql)

    def test_a_missing_password_stops_before_any_sql(self):
        with self.assertRaisesRegex(provision.ProvisionError, "GITHUB_POSTGRESQL_RAG_PASSWORD"):
            provision.postgres_sql("github-test", dict(filled(), GITHUB_POSTGRESQL_RAG_PASSWORD=""))


class RocketmqTests(unittest.TestCase):
    def test_state_is_one_topic_a_group_for_each_lane_and_two_least_privilege_accounts(self):
        values = filled()
        self.assertEqual([
            "topic github-test-user-account-created",
            "group github-test-message-user-account-created",
            "group github-test-message-user-account-created-canary-gray",
            "user github-test-user " + values["GITHUB_ROCKETMQ_USER_SECRET_KEY"],
            "user github-test-message " + values["GITHUB_ROCKETMQ_MESSAGE_SECRET_KEY"],
            "acl github-test-user Topic:github-test-user-account-created Pub",
            "acl github-test-message Topic:github-test-user-account-created Sub,Get",
            "acl github-test-message Group:github-test-message-* Sub",
        ], provision.rocketmq_lines("github-test", values).splitlines())

    def test_a_field_with_a_space_would_shift_the_columns_and_is_refused(self):
        with self.assertRaises(provision.ProvisionError) as caught:
            provision.rocketmq_lines("github-test", filled(GITHUB_ROCKETMQ_USER_SECRET_KEY="secret value"))
        self.assertNotIn("secret value", str(caught.exception))

    def test_commands_set_the_password_even_when_the_account_exists(self):
        text = provision.rocketmq_commands("github-test", filled())
        commands = [shlex.split(line) for line in text.splitlines() if line.startswith("sh mqadmin ")]
        self.assertEqual(["updateTopic", "updateSubGroup", "updateSubGroup", "createUser", "updateUser", "createUser", "updateUser",
                          "updateAcl", "updateAcl", "updateAcl"], [command[2] for command in commands])
        self.assertEqual("User:github-test-message", commands[-1][commands[-1].index("-s") + 1])
        self.assertEqual("Group:github-test-message-*", commands[-1][commands[-1].index("-r") + 1])
        self.assertIn("'Group:github-test-message-*'", text)  # 不加引号会被 shell 当成通配符
        self.assertIn("192.0.2.10:9876", text)


class Response(io.BytesIO):
    def __init__(self, payload, date=None):
        super().__init__(json.dumps(payload).encode("utf-8"))
        self.status, self.headers = 200, {"Date": date} if date else {}


class FakeNacos:
    """按 3.3.0 的规则应答管理接口：登录请求带了令牌就不看口令；口令不对、账号没有一律 403；重复建账号报错。"""

    def __init__(self, date=None, login_delay=0):
        self.users = {"nacos": SERVER["MW_NACOS_ADMIN_PASSWORD"]}
        self.namespaces, self.roles, self.permissions = {"public"}, set(), set()
        self.writes, self.date, self.login_delay, self.failure = [], date, login_delay, None

    def open(self, request, timeout=None):
        url = urllib.parse.urlsplit(request.full_url)
        query = dict(urllib.parse.parse_qsl(url.query))
        form = dict(urllib.parse.parse_qsl((request.data or b"").decode("ascii")))
        token, method, path = request.get_header("Authorization"), request.get_method(), url.path
        if path == "/nacos/v3/auth/user/login":
            name = form["username"]
            if token is None and name != "nacos" and self.login_delay:
                self.login_delay -= 1
                raise self.error(request, 403)
            if token is None and self.users.get(name) != form["password"]:
                raise self.error(request, 403)
            return Response({"accessToken": "token-of-" + name}, self.date)
        if token != "Bearer token-of-nacos":
            raise self.error(request, 403)
        if path == self.failure:
            raise self.error(request, 500)
        if method == "GET":
            return Response({"code": 0, "data": self.listed(path, query)}, self.date)
        self.writes.append((method, path, form))
        self.write(request, method, path, form)
        return Response({"code": 0, "data": "ok"}, self.date)

    def listed(self, path, query):
        if path == "/nacos/v3/admin/core/namespace/list":
            return [{"namespace": name, "namespaceShowName": name} for name in sorted(self.namespaces)]
        assert int(query["pageNo"]) == 1 and int(query["pageSize"]) > 0  # 两个都是必填
        username, wanted = query.get("username"), query.get("role")
        rows = {
            "/nacos/v3/auth/user/list": [{"username": name} for name in self.users if name == username],
            "/nacos/v3/auth/role/list": [{"role": role, "username": name} for role, name in self.roles if name == username],
            "/nacos/v3/auth/permission/list": [{"role": role, "resource": resource, "action": action}
                                               for role, resource, action in self.permissions if role == wanted],
        }[path]
        return {"totalCount": len(rows), "pageNumber": 1, "pagesAvailable": 1, "pageItems": rows}

    def write(self, request, method, path, form):
        if (method, path) == ("POST", "/nacos/v3/admin/core/namespace"):
            self.namespaces.add(form["namespaceId"])
        elif (method, path) == ("POST", "/nacos/v3/auth/user"):
            if form["username"] in self.users:
                raise self.error(request, 400)
            self.users[form["username"]] = form["password"]
        elif (method, path) == ("PUT", "/nacos/v3/auth/user"):
            self.users[form["username"]] = form["newPassword"]
        elif (method, path) == ("POST", "/nacos/v3/auth/role"):
            self.roles.add((form["role"], form["username"]))
        elif (method, path) == ("POST", "/nacos/v3/auth/permission"):
            self.permissions.add((form["role"], form["resource"], form["action"]))
        else:
            raise self.error(request, 404)

    @staticmethod
    def error(request, code):
        body = io.BytesIO(b"server side detail " + (request.data or b""))
        return urllib.error.HTTPError(request.full_url, code, "refused", email.message.Message(), body)


class NacosTests(unittest.TestCase):
    def provision(self, server, values, **options):
        lines = []
        changes = provision.provision_nacos("github-test", values, say=lines.append, opener=server, **options)
        for secret in (values["GITHUB_NACOS_PASSWORD"], values["GITHUB_NACOS_ADMIN_PASSWORD"]):
            self.assertNotIn(secret, "\n".join(lines))
        return changes, lines

    def test_a_fresh_server_gets_the_namespace_the_account_the_role_and_the_permissions(self):
        server, values = FakeNacos(), filled()
        self.assertEqual(8, self.provision(server, values)[0])
        self.assertIn(("POST", "/nacos/v3/admin/core/namespace",
                       {"namespaceId": "github-test", "namespaceName": "github-test", "namespaceDesc": "environment github-test"}),
                      server.writes)
        self.assertEqual(values["GITHUB_NACOS_PASSWORD"], server.users["github-test-app"])
        self.assertEqual({("github-test-app", "github-test-app")}, server.roles)
        self.assertEqual({("github-test-app", *row) for row in provision.nacos_permissions("github-test")}, server.permissions)

    def test_a_second_run_writes_nothing(self):
        server, values = FakeNacos(), filled()
        self.provision(server, values)
        server.writes.clear()
        self.assertEqual(0, self.provision(server, values)[0])
        self.assertEqual([], server.writes)

    def test_a_changed_password_is_noticed_and_replaced(self):
        server, values = FakeNacos(), filled()
        self.provision(server, values)
        server.writes.clear()
        rotated = dict(values, GITHUB_NACOS_PASSWORD="rotated-password")
        self.assertEqual(1, self.provision(server, rotated)[0])
        self.assertEqual([("PUT", "/nacos/v3/auth/user", {"username": "github-test-app", "newPassword": "rotated-password"})],
                         server.writes)

    def test_a_new_account_is_waited_for_until_the_server_knows_it(self):
        server, values, waits = FakeNacos(login_delay=2), filled(), []
        client = provision.NacosAdmin("192.0.2.10:8848", "nacos", SERVER["MW_NACOS_ADMIN_PASSWORD"], opener=server)
        client.ensure_environment("github-test", "github-test-app", values["GITHUB_NACOS_PASSWORD"],
                                  say=lambda text: None, sleep=waits.append)
        self.assertEqual(2, len(waits))

    def test_a_dry_run_reports_the_same_changes_without_writing(self):
        server = FakeNacos()
        self.assertEqual(8, self.provision(server, filled(), dry_run=True)[0])
        self.assertEqual([], server.writes)

    def test_the_account_can_read_the_security_policy_but_not_write_it(self):
        permissions = provision.nacos_permissions("github-test")
        self.assertIn(("github-test:*:*", "r"), permissions)
        writable = [resource.split(":")[1] for resource, action in permissions if "w" in action]
        self.assertEqual(["DEFAULT_GROUP", "GITHUB_TEST_DUBBO", "mapping", "dubbo"], writable)
        self.assertEqual({"github-test"}, {resource.split(":")[0] for resource, _ in permissions})

    def test_an_unexpected_permission_is_reported_and_left_alone(self):
        server, values = FakeNacos(), filled()
        self.provision(server, values)
        extra = ("github-test-app", "github-test:FLEET_SECURITY:*", "rw")
        server.permissions.add(extra)
        changes, lines = self.provision(server, values)
        self.assertEqual(0, changes)
        self.assertIn("github-test:FLEET_SECURITY:*", "\n".join(lines))
        self.assertIn(extra, server.permissions)

    def test_failures_say_which_call_failed_and_nothing_the_server_sent(self):
        server, values = FakeNacos(), filled()
        with self.assertRaises(provision.ProvisionError) as caught:
            self.provision(server, dict(values, GITHUB_NACOS_ADMIN_PASSWORD="wrong-password"))
        self.assertEqual(1, caught.exception.code)
        self.assertNotIn("wrong-password", str(caught.exception))
        server.failure = "/nacos/v3/auth/user"
        with self.assertRaisesRegex(provision.ProvisionError, r"POST /v3/auth/user .*HTTP 500") as caught:
            self.provision(server, values)
        self.assertNotIn("server side detail", str(caught.exception))
        self.assertNotIn(values["GITHUB_NACOS_PASSWORD"], str(caught.exception))

    def test_a_clock_that_is_far_off_stops_everything(self):
        server = FakeNacos(date=email.utils.formatdate(time.time() + 120, usegmt=True))
        with self.assertRaises(provision.ProvisionError) as caught:
            self.provision(server, filled())
        self.assertEqual(3, caught.exception.code)
        self.assertEqual([], server.writes)
        self.assertEqual(8, self.provision(FakeNacos(date=email.utils.formatdate(usegmt=True)), filled())[0])

    def test_only_a_plain_single_address_is_accepted(self):
        for address in ("user:secret@192.0.2.10:8848", "192.0.2.10:8848,192.0.2.11:8848", "192.0.2.10:8848/other",
                        "ftp://192.0.2.10", "192.0.2.10:8848?x=1", ""):
            with self.subTest(address=address), self.assertRaises(provision.ProvisionError):
                provision.NacosAdmin(address, "nacos", "x", opener=FakeNacos())


def compose_values(text):
    """按 Compose 的 env_file 规则读回：单引号里按字面；不加引号的不许有会被插值、截断或转义的字符。"""
    values = {}
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        key, _, raw = line.partition("=")
        if raw.startswith("'"):
            raw = raw[1:-1] if raw.endswith("'") and "'" not in raw[1:-1] else None
        elif re.search(r"[\s$#'\"\\]", raw):
            raw = None
        if raw is None:
            raise AssertionError(f"{key} 的写法 Compose 会读成别的值")
        values[key] = raw
    return values


class ServiceEnvironmentTests(unittest.TestCase):
    ROOT = b"root certificate of the service identities"

    def setUp(self):
        self.values = filled(GITHUB_GOOGLE_API_KEY="google-key", GITHUB_RAG_QWEN_API_KEY="rag-key",
                             GITHUB_MYBATIS_GRANT="someone", GITHUB_MYBATIS_LICENSE="licence-text")
        self.bundle, self.extra = certificate(self.ROOT), certificate(b"certificate authority of keycloak")

    def read_by(self, service):
        """这个服务自己读的私有值：Nacos 配置里留着的占位符，ai 另外直接从进程环境取存储控制台的根密钥。"""
        found = {key: self.values[key] for key in provision.RUNTIME_KEYS.get(service, ())}
        if service == "ai":
            found["AI_STORAGE_KEK_B64"] = self.values["GITHUB_AI_STORAGE_ENCRYPTION_KEY"]
        return found

    def test_compose_files_carry_only_what_each_service_reads(self):
        files = provision.compose_service_files("github-test", self.values, self.bundle, self.extra)
        self.assertEqual(["common.env"] + [service + ".env" for service in provision.SERVICES], list(files))
        self.assertEqual({
            "GITHUB_NACOS_SERVER_ADDR": "192.0.2.10:8848", "GITHUB_NACOS_NAMESPACE": "github-test",
            "GITHUB_NACOS_GROUP": "DEFAULT_GROUP", "GITHUB_NACOS_USERNAME": "github-test-app",
            "GITHUB_NACOS_PASSWORD": self.values["GITHUB_NACOS_PASSWORD"], "FLEET_SECURITY_IDENTITY_DIRECTORY": "/identity",
            "FLEET_SECURITY_IDENTITY_BUNDLE_SHA256": hashlib.sha256(self.ROOT).hexdigest(),
            "FLEET_SECURITY_IDENTITY_OPENBAO_BOOTSTRAP": "approle", "MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED": "true",
            "USE_SYSTEM_CA_CERTS": "1",
        }, compose_values(files["common.env"]))
        for service in provision.SERVICES:
            with self.subTest(service=service):
                self.assertEqual(self.read_by(service), compose_values(files[service + ".env"]))

    def test_services_without_private_values_still_get_their_file(self):
        """按服务给私有值的表只有 5 个服务：另外 4 个照样要有自己的 env 文件（只有说明），集群里不为它们建空的 Secret。"""
        without = set(provision.SERVICES) - set(provision.RUNTIME_KEYS)
        self.assertEqual({"message", "report", "ai-memory", "mcp"}, without)
        files = provision.compose_service_files("github-test", self.values, self.bundle)
        secrets = provision.k8s_service_files("github-test", self.values, self.bundle)["secrets.yaml"]
        for service in sorted(without):
            with self.subTest(service=service):
                self.assertEqual({}, compose_values(files[service + ".env"]))
                self.assertNotIn(f"name: fleet-{service}\n", secrets)

    def test_no_output_carries_the_admin_account_or_another_components_password(self):
        kept = {"GITHUB_NACOS_PASSWORD"} | {key for keys in provision.RUNTIME_KEYS.values() for key in keys}
        secret = {key for key in provision.KNOWN_KEYS if re.search(r"PASSWORD$|SECRET$|SECRET_KEY$|SIGNING_KEY$", key)} - kept
        self.assertIn("GITHUB_NACOS_ADMIN_PASSWORD", secret)
        secret.remove("GITHUB_NEO4J_PASSWORD")  # 没开分组 engine，它是空的；开了只进引擎那一份，另有用例看着
        for build in (provision.compose_service_files, provision.k8s_service_files):
            text = "\n".join(build("github-test", self.values, self.bundle, self.extra).values())
            self.assertNotIn("GITHUB_NACOS_ADMIN", text)
            for key in secret:
                with self.subTest(build=build.__name__, key=key):
                    self.assertNotIn(self.values[key], text)

    def test_the_files_do_not_say_whether_an_instance_is_a_canary(self):
        """正常实例与灰度实例读同一份环境变量；是哪一种由 compose.yaml 与 chart 按实例写 APP_ENV。"""
        for build in (provision.compose_service_files, provision.k8s_service_files):
            with self.subTest(build=build.__name__):
                self.assertNotRegex("\n".join(build("github-test", self.values, self.bundle).values()), r"APP_ENV|profile|canary")

    def test_without_the_mybatis_mate_licence_the_services_exclude_its_autoconfiguration(self):
        """mybatis-mate 的自动配置在没有授权时启动即抛错，带它的服务都起不来：授权人与授权码没给全，就让服务排除它。"""
        exclude = "mybatis.mate.autoconfigure.MpmAutoConfiguration"
        for case, changed, expected in (("都给了", {}, None),
                                        ("都空着", {"GITHUB_MYBATIS_GRANT": "", "GITHUB_MYBATIS_LICENSE": ""}, exclude),
                                        ("只有授权人", {"GITHUB_MYBATIS_LICENSE": ""}, exclude),
                                        ("只有授权码", {"GITHUB_MYBATIS_GRANT": ""}, exclude)):
            values = dict(self.values, **changed)
            with self.subTest(case=case):
                files = provision.compose_service_files("github-test", values, self.bundle)
                self.assertEqual(expected, compose_values(files["common.env"]).get("SPRING_AUTOCONFIGURE_EXCLUDE"))
                chart = provision.k8s_service_files("github-test", values, self.bundle)["values.yaml"]
                self.assertEqual([] if expected is None else [f'autoconfigureExclude: "{exclude}"'],
                                 [line for line in chart.splitlines() if "autoconfigureExclude" in line])

    def test_empty_runtime_secrets_are_still_written(self):
        # 占位符没有缺省值，进程里连变量都没有的话直接起不来。
        files = provision.compose_service_files("github-test", self.values, self.bundle)
        self.assertEqual("", compose_values(files["ai-agent.env"])["GITHUB_QWEN_API_KEY"])
        self.assertNotIn("USE_SYSTEM_CA_CERTS", files["common.env"])

    def test_what_ai_reads_from_its_own_environment_is_written_only_when_it_has_a_value(self):
        """这两个变量不经 Nacos，没有占位符：空的不写，存储控制台按没配处理。根密钥要是 32 字节的标准 Base64。

        许填的地址有两份来源：本套 RustFS 的是派生的，别家的由操作者填，拼在一起给。"""
        self.assertEqual(32, len(base64.b64decode(self.values["GITHUB_AI_STORAGE_ENCRYPTION_KEY"], validate=True)))
        ours, theirs = {"GITHUB_RUSTFS_URL": "https://192.0.2.10:18900"}, {"GITHUB_AI_STORAGE_ALLOWED_ORIGINS": "https://s3.example.test"}
        for changed, key, origins in (({}, True, None), (ours, True, "https://192.0.2.10:18900"), (theirs, True, "https://s3.example.test"),
                                      (dict(ours, **theirs), True, "https://192.0.2.10:18900,https://s3.example.test"),
                                      ({"GITHUB_AI_STORAGE_ENCRYPTION_KEY": ""}, False, None)):
            values = dict(self.values, **changed)
            secrets = yaml_documents(provision.k8s_service_files("github-test", values, self.bundle)["secrets.yaml"])
            for form, found in (("compose", compose_values(provision.compose_service_files("github-test", values, self.bundle)["ai.env"])),
                                ("k8s", next(secret["stringData"] for secret in secrets if secret["metadata"]["name"] == "fleet-ai"))):
                with self.subTest(changed=sorted(changed), form=form):
                    self.assertEqual(key, "AI_STORAGE_KEK_B64" in found)
                    self.assertEqual(origins, found.get("AI_STORAGE_ALLOWED_ORIGINS"))

    def test_a_storage_address_edited_by_hand_is_checked_too(self):
        """直接改了参数文件、只跑 service-env 的，不会再经过 env-file。"""
        values = dict(self.values, GITHUB_AI_STORAGE_ALLOWED_ORIGINS="s3.example.test:9000")
        for build in (provision.compose_service_files, provision.k8s_service_files):
            with self.subTest(build=build.__name__), \
                    self.assertRaisesRegex(provision.ProvisionError, "GITHUB_AI_STORAGE_ALLOWED_ORIGINS"):
                build("github-test", values, self.bundle)

    def both_forms(self, service, values):
        """这个服务在 Compose 与集群里各拿到哪些变量；两种产物要一样。"""
        compose = compose_values(provision.compose_service_files("github-test", values, self.bundle)[service + ".env"])
        secrets = yaml_documents(provision.k8s_service_files("github-test", values, self.bundle)["secrets.yaml"])
        self.assertEqual(compose, next(secret["stringData"] for secret in secrets if secret["metadata"]["name"] == "fleet-" + service))
        return compose

    def test_without_a_google_key_chat_starts_and_begins_with_qwen(self):
        """ai-agent 没有 Google 密钥启动即抛错：给它一个用不了的占位值；ai 第一次定缺省供应商时选千问，免得新装好的一对话就失败。"""
        for google, qwen, provider in (("", "sk-agent", "qwen"), ("google-key", "sk-agent", None), ("", "", None)):
            values = dict(self.values, GITHUB_GOOGLE_API_KEY=google, GITHUB_QWEN_API_KEY=qwen)
            with self.subTest(google=bool(google), qwen=bool(qwen)):
                agent = self.both_forms("ai-agent", values)
                self.assertNotIn("AI_AGENTCLIENT_DEFAULTPROVIDER", agent)
                given = agent["GITHUB_GOOGLE_API_KEY"]
                self.assertTrue(given)
                self.assertEqual(bool(google), given == "google-key")
                self.assertEqual(provider, self.both_forms("ai", values).get("AI_AGENTCLIENT_DEFAULTPROVIDER"))

    def test_the_model_catalog_of_ai_is_all_there_or_not_at_all(self):
        """三个变量只给一部分，ai 启动时会拒绝。"""
        address = "http://192.0.2.10:14000"
        values = dict(self.values, GITHUB_AI_MODEL_CATALOG_URL=address, GITHUB_AI_MODEL_CATALOG_KEY="sk-catalog",
                      GITHUB_AI_MODEL_CONSOLE_URL=address + "/ui")
        for given, expected in ((values, {"AI_MODELCONTROLPLANE_APIBASEURL": address, "AI_MODELCONTROLPLANE_APIKEY": "sk-catalog",
                                          "AI_MODELCONTROLPLANE_CONSOLEBASEURL": address + "/ui"}), (self.values, {})):
            with self.subTest(given=bool(expected)):
                self.assertEqual(expected, {name: value for name, value in self.both_forms("ai", given).items()
                                            if name.startswith("AI_MODELCONTROLPLANE_")})

    def test_monitoring_gets_its_own_file_and_the_cluster_a_secret(self):
        """采集器的地址与令牌单独放一份，带上监控的叠加文件才读。没有采集器的环境没有它，集群里也不打开链路代理。"""
        values = dict(self.values, GITHUB_OTLP_URL="http://192.0.2.10:14318", GITHUB_OTLP_TOKEN="otlp-secret")
        files = provision.compose_service_files("github-test", values, self.bundle)
        self.assertEqual({"OTEL_EXPORTER_OTLP_ENDPOINT": "http://192.0.2.10:14318",
                          "OTEL_EXPORTER_OTLP_HEADERS": "Authorization=Bearer%20otlp-secret",
                          "OTEL_RESOURCE_ATTRIBUTES": "deployment.environment.name=github-test"}, compose_values(files["monitoring.env"]))
        self.assertEqual({"common.env", "monitoring.env", *(service + ".env" for service in provision.SERVICES)}, set(files))
        cluster = provision.k8s_service_files("github-test", values, self.bundle)
        secrets = {document["metadata"]["name"]: document["stringData"] for document in yaml_documents(cluster["secrets.yaml"])}
        self.assertEqual({"OTEL_EXPORTER_OTLP_HEADERS": "Authorization=Bearer%20otlp-secret"}, secrets["fleet-otel"])
        self.assertEqual({"otel": {"enabled": True, "endpoint": "http://192.0.2.10:14318", "existingSecret": "fleet-otel"}},
                         yaml_documents(cluster["values.yaml"])[0]["defaults"])
        self.assertNotIn("otlp-secret", cluster["values.yaml"])
        closed = provision.k8s_service_files("github-test", self.values, self.bundle)
        self.assertNotIn("defaults", yaml_documents(closed["values.yaml"])[0])
        self.assertNotIn("fleet-otel", closed["secrets.yaml"])

    def test_a_token_with_reserved_characters_reaches_the_collector_unchanged(self):
        """这个变量按约定要 URL 编码。Java 的导出器读的时候还把 + 当成空格，没编码的话链路全报不进去，别处又看不出原因。"""
        token = "abc+/=._~-def"
        values = dict(self.values, GITHUB_OTLP_URL="http://192.0.2.10:14318", GITHUB_OTLP_TOKEN=token)
        secrets = yaml_documents(provision.k8s_service_files("github-test", values, self.bundle)["secrets.yaml"])
        for form, found in (("compose", compose_values(provision.compose_service_files("github-test", values, self.bundle)["monitoring.env"])),
                            ("k8s", next(secret["stringData"] for secret in secrets if secret["metadata"]["name"] == "fleet-otel"))):
            name, _, value = found["OTEL_EXPORTER_OTLP_HEADERS"].partition("=")
            for read in (urllib.parse.unquote, urllib.parse.unquote_plus):
                with self.subTest(form=form, read=read.__name__):
                    self.assertEqual(("Authorization", "Bearer " + token), (name, read(value)))

    def open_everything(self, **changes):
        """分组全开的一台机器上，这个环境的参数文件。"""
        server = {**SERVER, **GATEWAY, **MONITORING, **ENGINE, **WEB, "MW_RUSTFS_PORT": "18900", "MW_PROFILES": "all", **changes}
        return provision.build_environment("github-test", {}, provision.derived_values("github-test", server), {}, "0")[0]

    def test_the_engine_its_ocr_and_its_agent_get_a_file_each(self):
        """三份各只有自己要的：OCR 不联网，只该拿到那一把密钥；证书代理一把都不用。别的服务的文件里没有引擎的密钥。"""
        values = self.open_everything(MW_PROFILES="vector,graph,ai,engine")
        files = provision.compose_service_files("github-test", values, self.bundle)
        engine = {
            "RAG_ENGINE_KEYCLOAK_ISSUER": "https://192.0.2.10:8443/realms/github-test",
            "RAG_ENGINE_JWKS_URL": "https://192.0.2.10:8443/realms/github-test/protocol/openid-connect/certs",
            "RAG_ENGINE_QDRANT_URL": "http://192.0.2.10:6333", "RAG_ENGINE_COLLECTION": "github_test_rag",
            "RAG_ENGINE_QWEN_BASE_URL": "http://192.0.2.10:14000/v1", "RAG_ENGINE_QWEN_API_KEY": "sk-engine-secret",
            "RAG_ENGINE_RERANK_ENDPOINT": "http://192.0.2.10:14000/v1/rerank",
            "RAG_ENGINE_NEO4J_URL": "bolt://192.0.2.10:17687", "RAG_ENGINE_NEO4J_PASSWORD": "neo4j-secret",
            "RAG_ENGINE_OCR_API_KEY": values["GITHUB_RAG_OCR_KEY"], "RAG_ENGINE_OBSERVABILITY_ENVIRONMENT": "github-test"}
        self.assertEqual(engine, compose_values(files["rag-engine.env"]))
        self.assertEqual({"RAG_OCR_API_KEY": values["GITHUB_RAG_OCR_KEY"]}, compose_values(files["rag-ocr.env"]))
        self.assertEqual({"BAO_ADDR": "https://192.0.2.10:8200", "BAO_TLS_SERVER_NAME": "openbao.github-test.internal",
                          "RAG_ENGINE_TRUST_DOMAIN": "github-test"}, compose_values(files["rag-engine-agent.env"]))
        others = "".join(text for name, text in files.items() if name not in ("rag-engine.env", "rag-ocr.env"))
        for secret in ("engine-secret", "neo4j-secret", "scrape-secret", values["GITHUB_RAG_OCR_KEY"]):
            self.assertNotIn(secret, others)
        # 开了监控，引擎的链路也报给采集器。
        traced = compose_values(provision.compose_service_files("github-test", self.open_everything(), self.bundle)["rag-engine.env"])
        self.assertEqual({**engine, "RAG_ENGINE_OCR_API_KEY": traced["RAG_ENGINE_OCR_API_KEY"], "RAG_ENGINE_OBSERVABILITY_ENABLED": "true",
                          "RAG_ENGINE_OTLP_TRACES_ENDPOINT": "http://192.0.2.10:14318/v1/traces",
                          "OTEL_EXPORTER_OTLP_HEADERS": "Authorization=Bearer%20otlp-secret"}, traced)

    def test_the_table_names_every_file_that_belongs_to_a_group(self):
        """关掉分组以后照这张表删留下的文件：漏一个，叠加文件就会读着旧的那份起来。"""
        always = {"common.env", *(service + ".env" for service in provision.SERVICES)}
        for profiles, groups in (("all", {"monitoring", "engine"}), ("monitoring", {"monitoring"}), ("vector,graph,ai,engine", {"engine"}), ("", set())):
            files = provision.compose_service_files("github-test", self.open_everything(MW_PROFILES=profiles), self.bundle)
            with self.subTest(profiles=profiles):
                self.assertEqual({name for group in groups for name in provision.GROUP_FILES[group]}, set(files) - always)
        self.assertEqual({"monitoring", "engine"}, set(provision.GROUP_FILES))

    def test_an_engine_elsewhere_needs_no_files_here(self):
        """引擎的地址是人填的：它不在这台机器上，只有 rag 要知道。"""
        values = dict(self.values, GITHUB_RAG_ENGINE_URL="https://engine.example.test:18091")
        self.assertNotIn("rag-engine.env", provision.compose_service_files("github-test", values, self.bundle))

    def test_special_characters_survive_compose_or_are_refused(self):
        values = dict(self.values, GITHUB_GOOGLE_API_KEY="a$b #c")
        files = provision.compose_service_files("github-test", values, self.bundle)
        self.assertEqual("a$b #c", compose_values(files["ai-agent.env"])["GITHUB_GOOGLE_API_KEY"])
        for value in ("a'b", "a\\b"):
            with self.subTest(value=value):
                with self.assertRaises(provision.ProvisionError) as caught:
                    provision.compose_service_files("github-test", dict(values, GITHUB_GOOGLE_API_KEY=value), self.bundle)
                self.assertNotIn(value, str(caught.exception))

    def test_a_missing_nacos_address_is_refused(self):
        # 空串不会让服务报错，只会连到本机的 8848。
        for key in ("GITHUB_NACOS_SERVER_ADDR", "GITHUB_NACOS_PASSWORD"):
            with self.subTest(key=key), self.assertRaisesRegex(provision.ProvisionError, key):
                provision.compose_service_files("github-test", dict(self.values, **{key: ""}), self.bundle)

    def test_kubernetes_files_are_secrets_and_chart_values(self):
        files = provision.k8s_service_files("github-test", self.values, self.bundle, self.extra)
        self.assertEqual(["secrets.yaml", "values.yaml"], list(files))
        secrets = {document["metadata"]["name"]: document for document in yaml_documents(files["secrets.yaml"])}
        self.assertEqual({"username": "github-test-app", "password": self.values["GITHUB_NACOS_PASSWORD"]},
                         secrets.pop("fleet-nacos")["stringData"])
        self.assertEqual({"fleet-" + service: self.read_by(service) for service in provision.RUNTIME_KEYS},
                         {name: document["stringData"] for name, document in secrets.items()})
        chart = yaml_documents(files["values.yaml"])[0]
        self.assertEqual("github-test", chart["environment"])
        self.assertEqual({"serverAddr": "192.0.2.10:8848", "namespace": "github-test", "group": "DEFAULT_GROUP",
                          "existingSecret": "fleet-nacos"}, chart["nacos"])
        self.assertEqual({"trustBundle": self.bundle, "trustBundleSha256": hashlib.sha256(self.ROOT).hexdigest(),
                          "openbao": {"uri": "https://192.0.2.10:8200", "mount": "kubernetes", "audience": "openbao"}},
                         chart["identity"])
        self.assertEqual({"pem": self.extra}, chart["extraCa"])
        self.assertEqual({service: {"existingSecret": "fleet-" + service} for service in provision.RUNTIME_KEYS},
                         chart["services"])
        for value in generated(self.values) + ["google-key", "rag-key"]:
            self.assertNotIn(value, files["values.yaml"])

    def test_the_trust_bundle_is_one_certificate_and_never_a_key(self):
        self.assertEqual(hashlib.sha256(self.ROOT).hexdigest(), provision.bundle_fingerprint("说明文字\n" + self.bundle))
        key = "-----BEGIN " + "PRIVATE KEY-----\nAAAA\n-----END " + "PRIVATE KEY-----\n"
        for bundle in ("", self.bundle * 2, self.bundle + key, "-----BEGIN CERTIFICATE-----\n!!\n-----END CERTIFICATE-----\n"):
            with self.subTest(bundle=bundle[:40]), self.assertRaises(provision.ProvisionError):
                provision.bundle_fingerprint(bundle)
        with self.assertRaises(provision.ProvisionError):
            provision.compose_service_files("github-test", self.values, self.bundle, self.extra + key)


class MaskTests(unittest.TestCase):
    def test_private_values_are_masked_and_names_are_not(self):
        mask = provision.masker({"MW_REDIS_PASSWORD": "abc123", "MW_NACOS_AUTH_TOKEN": "abc123def", "MW_PROJECT": "fleet-mw"},
                                {"GITHUB_ROCKETMQ_USER_ACCESS_KEY": "github-test-user", "GITHUB_ROCKETMQ_USER_SECRET_KEY": "s3cret",
                                 "GITHUB_MYBATIS_LICENSE": "", "MW_NACOS_IDENTITY_KEY": "ident"})
        self.assertEqual("*** *** fleet-mw github-test-user *** ***", mask("abc123def abc123 fleet-mw github-test-user s3cret ident"))


if __name__ == "__main__":
    unittest.main()
