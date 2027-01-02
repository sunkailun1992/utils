"""从零演练的核对逻辑：快照比对、分组权限、遮值，以及演练工作流本身的几条不变量。不起任何容器。"""
import base64
import contextlib
import gzip
import io
import itertools
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import unittest
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs, quote, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parent))
import rehearsal_checks as checks
from fleet_provision import GROUP_PLATFORMS, GROUPS
from rehearsal_checks import CheckFailed
from render_nacos import yaml_json
from service_images import IMAGES

ENVIRONMENT = "github-ci"
OPS = Path(__file__).resolve().parents[1]
WORKFLOW = OPS.parent / ".github/workflows/middleware-rehearsal.yml"
APP_PASSWORD = "app-password-1234567890"
ADMIN_PASSWORD = "admin-password-0987654321"


def inspected(service, resident=True, started="2026-01-01T00:00:00Z", identifier=None, exit_code=0, status=None):
    """docker inspect 的一项，只写会用到的字段，外加一个不该被带出来的环境变量。"""
    return {"Id": identifier or service + "-id",
            "Config": {"Labels": {"com.docker.compose.service": service}, "Env": ["PASSWORD=" + APP_PASSWORD]},
            "HostConfig": {"RestartPolicy": {"Name": "unless-stopped" if resident else "no"}},
            "State": {"Status": status or ("running" if resident else "exited"), "ExitCode": exit_code,
                      "StartedAt": started}}


class FakeDocker:
    """按子命令回预先写好的输出，并记下调用。"""

    def __init__(self, containers=(), logs=None):
        self.containers, self.logs, self.calls = list(containers), logs or {}, []

    def __call__(self, *arguments, merge=False):
        self.calls.append(arguments)
        if arguments[0] == "ps":
            return "\n".join(item["Id"] for item in self.containers)
        if arguments[0] == "inspect":
            return json.dumps([item for item in self.containers if item["Id"] in arguments[1:]])
        if arguments[0] == "logs":
            return self.logs.get(arguments[-1], "")
        if arguments[0] == "exec":
            return self.logs.get(arguments[1] + ":file", "")
        raise AssertionError(arguments)


class JsonServer:
    """本机的一个 HTTP 服务：每个请求交给 answer(方法, 路径, 参数, Authorization 头)，照它给的 (状态, JSON) 回。"""

    def __init__(self):
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def reply(self, status, payload):
                body = json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def handle_request(self):
                url = urlsplit(self.path)
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode()
                values = {key: item[0] for key, item in parse_qs(url.query or body, keep_blank_values=True).items()}
                self.reply(*fake.answer(self.command, url.path, values, self.headers.get("Authorization")))

            do_GET = do_POST = do_DELETE = handle_request

            def log_message(self, *arguments):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def address(self):
        return f"127.0.0.1:{self.server.server_port}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()


class FakeNacos(JsonServer):
    """按 Nacos v3 的几个接口回话。应用账号缺省能读两个分组、只能写 DEFAULT_GROUP；各用例改这几个开关。"""

    def __init__(self):
        super().__init__()
        self.configs, self.clock = {}, 1000
        self.app_writes, self.admin_writes = {"DEFAULT_GROUP"}, {"DEFAULT_GROUP", "FLEET_SECURITY"}
        self.anonymous_reads = False
        self.stores_what_it_rejects = False

    def store(self, group, data_id, content):
        self.clock += 1
        self.configs[group, data_id] = (content, self.clock)

    def answer(self, method, path, values, authorization):
        if path == checks.LOGIN:
            accounts = {(ENVIRONMENT + "-app", APP_PASSWORD): "app-token", ("nacos", ADMIN_PASSWORD): "admin-token"}
            token = accounts.get((values.get("username"), values.get("password")))
            return (200, {"accessToken": token, "tokenTtl": 18000}) if token else (403, {"code": 403})
        who = {"Bearer app-token": "app", "Bearer admin-token": "admin"}.get(authorization)
        if who is None and not (self.anonymous_reads and method == "GET"):
            return 403, {"code": 403, "message": "access denied", "data": None}
        if values["namespaceId"] != ENVIRONMENT:
            return 403, {"code": 403, "message": "access denied", "data": None}
        key = values["groupName"], values["dataId"]
        if method == "GET":
            if key not in self.configs:
                return 404, {"code": 20004, "message": "config data not exist", "data": None}
            content, modified = self.configs[key]
            return 200, {"code": 0, "message": "success",
                         "data": {"content": content, "md5": f"md5-{hash(content)}", "modifyTime": modified}}
        allowed = key[0] in (self.app_writes if who == "app" else self.admin_writes)
        if method == "DELETE":
            if who == "admin":
                self.configs.pop(key, None)
            return 200, {"code": 0, "message": "success", "data": True}
        if allowed or self.stores_what_it_rejects:
            self.store(*key, values["content"])
        return (200, {"code": 0, "message": "success", "data": True}) if allowed else (403, {"code": 403, "data": None})


def reported(attributes):
    """Jaeger 应答里的一段：哪个服务、在哪个环境里报的。"""
    return {"resource": {"attributes": [{"key": key, "value": {"stringValue": value}} for key, value in attributes.items()]}, "scopeSpans": []}


class FakeStores(JsonServer):
    """Jaeger 的按链路号查询与日志库的查询，听在同一个端口上。"""

    def __init__(self):
        super().__init__()
        self.traces, self.asked, self.late, self.logs, self.queries = {}, 0, 0, 3, []

    def answer(self, method, path, values, authorization):
        if path.startswith("/api/v3/traces/"):
            self.asked += 1
            found = self.traces.get(path.rpartition("/")[2]) if self.asked > self.late else None
            return (200, {"result": {"resourceSpans": found}}) if found else (404, {"error": {"httpCode": 404}})
        if (path, authorization) == ("/github_ci_runtime_log/_search", "Basic " + base64.b64encode(
                b"github-ci-log-reader:reader-password-123456").decode()):
            self.queries.append(values["q"])
            return 200, {"hits": {"total": {"value": self.logs}}}
        return 401, {}


class WorkDirectoryTests(unittest.TestCase):
    """备好一个像 fresh_environment.py 跑完之后的工作目录，配一个假的 Nacos。"""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.layout = checks.Layout(temporary.name, ENVIRONMENT)
        self.fake = FakeNacos()
        self.addCleanup(self.fake.close)
        self.write(self.layout.parameters, "MW_PROJECT=fleet-mw\nMW_REDIS_PASSWORD=redis-password-123456\n")
        self.write(self.layout.environment_file, "\n".join((
            "GITHUB_NACOS_SERVER_ADDR=" + self.fake.address,
            f"GITHUB_NACOS_USERNAME={ENVIRONMENT}-app", "GITHUB_NACOS_PASSWORD=" + APP_PASSWORD,
            "GITHUB_NACOS_ADMIN_USERNAME=nacos", "GITHUB_NACOS_ADMIN_PASSWORD=" + ADMIN_PASSWORD)) + "\n")
        self.write(self.layout.service_env / "compose/common.env", "APP_ENV=prod\n")
        self.write(self.layout.public / "trust-bundle.pem", "公开的根证书\n")
        for group in checks.GROUPS:
            for template in (OPS / "nacos" / group).iterdir():
                content = f"# {template.name}\nvalue: \"中文\"\n"
                self.write(self.layout.rendered / group / template.name, content)
                self.fake.store(group, template.name, content)
        self.containers = [inspected("postgres"), inspected("postgres-init", resident=False)]

    @staticmethod
    def write(path, text):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        path.chmod(0o600)

    def clients(self):
        nacos, values = checks.connect(self.layout)
        return nacos, checks.login_as(nacos, values, "GITHUB_NACOS"), checks.login_as(nacos, values, "GITHUB_NACOS_ADMIN")

    def snapshot(self):
        # 经过一次 JSON，和真实流程里“写进文件再读回来”一样。
        return json.loads(json.dumps(checks.take_snapshot(self.layout, FakeDocker(self.containers), "fleet-mw")))


class SnapshotTests(WorkDirectoryTests):
    def test_a_second_pass_that_changes_nothing_has_no_differences(self):
        before = self.snapshot()
        # 一次性任务每次 up 都会再跑一遍，启动时刻变了不算变更。
        self.containers[1]["State"]["StartedAt"] = "2026-01-01T01:00:00Z"
        self.assertEqual(checks.changes(before, self.snapshot()), [])

    def test_recreated_or_restarted_resident_containers_are_reported(self):
        before = self.snapshot()
        self.containers[0] = inspected("postgres", identifier="another")
        self.assertEqual(checks.changes(before, self.snapshot()), ["容器 postgres：变了（id）"])
        self.containers[0] = inspected("postgres", started="2026-01-01T02:00:00Z")
        self.assertEqual(checks.changes(before, self.snapshot()), ["容器 postgres：变了（startedAt）"])

    def test_a_one_shot_task_that_fails_the_second_time_is_reported(self):
        before = self.snapshot()
        self.containers[1] = inspected("postgres-init", resident=False, exit_code=1)
        self.assertEqual(checks.changes(before, self.snapshot()), ["容器 postgres-init：变了（exitCode）"])

    def test_a_configuration_written_again_with_the_same_content_is_reported(self):
        before = self.snapshot()
        content, _ = self.fake.configs["DEFAULT_GROUP", "redis.yaml"]
        self.fake.store("DEFAULT_GROUP", "redis.yaml", content)
        self.assertEqual(checks.changes(before, self.snapshot()), ["Nacos DEFAULT_GROUP/redis.yaml：变了（modifyTime）"])

    def test_changed_added_and_removed_files_are_reported_without_their_content(self):
        before = self.snapshot()
        self.write(self.layout.parameters, "MW_PROJECT=fleet-mw\nMW_REDIS_PASSWORD=another-password-654321\n")
        self.write(self.layout.service_env / "k8s/values.yaml", "environment: github-ci\n")
        (self.layout.public / "trust-bundle.pem").rename(self.layout.public / "renamed.pem")
        self.assertEqual(checks.changes(before, self.snapshot()), [
            "文件 data/public/renamed.pem：新出现", "文件 data/public/trust-bundle.pem：没有了",
            "文件 middleware/.env：变了（内容）", "文件 service-env/k8s/values.yaml：新出现"])

    def test_a_missing_kind_of_output_is_an_error_not_an_empty_comparison(self):
        (self.layout.service_env / "compose/common.env").unlink()
        with self.assertRaisesRegex(CheckFailed, "service-env"):
            self.snapshot()

    def test_an_installation_by_root_is_compared_with_its_identities(self):
        """身份凭据只有用 root 装的才有：那时少了要报错，换过一次也看得出来；没用 root 装的不要求。"""
        with mock.patch.object(checks.os, "geteuid", return_value=0):
            for missing, path in ((self.layout.identity, "user/approle.json"), (self.layout.agents, "openbao/secret_id")):
                with self.assertRaisesRegex(CheckFailed, missing.name):
                    self.snapshot()
                self.write(missing / path, "first-credential")
            before = self.snapshot()
            self.write(self.layout.agents / "openbao/secret_id", "second-credential")
            self.assertEqual(checks.changes(before, self.snapshot()), ["文件 data/agents/openbao/secret_id：变了（内容）"])

    def test_no_containers_is_an_error(self):
        self.containers = []
        with self.assertRaisesRegex(CheckFailed, "fleet-mw"):
            self.snapshot()

    def test_environment_variables_never_reach_the_snapshot(self):
        self.assertNotIn(APP_PASSWORD, json.dumps(self.snapshot()))

    def test_restarts_memory_kills_and_the_last_health_check_are_kept_for_troubleshooting(self):
        """kellen-workspace 的端到端冒烟按这几个键判断服务是不是起不来。"""
        def reported(item):
            state = checks.container_state(item)
            return tuple(state[key] for key in ("restarts", "oomKilled", "health", "healthOutput"))

        healthy = inspected("keycloak")
        self.assertEqual(reported(healthy), (0, False, "", ""))
        healthy["RestartCount"] = 3
        healthy["State"].update(OOMKilled=True, Health={"Status": "unhealthy", "Log": [{"Output": "old"}, {"Output": "new"}]})
        self.assertEqual(reported(healthy), (3, True, "unhealthy", "new"))

    def test_compose_run_leftovers_are_left_out(self):
        docker = FakeDocker(self.containers)
        checks.container_states(docker, "fleet-mw")
        self.assertIn("label=com.docker.compose.oneoff=False", docker.calls[0])


class VerifyTests(WorkDirectoryTests):
    def test_every_configuration_is_read_back_with_the_application_account(self):
        nacos, app, _ = self.clients()
        expected = sum(len(list((OPS / "nacos" / group).iterdir())) for group in checks.GROUPS)
        self.assertEqual(checks.verify_readback(nacos, app, self.layout), expected)

    def test_a_single_different_byte_fails_and_names_only_the_file(self):
        nacos, app, _ = self.clients()
        content, _ = self.fake.configs["DEFAULT_GROUP", "redis.yaml"]
        self.fake.store("DEFAULT_GROUP", "redis.yaml", content + "\n")
        with self.assertRaises(CheckFailed) as raised:
            checks.verify_readback(nacos, app, self.layout)
        self.assertEqual(str(raised.exception), "DEFAULT_GROUP 读回与渲染结果不一致：redis.yaml")

    def test_a_template_that_was_not_rendered_fails(self):
        nacos, app, _ = self.clients()
        (self.layout.rendered / "FLEET_SECURITY/fleet-security-policy.yaml").unlink()
        with self.assertRaisesRegex(CheckFailed, "fleet-security-policy.yaml"):
            checks.verify_readback(nacos, app, self.layout)

    def test_the_policy_group_check_passes_and_leaves_nothing_behind(self):
        nacos, app, admin = self.clients()
        before = dict(self.fake.configs)
        checks.verify_policy_group_is_read_only(nacos, app, admin)
        self.assertEqual(self.fake.configs, before)

    def test_an_application_account_that_can_write_the_policy_group_fails_and_is_cleaned_up(self):
        nacos, app, admin = self.clients()
        before = dict(self.fake.configs)
        self.fake.app_writes.add("FLEET_SECURITY")
        with self.assertRaisesRegex(CheckFailed, "写进了 FLEET_SECURITY"):
            checks.verify_policy_group_is_read_only(nacos, app, admin)
        self.assertEqual(self.fake.configs, before)

    def test_a_write_that_lands_behind_a_403_fails(self):
        nacos, app, admin = self.clients()
        self.fake.stores_what_it_rejects = True
        with self.assertRaisesRegex(CheckFailed, "内容却写进去了"):
            checks.verify_policy_group_is_read_only(nacos, app, admin)

    def test_a_403_without_working_controls_is_not_accepted_as_evidence(self):
        nacos, app, admin = self.clients()
        self.fake.app_writes = set()
        with self.assertRaisesRegex(CheckFailed, "DEFAULT_GROUP.*不能当证据"):
            checks.verify_policy_group_is_read_only(nacos, app, admin)
        self.fake.admin_writes = set()
        with self.assertRaisesRegex(CheckFailed, "管理员也写不进.*不能当证据"):
            checks.verify_policy_group_is_read_only(nacos, app, admin)

    def test_an_absence_the_administrator_could_not_have_seen_is_not_evidence(self):
        nacos, app, admin = self.clients()
        nacos.version = lambda group, data_id, token: None
        with self.assertRaisesRegex(CheckFailed, "读不到.*不能当证据"):
            checks.verify_policy_group_is_read_only(nacos, app, admin)

    def test_reading_without_a_token_must_be_rejected(self):
        nacos, _, _ = self.clients()
        checks.verify_anonymous_read_is_rejected(nacos, self.layout)
        self.fake.anonymous_reads = True
        with self.assertRaisesRegex(CheckFailed, "HTTP 200"):
            checks.verify_anonymous_read_is_rejected(nacos, self.layout)

    def test_a_failed_login_does_not_print_the_password(self):
        nacos, _, _ = self.clients()
        with self.assertRaises(CheckFailed) as raised:
            nacos.login("nacos", APP_PASSWORD)
        self.assertNotIn(APP_PASSWORD, str(raised.exception))

    def test_the_command_line_runs_all_three_checks_and_prints_no_values(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = checks.main(["verify", "--env", ENVIRONMENT, "--work-dir", str(self.layout.work)])
        self.assertEqual(code, 0)
        self.assertEqual(len(output.getvalue().splitlines()), 3)
        for value in (APP_PASSWORD, ADMIN_PASSWORD, "app-token", "admin-token"):
            self.assertNotIn(value, output.getvalue())


class ParameterFileTests(unittest.TestCase):
    def test_quotes_comments_and_equal_signs(self):
        self.assertEqual(checks.compose_parameters(
            "# 注释\n\nMW_A=plain\nMW_B='with # hash'\nMW_C=\"quoted\"\nMW_D=base64==\nMW_E=value # 说明\nMW_F=\n"),
            {"MW_A": "plain", "MW_B": "with # hash", "MW_C": "quoted", "MW_D": "base64==", "MW_E": "value", "MW_F": ""})


class RedactionTests(unittest.TestCase):
    def test_every_spelling_of_a_private_value_is_replaced_by_its_key_name(self):
        value = "p@ss/w+rd=\"1234"
        redactor = checks.Redactor({"MW_REDIS_PASSWORD": value})
        spellings = [value, quote(value, safe=""), json.dumps(value)[1:-1], base64.b64encode(value.encode()).decode(),
                     base64.urlsafe_b64encode(value.encode()).decode()]
        for spelling in spellings:
            with self.subTest(spelling=spelling):
                cleaned = redactor.clean(f"before {spelling} after")
                self.assertIn("<已遮:MW_REDIS_PASSWORD>", cleaned)
                self.assertNotIn(spelling.rstrip("="), cleaned)

    def test_a_value_that_starts_with_another_one_leaves_no_tail(self):
        redactor = checks.Redactor({"MW_SHORT_PASSWORD": "abcdefgh", "MW_LONG_PASSWORD": "abcdefgh-the-rest"})
        self.assertEqual(redactor.clean("x abcdefgh-the-rest y abcdefgh"), "x <已遮:MW_LONG_PASSWORD> y <已遮:MW_SHORT_PASSWORD>")

    def test_addresses_ports_and_names_stay_readable(self):
        for name, value in (("MW_ADVERTISE_HOST", "192.0.2.10"), ("GITHUB_OPENBAO_URI", "https://192.0.2.10:8200"),
                            ("GITHUB_NACOS_USERNAME", "github-ci-app"), ("MW_NACOS_MEMORY", "1024m"),
                            ("GITHUB_FLEET_HTTP_ANONYMOUS_PROBES", "true")):
            with self.subTest(name=name):
                self.assertTrue(checks.is_public(name, value))

    def test_unknown_keys_and_addresses_with_credentials_count_as_private(self):
        self.assertFalse(checks.is_public("GITHUB_SOMETHING_NEW", "value"))
        self.assertFalse(checks.is_public("GITHUB_RAG_ENGINE_URL", "https://user:password@engine.invalid"))
        for name in ("MW_NACOS_AUTH_TOKEN", "MW_NACOS_IDENTITY_KEY", "GITHUB_ROCKETMQ_USER_SECRET_KEY",
                     "GITHUB_KEYCLOAK_AI_CLIENT_SECRET", "GITHUB_QWEN_API_KEY", "GITHUB_MYBATIS_LICENSE"):
            with self.subTest(name=name):
                self.assertFalse(checks.is_public(name, "value"))

    def test_a_secret_too_short_to_redact_stops_the_collection(self):
        with self.assertRaisesRegex(CheckFailed, "MW_REDIS_PASSWORD"):
            checks.Redactor({"MW_REDIS_PASSWORD": "short"})
        self.assertEqual(checks.Redactor({"MW_NACOS_HEAP": "512m", "MW_EMPTY_PASSWORD": ""}).clean("heap 512m"), "heap 512m")

    def test_credentials_created_at_run_time_are_recognised_by_shape(self):
        redactor = checks.Redactor({})
        jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl"
        key = "-----BEGIN PRIVATE" + " KEY-----\nabc\n-----END PRIVATE" + " KEY-----"
        for text in (jwt, "s." + "A1b2" * 6, "hvs." + "A1b2" * 6, "Authorization: Bearer opaque-token-value", key):
            with self.subTest(text=text[:12]):
                self.assertIn("<已遮", redactor.clean(text))
                self.assertNotIn(text, redactor.clean(text))

    def test_abbreviated_logger_names_are_not_mistaken_for_tokens(self):
        line = "INFO o.s.ConfigServletWebServerApplicationContext : started"
        self.assertEqual(checks.Redactor({}).clean(line), line)

    def test_every_string_in_the_openbao_initialisation_output_is_private(self):
        values = checks.leaf_values("init.json", json.dumps(
            {"root_token": "s.root-token-value", "recovery_keys_b64": ["a2V5LW9uZS12YWx1ZQ=="], "shares": 5}))
        self.assertEqual(set(values.values()), {"s.root-token-value", "a2V5LW9uZS12YWx1ZQ=="})
        self.assertEqual(set(checks.leaf_values("root-token", "s.root-token-value\n").values()), {"s.root-token-value"})


class CollectTests(WorkDirectoryTests):
    def collect(self, read_tree, extra=()):
        output = self.layout.work / "diagnostics"
        docker = FakeDocker([inspected("rocketmq-broker"), inspected("openbao")], {
            "rocketmq-broker-id": f"login with {APP_PASSWORD}\n", "rocketmq-broker-id:file": "redis-password-123456\n",
            "openbao-id": "root token s.root-token-value, user seeded-user-password\n"})
        written = checks.collect(self.layout, output, docker, "fleet-mw", 100, extra=extra, read_tree=read_tree)
        return written, {name: (output / name).read_text(encoding="utf-8") for name in written}

    def test_logs_are_redacted_before_they_reach_the_disk(self):
        written, texts = self.collect(lambda location: {"root-token": "s.root-token-value\n"})
        self.assertEqual(texts["logs/rocketmq-broker.log"], "login with <已遮:GITHUB_NACOS_PASSWORD>\n")
        self.assertEqual(texts["logs/rocketmq-broker-broker.log"], "<已遮:MW_REDIS_PASSWORD>\n")
        self.assertNotIn("root-token-value", texts["logs/openbao.log"])
        for text in texts.values():
            for value in (APP_PASSWORD, ADMIN_PASSWORD, "redis-password-123456"):
                self.assertNotIn(value, text)

    def test_the_caller_can_name_containers_that_also_log_to_a_file(self):
        """kellen-workspace 的端到端给 message 另开了一份选路日志，只写在容器的文件里。"""
        docker = FakeDocker([inspected("message"), inspected("user")], {"message-id:file": f"route {APP_PASSWORD}\n"})
        output = self.layout.work / "diagnostics"
        written = checks.collect_containers(output, checks.Redactor({"GITHUB_NACOS_PASSWORD": APP_PASSWORD}), docker,
                                            "fleet-services", 100, file_logs={"message": "/tmp/routes.json"})
        self.assertEqual(written, ["containers.json", "logs/message.log", "logs/message-routes.log", "logs/user.log"])
        self.assertEqual((output / "logs/message-routes.log").read_text(encoding="utf-8"), "route <已遮:GITHUB_NACOS_PASSWORD>\n")
        self.assertIn(("exec", "message-id", "tail", "-n", "100", "/tmp/routes.json"), docker.calls)

    def test_the_logs_the_tools_left_behind_are_collected_too(self):
        """check、provision 没做成时控制台上只有一句，细节在这几份文件里；它们随执行器一起没了就查不了。"""
        names = ("last-check-failure.log", "last-provision-failure.log", "last-nacos-sync.log")
        for name in names:
            folder = self.layout.environment_file.parent if name == "last-nacos-sync.log" else self.layout.middleware
            self.write(folder / name, f"complained about {APP_PASSWORD}\n")
        texts = self.collect(lambda location: {})[1]
        for name in names:
            with self.subTest(name=name):
                self.assertEqual(texts.get(name), "complained about <已遮:GITHUB_NACOS_PASSWORD>\n")

    def test_containers_of_another_project_are_collected_next_to_it(self):
        """演练里真起来的那个服务在另一个 Compose 项目里，它起不来时要看的就是它的日志。"""
        output, docker = self.layout.work / "diagnostics", FakeDocker([inspected("user")], {"user-id": f"login with {APP_PASSWORD}\n"})
        written = checks.collect(self.layout, output, docker, "fleet-mw", 100, read_tree=lambda location: {}, also=["fleet-services"])
        self.assertEqual(["containers.json", "logs/user.log", "fleet-services/containers.json", "fleet-services/logs/user.log"], written)
        self.assertEqual("login with <已遮:GITHUB_NACOS_PASSWORD>\n", (output / "fleet-services/logs/user.log").read_text(encoding="utf-8"))
        self.assertEqual(["fleet-mw", "fleet-services"], [word.rpartition("=")[2] for call in docker.calls for word in call
                                                          if word.startswith("label=com.docker.compose.project=")])

    def test_prometheus_is_asked_about_its_targets(self):
        """一个目标为什么抓不到，它不写进日志，只在目标列表里说。"""
        output, docker = self.layout.work / "diagnostics", FakeDocker([inspected("prometheus")], {
            "prometheus-id:file": f"421 Misdirected Request for {APP_PASSWORD}\n"})
        written = checks.collect(self.layout, output, docker, "fleet-mw", 100, read_tree=lambda location: {})
        self.assertEqual(["containers.json", "logs/prometheus.log", "logs/prometheus-targets.log"], written)
        self.assertEqual("421 Misdirected Request for <已遮:GITHUB_NACOS_PASSWORD>\n", (output / written[-1]).read_text(encoding="utf-8"))
        self.assertEqual("http://127.0.0.1:9090/api/v1/targets?state=active", docker.calls[-1][-1])

    def test_values_from_extra_files_are_redacted_as_well(self):
        read_tree = {self.layout.operator: {"root-token": "s.root-token-value"},
                     Path("seed.json"): {"seed.json": json.dumps({"password": "seeded-user-password"})}}
        _, texts = self.collect(lambda location: read_tree.get(location, {}), extra=[Path("seed.json")])
        self.assertEqual(texts["logs/openbao.log"], "root token <已遮:root-token#0>, user <已遮:seed.json#0>\n")

    def test_identity_credentials_are_redacted_as_well(self):
        read_tree = {self.layout.agents: {"agents/openbao/secret_id": "s.root-token-value"},
                     self.layout.identity: {"identity/user/approle.json": json.dumps({"secret_id": "seeded-user-password"})}}
        _, texts = self.collect(lambda location: read_tree.get(location, {}))
        self.assertEqual(texts["logs/openbao.log"],
                         "root token <已遮:agents/openbao/secret_id#0>, user <已遮:identity/user/approle.json#0>\n")

    def test_nothing_is_collected_when_a_private_file_cannot_be_read(self):
        def denied(location):
            raise CheckFailed("列不出 operator")
        written, texts = self.collect(denied)
        self.assertEqual(written, ["not-collected.txt"])
        self.assertIn("operator", texts["not-collected.txt"])

    def test_a_loosely_protected_environment_file_stops_the_collection(self):
        os.chmod(self.layout.environment_file, 0o644)
        written, _ = self.collect(lambda location: {})
        self.assertEqual(written, ["not-collected.txt"])

    def test_private_directories_and_single_files_are_read_with_their_relative_names(self):
        self.write(self.layout.operator / "nested/init.json", "{}")
        self.assertEqual(checks.read_private_tree(self.layout.operator, prefix=[]), {"operator/nested/init.json": "{}"})
        self.assertEqual(checks.read_private_tree(self.layout.operator / "nested/init.json", prefix=[]), {"init.json": "{}"})
        self.assertEqual(checks.read_private_tree(self.layout.work / "missing", prefix=[]), {})

    def test_a_directory_that_cannot_be_listed_is_an_error_not_an_empty_one(self):
        with self.assertRaisesRegex(CheckFailed, "operator"):
            checks.read_private_tree(self.layout.operator, prefix=["false"])
        with self.assertRaisesRegex(CheckFailed, "sudo"):
            checks.read_private_tree(self.layout.operator, prefix=["no-such-command-for-this-test"])


class RenewalTests(unittest.TestCase):
    """看证书自己换两次：命令记下来，时钟与对外的证书都是假的。"""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.cache = Path(temporary.name) / "agent-cache.pem"
        self.cache.write_text("常驻代理留下的")
        self.events, self.now = [], 0
        for name, value in (("monotonic", lambda: self.now), ("sleep", self.sleep)):
            patcher = mock.patch.object(checks.time, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds

    def command(self, *arguments):
        self.events.append((*arguments[:1], arguments[-1], self.cache.exists()))
        if arguments[0] == "run":
            self.assertIn("LISTENER_TTL=180s", arguments)
            self.cache.write_text("临时代理留下的")

    def test_the_certificate_changes_twice_and_the_resident_agent_is_back(self):
        certificates = itertools.chain(["常驻"] * 3, [OSError("正在重读"), "第一张"], ["第一张"] * 30, itertools.repeat("第二张"))
        checks.watch_renewal(self.command, self.command, self.cache, self.reader(certificates, last=["第三张"]), lambda: "同一次启动", lifetime=180)
        # 每次换代理之前都把上一个留下的缓存删掉：有缓存它就不会当场去签。
        self.assertEqual(self.events, [("stop", "openbao-agent", True), ("run", "openbao-agent", False),
                                       ("rm", checks.TEMPORARY_AGENT, True), ("start", "openbao-agent", False)])

    def reader(self, certificates, last=()):
        """依次读到这些；常驻的代理再起来以后读到 last 的。"""
        last = iter(last)

        def read():
            found = next(last) if self.events[-1:] and self.events[-1][0] == "start" else next(certificates)
            if isinstance(found, OSError):
                raise found
            return found
        return read

    def test_an_openbao_that_was_restarted_for_it_fails(self):
        """换证书只该让 OpenBao 重读。重启过一次也会换上新证书，光看证书看不出来。"""
        certificates = itertools.chain(["常驻"], ["第一张"], itertools.repeat("第二张"))
        runs = iter(["第一次启动", "第二次启动"])
        with self.assertRaisesRegex(CheckFailed, "重启"):
            checks.watch_renewal(self.command, self.command, self.cache, self.reader(certificates, last=["第三张"]), lambda: next(runs))

    def test_a_certificate_that_is_not_renewed_in_time_fails_and_the_resident_agent_is_back(self):
        certificates = itertools.chain(["常驻"], itertools.repeat("第一张"))
        with self.assertRaisesRegex(CheckFailed, "到期之前"):
            checks.watch_renewal(self.command, self.command, self.cache, self.reader(certificates), lambda: "同一次启动", lifetime=180)
        self.assertLess(self.now, 600)
        self.assertEqual([event[0] for event in self.events], ["stop", "run", "rm", "start"])


class BrokenAgentTests(WorkDirectoryTests):
    """把证书代理的凭据弄坏：要看它反复重启，status 也要报得出来。容器与时钟是假的。"""

    def setUp(self):
        super().setUp()
        self.secret = self.layout.agents / "openbao/secret_id"
        self.write(self.secret, "good-credential")
        self.agent, self.crashes, self.now = inspected("openbao-agent"), False, 0
        self.agent["RestartCount"] = 9  # 以前重启过几次
        for name, value in (("monotonic", lambda: self.now), ("sleep", self.sleep)):
            patcher = mock.patch.object(checks.time, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds
        self.agent["RestartCount"] += self.crashes

    def docker(self, *arguments, **options):
        if arguments == ("restart", "openbao-agent-id"):
            self.assertNotEqual("good-credential", self.secret.read_text())
            self.agent["RestartCount"], self.crashes = 0, self.exits
            return ""
        return FakeDocker([self.agent, inspected("openbao")])(*arguments, **options)

    def break_agent(self, exits=True, status=4):
        self.exits = exits
        checks.break_agent(self.layout, self.docker, "fleet-mw", lambda: status)

    def test_it_waits_until_openbao_would_have_locked_the_role(self):
        """缺省连错 5 次就锁：失败得不够多，后面那次重新登记成功也证明不了什么。"""
        self.break_agent()
        self.assertGreater(self.agent["RestartCount"], 5)
        self.assertEqual(0o600, self.secret.stat().st_mode & 0o777)

    def test_an_agent_that_only_keeps_trying_fails(self):
        with self.assertRaisesRegex(CheckFailed, "看不出来"):
            self.break_agent(exits=False)

    def test_a_status_that_says_all_is_well_fails(self):
        with self.assertRaisesRegex(CheckFailed, "status"):
            self.break_agent(status=0)


class ObserveTests(WorkDirectoryTests):
    """真起来一个服务以后，按链路号把它的一次请求找回来，再看它的日志与指标。容器、两个存储与时钟都是假的。"""

    def setUp(self):
        super().setUp()
        self.stores = FakeStores()
        self.addCleanup(self.stores.close)
        host, _, port = self.stores.address.partition(":")
        self.write(self.layout.parameters, f"MW_PROJECT=fleet-mw\nMW_ADVERTISE_HOST={host}\nMW_JAEGER_PORT={port}\n"
                   f"MW_ELASTICSEARCH_PORT={port}\nMW_ELASTICSEARCH_READER_PASSWORD=reader-password-123456\n")
        self.status, self.series, self.targets, self.now = "200", [{}], [], 0
        self.running("user")
        for target, name, value in ((checks.time, "monotonic", lambda: self.now), (checks.time, "sleep", self.sleep),
                                    (checks, "Docker", lambda command: self.docker)):
            patcher = mock.patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds

    def running(self, service):
        self.service, self.reports = service, {"service.name": service, "deployment.environment.name": ENVIRONMENT}

    def docker(self, *arguments, merge=False):
        if arguments[:2] == ("exec", self.service + "-id"):
            address = {"user": "https://localhost:7500/actuator/health/readiness", "rag-engine": "http://127.0.0.1:8091/health"}[self.service]
            self.assertIn(address, " ".join(arguments))
            trace, = re.findall(r"\b00-([0-9a-f]{32})-[0-9a-f]{16}-01$", "\n".join(arguments), re.M)
            self.stores.traces[trace] = [reported(self.reports)]
            return self.status
        if arguments[:2] == ("exec", "prometheus-id") and "/targets?" in arguments[-1]:
            self.assertTrue(arguments[-1].endswith("&scrapePool=fleet-" + self.service), arguments[-1])
            return json.dumps({"status": "success", "data": {"activeTargets": self.targets}})
        if arguments[:2] == ("exec", "prometheus-id"):
            self.assertIn("query=" + quote(f'up{{job="fleet-{self.service}"}} == 1'), arguments[-1])
            return json.dumps({"status": "success", "data": {"resultType": "vector", "result": self.series}})
        projects = {"fleet-mw": inspected("prometheus"), "fleet-services": inspected(self.service)}
        return FakeDocker([item for project, item in projects.items() if arguments[0] == "inspect"
                           or "label=com.docker.compose.project=" + project in arguments])(*arguments)

    def observe(self, *arguments):
        output, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(error):
            code = checks.main(["observe", "--env", ENVIRONMENT, "--work-dir", str(self.layout.work), *arguments])
        self.assertNotIn("reader-password", output.getvalue() + error.getvalue())
        return code, output.getvalue() + error.getvalue()

    def test_one_request_is_found_again_with_its_logs_and_metrics(self):
        self.stores.late = 3  # 报上去的过一会儿才查得到
        code, output = self.observe()
        self.assertEqual(0, code, output)
        self.assertEqual((1, 15), (len(self.stores.traces), self.now))
        query, = self.stores.queries
        for part in ('Resource.service.name:"user"', 'Resource.deployment.environment.name:"github-ci"',
                     "_exists_:Resource.service.version", 'NOT Resource.service.version:"unknown"'):
            self.assertIn(part, query)

    def test_the_engine_is_found_the_same_way(self):
        """引擎的镜像里没有 curl，要用别的办法请求它；找的地方一样。"""
        self.running("rag-engine")
        code, output = self.observe("--service", "rag-engine")
        self.assertEqual(0, code, output)
        self.assertIn("rag-engine 的一次请求", output)
        self.assertEqual(1, len(self.stores.traces))
        self.assertIn('Resource.service.name:"rag-engine"', self.stores.queries[0])

    def test_the_request_to_the_engine_is_one_its_image_can_make(self):
        """真的跑一遍那段 Python：打印状态码，带上链路号。"""
        asked = []

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                asked.append((self.path, self.headers["traceparent"]))
                self.send_response(200)
                self.end_headers()

            def log_message(self, *arguments):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            threading.Thread(target=server.serve_forever, daemon=True).start()
            program, *arguments = checks.REQUESTS["rag-engine"]("00-aa-bb-01")
            self.assertEqual("python", program)
            arguments = [argument.replace("127.0.0.1:8091", f"127.0.0.1:{server.server_port}") for argument in arguments]
            printed = subprocess.run([sys.executable, *arguments], capture_output=True, text=True, timeout=60).stdout
            server.shutdown()
        self.assertEqual(("200", [("/health", "00-aa-bb-01")]), (printed.strip(), asked))

    def test_a_trace_names_the_services_of_this_environment_it_went_through(self):
        """一次请求经过几个服务，就有几个名字。别的环境报的不算；查不到的，一个都没有。"""
        host, _, port = self.stores.address.partition(":")
        parameters, trace = {"MW_ADVERTISE_HOST": host, "MW_JAEGER_PORT": port}, "a" * 32
        self.stores.traces[trace] = [reported({"service.name": name, "deployment.environment.name": environment}) for name, environment in (
            ("gateway", ENVIRONMENT), ("message", ENVIRONMENT), ("message", ENVIRONMENT), ("user", "another"))]
        self.assertEqual({"gateway", "message"}, checks.traced_services(self.layout, parameters, trace))
        self.assertEqual(set(), checks.traced_services(self.layout, parameters, "b" * 32))

    def test_what_did_not_arrive_is_named(self):
        for change, reason in (({"status": "503"}, "就绪端点"), ({"reports": {}}, "Jaeger"),
                               ({"reports": {"service.name": "user", "deployment.environment.name": "another"}}, "Jaeger"),
                               ({"reports": {"service.name": "report", "deployment.environment.name": ENVIRONMENT}}, "Jaeger"),
                               ({"series": []}, "Prometheus"), ({"logs": 0}, "日志库")):
            with self.subTest(change=change):
                before = {name: getattr(self, name) for name in ("status", "reports", "series")}
                self.stores.logs = change.get("logs", 3)
                for name, value in change.items():
                    setattr(self, name, value)
                code, output = self.observe()
                self.assertEqual(1, code)
                self.assertIn(reason, output)
                for name, value in before.items():
                    setattr(self, name, value)

    def test_prometheus_says_why_it_got_nothing(self):
        """不带出来就只能猜。它说的话里有私有值的，照样遮掉。"""
        self.series = []
        for targets, said in (([{"health": "down", "lastError": "cannot fetch token: 421 Misdirected Request, reader-password-123456"}],
                               "421 Misdirected Request"),
                              ([{"health": "unknown", "lastError": ""}], "unknown"), ([], "没有这个目标")):
            with self.subTest(said=said):
                self.targets = targets
                code, output = self.observe()
                self.assertEqual(1, code)
                self.assertIn(said, output)


class OutageTests(WorkDirectoryTests):
    """停掉日志库与 Jaeger 一会儿：停着的时候服务写的、报的，它们回来以后要一条不少。容器、两个存储与时钟都是假的。"""

    def setUp(self):
        super().setUp()
        self.stores = FakeStores()
        self.addCleanup(self.stores.close)
        host, _, port = self.stores.address.partition(":")
        self.write(self.layout.parameters, f"MW_PROJECT=fleet-mw\nMW_ADVERTISE_HOST={host}\nMW_JAEGER_PORT={port}\n"
                   f"MW_ELASTICSEARCH_PORT={port}\nMW_ELASTICSEARCH_READER_PASSWORD=reader-password-123456\n")
        self.begin()
        for target, name, value in ((checks.time, "monotonic", lambda: self.now), (checks.time, "time", lambda: self.now),
                                    (checks.time, "sleep", self.sleep), (checks, "Docker", lambda command: self.docker)):
            patcher = mock.patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def begin(self, written=2, arriving=2, back=("elasticsearch", "jaeger"), healthy=True, rolled=False, kept=True, status="200"):
        """定下这一次：它们停着时服务写几行，事后库里最多有几条，哪几个回得来，服务重启以后健不健康，中途换没换日志文件，那条链路
        留没留住，服务答应得对不对。"""
        self.now, self.events, self.ready, self.stores.logs, self.stores.queries = 1_798_700_000.5, [], {}, 0, []
        self.plan = {"written": written, "arriving": arriving, "back": back, "healthy": healthy, "rolled": rolled, "kept": kept, "status": status}
        self.stores.traces.clear()
        self.log = self.layout.work / "data/service-logs/user.json"
        for path in self.log.parent.glob("*") if self.log.parent.is_dir() else ():
            path.unlink()
        self.write(self.log, "")
        self.report()

    def report(self, count=1):
        """服务这时写几行日志。"""
        moment = datetime.fromtimestamp(self.now, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
        with self.log.open("a", encoding="utf-8") as stream:
            stream.write((json.dumps({"@timestamp": moment, "message": "什么都行"}, ensure_ascii=False) + "\n") * count)

    def sleep(self, seconds):
        self.now += seconds
        if self.healthy("elasticsearch"):
            self.stores.logs = min(self.plan["arriving"], self.stores.logs + 1)

    def healthy(self, service):
        return service in self.ready and self.now >= self.ready[service]

    def docker(self, *arguments, merge=False):
        if arguments[0] in ("stop", "start", "restart", "exec"):
            self.events.append((arguments[:2] if arguments[0] == "exec" else arguments, self.now))
            self.now += 5
        if arguments[:2] == ("exec", "user-id"):
            self.trace, = re.findall(r"\b00-([0-9a-f]{32})-[0-9a-f]{16}-01$", "\n".join(arguments), re.M)
            return self.plan["status"]
        if arguments == ("restart", "user-id"):
            self.report(self.plan["written"])
            if self.plan["rolled"]:
                with gzip.open(self.log.with_name("user.json.2026-12-31.0.gz"), "wb") as old:
                    old.write(self.log.read_bytes())
                self.write(self.log, "")
            self.ready["user"] = self.now + (20 if self.plan["healthy"] else 10_000)
        if arguments == ("start", "elasticsearch-id", "jaeger-id"):
            self.report(5)  # 起回来以后写的，不在要核对的那一段里
            with self.log.open("a", encoding="utf-8") as stream:
                stream.write('{"@timestamp": "2026-12')
            self.ready.update({name: self.now + (20 if name in self.plan["back"] else 10_000) for name in ("elasticsearch", "jaeger")})
            if self.plan["kept"]:
                self.stores.traces[self.trace] = [reported({"service.name": "user", "deployment.environment.name": ENVIRONMENT})]
        if arguments[0] in ("stop", "start", "restart"):
            return ""
        containers = []
        for service, project in {"elasticsearch": "fleet-mw", "jaeger": "fleet-mw", "user": "fleet-services"}.items():
            if arguments[0] == "inspect" or "label=com.docker.compose.project=" + project in arguments:
                containers.append(inspected(service))
                containers[-1]["State"]["Health"] = {"Status": "healthy" if self.healthy(service) else "starting"}
        return FakeDocker(containers)(*arguments)

    def outage(self):
        output, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(error):
            code = checks.main(["outage", "--env", ENVIRONMENT, "--work-dir", str(self.layout.work)])
        self.assertNotIn("reader-password", output.getvalue() + error.getvalue())
        return code, output.getvalue() + error.getvalue()

    def test_everything_written_while_the_stores_were_away_is_looked_for(self):
        for rolled in (False, True):  # 停着的时候正好换了日志文件，旧的那份是压缩过的
            self.begin(rolled=rolled)
            code, output = self.outage()
            with self.subTest(rolled=rolled):
                self.assertEqual(0, code, output)
                self.assertIn(" 2 条", output)
                self.assertEqual([("stop", "elasticsearch-id", "jaeger-id"), ("exec", "user-id"), ("restart", "user-id"),
                                  ("start", "elasticsearch-id", "jaeger-id")], [event for event, _ in self.events])
                stopped, asked, restarted, started = (moment for _, moment in self.events)
                first, last = re.fullmatch(r'Resource\.service\.name:"user" AND @timestamp:\[(\S+) TO (\S+)\}', self.stores.queries[-1]).groups()
                self.assertTrue(stopped <= checks.bootstrap._timestamp(first) <= restarted + 5)
                self.assertTrue(restarted + 5 < checks.bootstrap._timestamp(last) <= started)
                # 服务每隔几秒才报一批：重启它之前要等它报出去，之后还要停得够久，只再试十几秒的话这时早丢了。
                self.assertGreater(restarted - asked, 10)
                self.assertGreater(started - restarted, 30)

    def test_what_cannot_be_shown_is_a_failure_and_the_stores_are_running_again(self):
        for change, reason in (({"arriving": 1}, "没有补齐"), ({"written": 0}, "一行日志都没有写"),
                               ({"back": ("jaeger",)}, "elasticsearch 起回来以后没有健康"),
                               ({"back": ("elasticsearch",)}, "jaeger 起回来以后没有健康"),
                               ({"healthy": False}, "user 重启以后"), ({"kept": False}, "那条链路"), ({"status": "503"}, "就绪端点")):
            self.begin(**change)
            code, output = self.outage()
            with self.subTest(change=change):
                self.assertEqual(1, code, output)
                self.assertIn(reason, output)
                self.assertEqual(("start", "elasticsearch-id", "jaeger-id"), self.events[-1][0])


class WorkflowTests(unittest.TestCase):
    """演练工作流里容易悄悄失效的几处。"""

    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text(encoding="utf-8")
        cls.document = yaml_json(cls.text)
        # YAML 1.1 把键名 on 读成布尔值，转成 JSON 之后是 "true"。
        cls.triggers = cls.document.get("on") or cls.document["true"]
        cls.steps = {step["name"]: step for job in cls.document["jobs"].values() for step in job["steps"]}

    def test_it_runs_on_every_branch_when_a_rehearsed_directory_changes(self):
        self.assertIn("workflow_dispatch", self.triggers)
        self.assertEqual(self.triggers["push"]["branches"], ["**"])
        self.assertLessEqual({"ops/compose/**", "ops/scripts/**", "ops/nacos/**", "ops/keycloak/**", "ops/openbao/**",
                              ".github/workflows/middleware-rehearsal.yml"}, set(self.triggers["push"]["paths"]))

    def test_both_passes_run_the_same_command(self):
        first, second = (self.steps[name]["run"] for name in ("Install everything from scratch", "Run everything again"))
        self.assertIn("ops/scripts/fresh_environment.py", first)
        self.assertEqual(first, second)

    def test_the_snapshot_is_taken_between_the_two_passes(self):
        order = [list(self.steps).index(name) for name in (
            "Install everything from scratch", "Take a snapshot", "Run everything again", "Compare with the snapshot")]
        self.assertEqual(order, sorted(order))

    def run_with(self, name, *files):
        """这一步叠的正好是这几份编排，它们必填的变量到这一步都写进了 .env。返回这一步的命令。"""
        run, order = self.steps[name]["run"], list(self.steps)
        self.assertIn("COMPOSE_FILE=" + ":".join(files) + "\n", re.sub(r"#'.*", "", run))
        needed = {key for file in files for key in re.findall(
            r"(?<!\$)\$\{(FLEET_\w+):\?", (OPS / "compose/services" / file).read_text(encoding="utf-8"))}
        written = "\n".join(self.steps[step].get("run", "") for step in order[:order.index(name) + 1])
        self.assertEqual(set(), needed - set(re.findall(r"(?m)^\s*(FLEET_\w+)=", written)))
        return run

    def pinned(self, step):
        """这一步用到的镜像，都按摘要钉住。"""
        return {re.fullmatch(r"([a-z-]+)@sha256:[0-9a-f]{64}", image).group(1) for image in step["env"].values()}

    ONE_SERVICE = "Run one service with the monitoring overlay and find what it reports"

    def test_one_service_runs_with_the_monitoring_overlay(self):
        """中间件都健康，不等于服务的监控接上了：真起一个服务，照说明叠上那份文件，再把它报的找回来。"""
        step = self.steps[self.ONE_SERVICE]
        self.assertEqual({"user"}, self.pinned(step))
        self.run_with(self.ONE_SERVICE, "compose.yaml", "compose.monitoring.yaml")
        self.assertLess(step["run"].index("rehearsal_checks.py observe"), step["run"].index("抓得到指标的有 1 个"))
        self.assertIn("最近一小时有日志进库的有 1 个", step["run"])
        self.assertIn("--also fleet-services", self.steps["Collect redacted diagnostics of the installation"]["run"])

    CONSOLE = "Run the console and open it the way a browser does"
    OFFICIAL = "Switch the console to a certificate from another authority"
    ENGINE = "Run the RAG engine behind its entrance and reach it the way rag does"
    RESTART = "Restart Docker and wait for everything to come back"

    def test_every_optional_group_is_installed_where_it_can_run(self):
        """引擎与 OCR 只有 x86_64 的镜像。另一种机器上逐个写别的分组，一个都不能少；写 all 在那里会被拒绝。"""
        profiles = {entry["architecture"]: entry["profiles"] for entry in self.document["jobs"]["installer"]["strategy"]["matrix"]["include"]}
        self.assertEqual({"amd64": "all", "arm64": ",".join(group for group in GROUPS if group not in GROUP_PLATFORMS)}, profiles)
        run = self.steps["Install with the installer image"]["run"]
        self.assertIn("--profiles ${{ matrix.profiles }}", run)
        # 开了 web，网关对外的地址与管理台来源由它给，再用 --set 填会被拒绝
        self.assertIn('--public-host "$PUBLIC_HOST"', run)
        self.assertNotIn("--set", run)

    def test_the_console_is_opened_the_way_a_browser_does(self):
        """真起管理后台与网关，两种机器上都从对外的口走一遍；网关自己的端口只开在本机。"""
        step = self.steps[self.CONSOLE]
        self.assertNotIn("if", step)
        self.assertEqual({"gateway", "admin-web"}, self.pinned(step))
        run = self.run_with(self.CONSOLE, "compose.yaml", "compose.web.yaml", "compose.monitoring.yaml")
        self.assertIn("\nFLEET_GATEWAY_PUBLISH=127.0.0.1:7100\n", run)
        self.assertLess(run.index("docker compose up"), run.index("ops/scripts/check_web.py"))

    def test_the_console_moves_to_another_certificate(self):
        """照说明换一次正式证书：放好三个文件、重跑、浏览器连的三处都换上，服务重启以后也信得过。先放一张错的，又赶上 Keycloak 的参数变了：
        要在动容器之前停下，登录页照旧打得开。换上以后拿走一次，退回自己签的也接着能用。最后再换上，后面的步骤接着用它。"""
        run, names = self.steps[self.OFFICIAL]["run"], list(self.steps)
        sample = (OPS / "compose/middleware/hosts/linux.env.example").read_text(encoding="utf-8")
        ports = [re.search(rf"^MW_{name}_PORT=(\d+)", sample, re.M).group(1) for name in ("KEYCLOAK", "RUSTFS", "WEB")]
        self.assertIn(f"for port in {' '.join(ports)}; do", run)
        self.assertIn("五分钟了还没有换上", run)  # 有一处换不上就停下来说是哪一处，不等到整步超时
        again, switched, position = '$INSTALLER --work-dir "$WORK_DIR"', 'served_by "$certificates/authority.pem"', 0
        for part in ("\nplace stranger\n", "s/^MW_KEYCLOAK_MEMORY=", f"\nif {again}; then exit 1; fi\ncheck\n", "/middleware/.env.before",
                     f"\nplace console\n{again}\n{switched}\n", "docker compose restart user gateway", "\ncheck\n",
                     "\nsudo rm ", f'\n{again}\nserved_by "$WORK_DIR/data/public/bootstrap-ca.pem"\ncheck\n',
                     f"\nplace console\n{again}\n{switched}\ncheck\n"):
            self.assertIn(part, run[position:])
            position = run.index(part, position) + 1
        self.assertEqual({"cert.pem", "key.pem", "ca.pem"}, set(re.findall(r"/data/tls/public/(\S+?)\"", run)))
        self.assertTrue(names.index(self.CONSOLE) < names.index(self.OFFICIAL) < names.index(self.ENGINE))

    def test_the_console_comes_back_after_docker_was_restarted(self):
        names, again = list(self.steps), "Open the console again after the restart"
        self.assertNotIn("if", self.steps[again])
        # 照说明里没有仓库检出的办法，用安装镜像跑同一个程序
        self.assertRegex(self.steps[again]["run"], r"fleet-installer:rehearsal \\\n\s*/opt/fleet/ops/scripts/check_web\.py")
        self.assertLess(names.index(self.RESTART), names.index(again))

    def test_the_engine_runs_and_is_reached_through_its_entrance(self):
        """真起引擎、OCR、入口与证书代理，再照 rag 走的路核对；它报的链路、日志、指标也要找得回来。"""
        step = self.steps[self.ENGINE]
        self.assertEqual("matrix.architecture == 'amd64'", step["if"])
        self.assertEqual({"rag", "rag-engine", "rag-ocr"}, self.pinned(step))
        self.run_with(self.ENGINE, "compose.yaml", "compose.web.yaml", "compose.engine.yaml", "compose.monitoring.yaml")
        order = [step["run"].index(part) for part in ("docker compose up", "Settings.model_fields", "check_engine.py",
                                                      "observe --service rag-engine", "RAG 引擎的指标抓得到")]
        self.assertEqual(order, sorted(order))

    def test_a_collection_from_before_the_engine_is_prepared_as_the_check_says(self):
        """没有引擎时传过文件的，开了引擎要补一次。真建一个那时候的集合：核对要报出来，照它给的命令跑过就要好。"""
        run = self.steps[self.ENGINE]["run"]
        order = [run.index(part) for part in ("--request PUT", "/collections/${FLEET_ENVIRONMENT//-/_}_rag", 'test "$code" = 1',
                                              "grep -o 'docker compose exec rag-engine .*'", "${prepare/exec/exec -T}")]
        self.assertEqual(order, sorted(order))
        checks = [found.start() for found in re.finditer(r"(?m)^check$", run)]
        self.assertTrue(len(checks) == 2 and checks[0] < order[0] and order[-1] < checks[1], checks)

    def test_the_engine_comes_back_after_docker_was_restarted(self):
        """它的证书只在内存盘上，重启以后要自己重新取；那时 OpenBao、图库也都还在起。"""
        names = list(self.steps)
        again = "Reach the RAG engine again after the restart"
        self.assertEqual("matrix.architecture == 'amd64'", self.steps[again]["if"])
        # 照说明里没有仓库检出的办法，用安装镜像跑同一个程序
        self.assertRegex(self.steps[again]["run"], r"fleet-installer:rehearsal \\\n\s*/opt/fleet/ops/scripts/check_engine\.py")
        self.assertTrue(names.index(self.ENGINE) < names.index(self.RESTART) < names.index(again))

    def test_the_stores_go_away_while_a_service_is_running(self):
        away = "Stop the log store and Jaeger for a while and find what was reported meanwhile"
        self.assertIn(away, self.steps)
        self.assertIn("rehearsal_checks.py outage", self.steps[away]["run"])
        order = [list(self.steps).index(name) for name in ("Run one service with the monitoring overlay and find what it reports", away,
                                                           "Restart Docker and wait for everything to come back")]
        self.assertEqual(order, sorted(order))

    ONE_COMMAND = "Install and start everything with one command"
    PINNED = "Choose every image by its digest"
    SAVED, CUT = "Save every image on a machine with a network", "Remove every image and cut the network"
    CHANGED = "Change a port, open another group, fill in the model keys and run it again"
    USED = "Upload a table and ask about it"
    SWAPPED = "Swap in the groups there was no room for, still without a network"
    NOTED, LEAVING = "Note what tried to leave while it was being installed", "Find nothing that tried to leave"

    def in_order(self, text, *parts):
        """这几段都在，前后次序也对。"""
        position = 0
        for part in parts:
            self.assertIn(part, text[position:])
            position = text.index(part, position) + 1

    def test_one_command_brings_up_everything_there_is_room_for(self):
        """监控与 Kibana 和 9 个服务一起，执行器的内存放不下，它们在另一个任务里；控制台留到后面才开。别的分组、每一个镜像，一个都不能少。"""
        pins, run = self.steps[self.PINNED], self.steps[self.ONE_COMMAND]["run"]
        self.assertEqual(set(GROUPS) - {"monitoring", "kibana", "console"}, self.groups(run))
        self.assertEqual({name for name, _ in IMAGES.values()}, self.pinned(pins))
        self.assertEqual(set(IMAGES), set(re.findall(r"(?m)^(FLEET_\w+)=", pins["run"])))
        for part in ('--public-host "$PUBLIC_HOST"', "--images ${{ matrix.images }}", '--admin "$ADMIN"'):
            self.assertIn(part, run)

    @staticmethod
    def groups(run):
        """这一步开的分组：命令行里给的，或者写进 .env 的。"""
        return set(re.search(r"(?:--profiles |MW_PROFILES\)=\.\*/\\1=)([a-z,]+)", run).group(1).split(","))

    def test_the_same_command_installs_with_and_without_a_network(self):
        """断网的那一遍只有先前存好的那个目录：先删光本机的镜像，断掉往外的连接，四条路都证明真的不通了，再用同一条命令装。往后的步骤两遍相同，
        只有开过没导入的分组时要再给一次那个目录。"""
        strategy, names = self.document["jobs"]["one-command"]["strategy"], list(self.steps)
        self.assertEqual({"fail-fast": False, "matrix": {"include": [
            {"network": "online", "folder": "/srv/fleet", "images": "/srv/fleet/own-images.env"},
            {"network": "offline", "folder": "/srv/fleet-offline", "images": "/srv/fleet-offline",
             "mount": "-v /srv/fleet-offline:/srv/fleet-offline:ro", "again": "--images /srv/fleet-offline"}]}}, strategy)
        order = [names.index(name) for name in (self.PINNED, self.SAVED, self.CUT, self.ONE_COMMAND)]
        self.assertEqual(order, sorted(order))
        only = {name for name, step in self.steps.items() if "matrix.network" in str(step.get("if", ""))}
        self.assertEqual({self.SAVED, self.CUT, self.NOTED, self.SWAPPED, self.LEAVING, "Look up the latest images without installing them"}, only)
        self.assertIn("images save --out /srv/fleet-offline --images /srv/fleet-offline/own-images.env", self.steps[self.SAVED]["run"])
        # 规则只拦 IPv4，所以先证明这台机器没有 IPv6 的出口。
        self.in_order(self.steps[self.CUT]["run"], "\nfrom_host\n", "\nfrom_a_container\n", "\nfrom_the_installer\n", '\ntest -z "$(ip -6 route show default)"\n',
                      "docker system prune --all", 'test -z "$(docker image ls --all --quiet)"', "docker load --input /srv/fleet-offline/fleet-installer.tar",
                      "--jump DROP", "--insert OUTPUT --match owner --uid-owner 0 --jump FLEET-OFFLINE\n", "--insert DOCKER-USER --jump FLEET-OFFLINE\n",
                      "\nif from_host; then exit 1; fi\n", "\nif from_a_container", "\nif from_the_installer", "\nif timeout 120 docker pull")

    def test_the_work_directory_is_as_closed_as_the_installer_would_leave_it(self):
        """空的工作目录，安装程序会收成只有 root 进得去；这里先放了东西，它就不动。不照着收一次，哪一步在那种权限下走不通，这里看不出来。"""
        self.in_order(self.steps[self.ONE_COMMAND]["run"], 'sudo mkdir -p "$WORK_DIR/services"\n', 'sudo chmod 700 "$WORK_DIR"\n', "\n$INSTALLER --work-dir")

    def test_every_group_starts_without_a_network(self):
        """第一次放不下的那几组最后换上去，也只用那个目录：哪个组件非连外面不可，只有这里看得出来。换之前照说明先停服务、再停中间件。"""
        run = self.steps[self.SWAPPED]["run"]
        self.assertEqual(set(GROUPS), self.groups(self.steps[self.ONE_COMMAND]["run"]) | self.groups(run))
        self.in_order(run, "docker compose down", '$INSTALLER middleware --work-dir "$WORK_DIR" down\n', "MW_PROFILES",
                      '$INSTALLER --work-dir "$WORK_DIR" ${{ matrix.again }}\n', "ops/tests/rehearsal_login.py")

    def test_nothing_may_try_to_leave_a_server_without_a_network(self):
        """装在内网里的，安装镜像与每个组件都不该往外连：用不着，连不上时还会一遍遍地等。装完、换分组之前、最后各读一次，有一条就不过。
        一条都没有，也可能是没在记：刚断网、读完最后一次，都故意往外连一次，记得下来才作数。"""
        cut, noted, swapped, last = (self.steps[name]["run"] for name in (self.CUT, self.NOTED, self.SWAPPED, self.LEAVING))
        note = 'bash "$RUNNER_TEMP/blocked.sh"\n'
        self.in_order(cut, "\nsudo dmesg --clear\n", "\nif from_a_container", "\nif from_the_installer", "\n" + note, "\ngrep ' installer ' \"$RUNNER_TEMP/blocked.txt\"\n",
                      "\ngrep --invert-match ' installer ' \"$RUNNER_TEMP/blocked.txt\"\n", '\n: > "$RUNNER_TEMP/blocked.txt"\n')
        self.assertEqual(note.strip(), noted.strip())
        self.assertLess(swapped.index(note), swapped.index("docker compose down"))
        self.in_order(last, note, 'cat "$RUNNER_TEMP/blocked.txt"\n', '\ntest ! -s "$RUNNER_TEMP/blocked.txt"\n', "\nif docker run --rm --entrypoint python3 fleet-installer:rehearsal ",
                      "; then exit 1; fi\n", "\n" + note, '\ntest -s "$RUNNER_TEMP/blocked.txt"\n')
        order = [list(self.steps).index(name) for name in (self.CUT, self.ONE_COMMAND, self.NOTED, self.SWAPPED, self.LEAVING)]
        self.assertEqual(order, sorted(order))

    def test_the_installer_is_recorded_as_well_as_the_containers(self):
        """安装镜像共用宿主机的网络，从地址上看不出是它，靠多给它的一个附加组认：起它的每一处都带着，规则认的是同一个。这台机器自己的连接不记，太多，
        会把内核日志冲掉。连内网的也不记。"""
        cut, environment = self.steps[self.CUT]["run"], self.document["jobs"]["one-command"]["env"]
        self.in_order(cut, "\nfor chain in FLEET-INSTALLER FLEET-OFFLINE; do\n", '--append "$chain" --destination "$inside" --jump RETURN\n',
                      "--append FLEET-INSTALLER --jump LOG ", '--append FLEET-OFFLINE ! --source "$ADVERTISE_HOST" --jump LOG ', "--append FLEET-OFFLINE --jump DROP\n",
                      # 后插的排在前面：先记下来，再拦。
                      "--insert OUTPUT --match owner --uid-owner 0 ", "--insert OUTPUT --match owner --gid-owner ")
        group = re.search(r"--gid-owner (\d+) --suppl-groups --jump FLEET-INSTALLER\n", cut).group(1)
        started = re.search(r"(?m)^from_the_installer\(\) \{ (.+); \}$", cut).group(1)
        for command in (started, environment["INSTALLER"], environment["INSTALLER_WITHOUT_FOLDER"]):
            self.assertRegex(command, rf"--network host --group-add {group}(?: |$)")

    def test_what_tried_to_leave_is_read_by_name_from_the_kernel_log(self):
        """把工作流里写的那个脚本真的跑一遍，内核日志与 Docker 是假的。日志的开头照规则里写的来：两边哪一边改了一个字，都读不出来。"""
        cut = self.steps[self.CUT]["run"]
        script = re.search(r"<<'EOF'\n(.*?\n)EOF\n", cut, re.S).group(1)
        installer, container = re.findall(r"--jump LOG --log-prefix '([^']+)'", cut)
        line = "[   61.5] {}IN= OUT=eth0 SRC={} DST=203.0.113.9 LEN=60 TTL=63 ID=7 DF PROTO=TCP SPT=40000 DPT=443 SYN URGP=0\n".format
        kernel = (line(container, "172.20.0.5") + "[   61.7] br-1: port 1(veth1) entered blocking state\n" + line(installer, "198.51.100.7")
                  + line(container, "172.20.0.5") + line(container, "172.20.0.9"))
        with tempfile.TemporaryDirectory() as folder:
            base = Path(folder)
            (base / "kernel.log").write_text(kernel, encoding="utf-8")
            for name, body in {"sudo": 'exec "$@"', "dmesg": f"cat '{base}/kernel.log'",
                               "docker": "case $1 in ps) echo 1234 ;; inspect) echo '172.20.0.5=/keycloak ' ;; esac"}.items():
                (base / name).write_text(f"#!/bin/sh\n{body}\n", encoding="utf-8")
                (base / name).chmod(0o755)
            environment = {"PATH": f"{base}:{os.environ['PATH']}", "RUNNER_TEMP": folder}

            def read():
                return subprocess.run(["bash", "-c", script], env=environment, stdin=subprocess.DEVNULL, capture_output=True, timeout=30).returncode

            self.assertEqual(0, read())
            found = sorted(tuple(row.split()) for row in (base / "blocked.txt").read_text(encoding="utf-8").splitlines())
            self.assertEqual([("1", "172.20.0.9", "203.0.113.9", "TCP", "443"), ("1", "installer", "203.0.113.9", "TCP", "443"),
                              ("2", "/keycloak", "203.0.113.9", "TCP", "443")], found)
            # 内核日志读不到，就不能说一次都没有。
            (base / "kernel.log").unlink()
            self.assertNotEqual(0, read())

    def test_port_443_is_only_opened_on_the_address_of_the_runner(self):
        """有的执行器自带的程序占着 127.0.0.2:443：在所有地址上开 443 会报端口被占，换一台又好了。起后台的两处都只开在这台机器自己的地址上，
        占着没有也先打出来看。"""
        for name, start in ((self.CONSOLE, "docker compose up"), (self.ONE_COMMAND, "\n$INSTALLER --work-dir")):
            with self.subTest(name=name):
                run = self.steps[name]["run"]
                self.assertLess(run.index("FLEET_WEB_PUBLISH=$ADVERTISE_HOST:443"), run.index(start))
        for name in ("Look up the address of this runner", "Look up the address of this server"):
            self.assertIn("sudo ss --listening --tcp --numeric --processes 'sport = :443'", self.steps[name]["run"])
        for name in ("Collect redacted diagnostics of the installation", "Collect redacted diagnostics of everything"):
            self.assertIn("sudo ss --listening --tcp --numeric --processes\n", self.steps[name]["run"])

    def test_the_first_administrator_signs_in_before_and_after_a_change(self):
        """没改东西的重跑一个容器都不重启；改了端口、加开一组以后，同一条命令把服务也换过去，人还登录得进去。"""
        names, login = list(self.steps), "ops/tests/rehearsal_login.py"
        order = [names.index(name) for name in (self.ONE_COMMAND, "Sign in as the first administrator", "Run the one command again and find nothing restarted",
                                                self.CHANGED, self.USED, self.SWAPPED)]
        self.assertEqual(order, sorted(order))
        first, again, changed, used = (self.steps[names[number]]["run"] for number in order[1:5])
        self.assertIn(login, first)
        # 说明里写着，平时重跑不用再挂存镜像的那个目录：这一步就不挂，别的都一样。
        self.assertLess(again.index('$INSTALLER_WITHOUT_FOLDER --work-dir "$WORK_DIR"\n'), again.index("diff "))
        environment = self.document["jobs"]["one-command"]["env"]
        self.assertEqual(environment["INSTALLER"].replace("${{ matrix.mount }} ", ""), environment["INSTALLER_WITHOUT_FOLDER"])
        self.in_order(changed, "MW_REDIS_PORT", "MW_PROFILES", "MW_(QWEN|DEEPSEEK)_API_KEY", '$INSTALLER --work-dir "$WORK_DIR" ${{ matrix.again }}\n', login)
        # 装得完、登录得进去，还不等于能用：对话、传文件、检索、图谱都真的走一遍。
        self.assertIn("ops/tests/rehearsal_use.py", used)
        self.assertLessEqual({login, "ops/tests/rehearsal_use.py", "ops/tests/fake_model_api.py"}, set(self.triggers["push"]["paths"]))

    def test_actions_are_pinned_to_full_commits(self):
        for reference in re.findall(r"^\s*(?:- )?uses: (\S+)", self.text, re.M):
            with self.subTest(reference=reference):
                self.assertRegex(reference, r"@[0-9a-f]{40}$|^<待填:.+@.+>$")

    def test_it_only_reads_the_repository_and_uses_no_secrets(self):
        self.assertEqual(self.document["permissions"], {"contents": "read"})
        self.assertNotIn("secrets.", self.text)

    def test_offline_images_are_rehearsed_between_both_image_stores(self):
        """两种镜像存储存出来的包不一样，导入走的代码也不一样：存与导入各两种，四种组合都要有，一种失败不带停别的。"""
        job = self.document["jobs"]["offline-images"]
        self.assertEqual(job["strategy"]["matrix"], {"save": ["classic", "containerd"], "load": ["classic", "containerd"]})
        self.assertIs(job["strategy"]["fail-fast"], False)
        for side, name in (("save", "Save every locked image"),
                           ("load", "Load them into an empty image store and start everything")):
            with self.subTest(side=side):
                step = self.steps[name]
                self.assertEqual(step["env"], {"IMAGE_STORE": "${{ matrix.%s }}" % side})
                lines = [line.strip() for line in step["run"].splitlines() if line.strip()]
                # 先把 Docker 换到这一侧的镜像存储并确认换过去了，再做这一侧的事。
                self.assertEqual(lines[0], 'python3 ops/tests/offline_images_rehearsal.py store "$IMAGE_STORE"')
                self.assertTrue(lines[1].startswith("python3 ops/tests/offline_images_rehearsal.py " + side + " "), lines[1])
        self.assertIn("ops/tests/offline_images_rehearsal.py", self.triggers["push"]["paths"])


if __name__ == "__main__":
    unittest.main()
