"""模型网关的初始化与核对脚本（init/litellm/init.py）：真脚本，对着一个照 LiteLLM 规则办事的假网关跑，上游是演练用的假模型服务。
脚本的环境变量按 compose.yaml 与样例来，编排漏传一个、前缀拼得不一样，都会在这里出错。不需要 Docker。"""
import hashlib
import http.server
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

from fake_model_api import ModelServer, embedding, relevance
from test_middleware_compose import FILLED, MIDDLEWARE, environment, interpolate, read_sample, yaml_json

import fleet_provision as provision

SCRIPT = MIDDLEWARE / "init/litellm/init.py"
UPSTREAM_KEY = "upstream-key-0123456789"
MODELS = ["deepseek-v4-flash", "qwen-plus", "qwen3-rerank", "qwen3.7-plus-2026-05-26", "text-embedding-v4"]


def digest(key):
    return hashlib.sha256(key.encode("utf-8")).hexdigest()


class Gateway:
    """只有脚本用到的那些接口，规则与 LiteLLM 1.108.4 相同：没带密钥、不认识的密钥回 401；接口、模型不在名单里回 403；
    /metrics 不管为什么不许都回 401；改凭据是与原来的合并；删掉的密钥还查得到，状态是 deleted；模型的编号重复了回 500。"""

    UPSTREAM = {"/v1/chat/completions": "/chat/completions", "/v1/embeddings": "/embeddings", "/v1/rerank": "/reranks"}

    def __init__(self, master):
        self.master, self.broken, self.open, self.streamed = master, "", [], set()
        self.credentials, self.models, self.keys, self.deleted, self.writes = {}, [], {}, set(), []

    def respond(self, method, target, token, body):
        path, _, query = target.partition("?")
        if self.broken and path.startswith(self.broken):
            return 500, {"error": "failed on " + json.dumps(body)}
        if token == self.master:
            return self.manage(method, path, urllib.parse.parse_qs(query), body)
        key = self.keys.get(digest(token))
        if path not in self.open:
            if path == "/metrics":
                return (200, {}) if key and path in key["allowed_routes"] else (401, {})
            if key is None:
                return 401, {}
            if path not in key["allowed_routes"] or path in self.UPSTREAM and body["model"] not in key["models"]:
                return 403, {}
        if path in self.UPSTREAM:
            return self.forward(path, body)
        return 200, {"data": [item for item in self.models if key and item["model_name"] in key["models"]]}

    def manage(self, method, path, query, body):
        if method != "GET":
            self.writes.append(path)
        if path == "/v1/model/info":
            return 200, {"data": self.models}
        if path == "/model/new":
            if body["model_info"]["id"] in [item["model_info"]["id"] for item in self.models]:
                return 500, {}
            self.models.append(body)
            return 200, {}
        if path == "/credentials":
            if body["credential_name"] in self.credentials:
                return 409, {}
            self.credentials[body["credential_name"]] = body
            return 200, {}
        if path.startswith("/credentials/"):
            stored = self.credentials.get(path.rpartition("/")[2])
            if stored is None:
                return 404, {}
            if method == "PATCH":
                stored["credential_info"] = body["credential_info"]
                stored["credential_values"].update(body["credential_values"])
            return 200, {"credential_values": {"api_key": "sk-1****"}}
        if path == "/key/info":
            wanted, = query["key"]
            if wanted not in self.keys and wanted not in self.deleted:
                return 404, {}
            return 200, {"key": wanted, "info": {"status": "active" if wanted in self.keys else "deleted"}}
        if path == "/key/delete":
            found = [token for token, key in self.keys.items() if key["key_alias"] in body["key_aliases"]]
            for token in found:
                del self.keys[token]
                self.deleted.add(token)
            return (200, {"deleted_keys": found}) if found else (404, {})
        if path == "/key/generate":
            if not re.fullmatch(r"sk-.{13,}", body["key"]) or body["key_alias"] in [key["key_alias"] for key in self.keys.values()]:
                return 400, {}
            self.keys[digest(body["key"])] = {name: value for name, value in body.items() if name != "key"}
            return 200, {"key": body["key"]}
        return 405, {}

    def forward(self, path, body):
        model = next((item for item in self.models if item["model_name"] == body["model"]), None)
        if model is None:
            return 400, {}
        if body.get("stream"):
            self.streamed.add(body["model"])
        defaults = dict(model["litellm_params"])
        upstream = self.credentials[defaults.pop("litellm_credential_name")]["credential_values"]
        request = urllib.request.Request(
            upstream["api_base"] + self.UPSTREAM[path],
            json.dumps({**defaults, **body, "model": defaults["model"].partition("/")[2]}).encode("utf-8"),
            {"Authorization": "Bearer " + upstream["api_key"], "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                return 200, response.read()
        except urllib.error.HTTPError as error:
            with error:
                return error.code, error.read()


class GatewayServer(http.server.ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, gateway):
        super().__init__(("127.0.0.1", 0), GatewayHandler)
        self.gateway = gateway


class GatewayHandler(http.server.BaseHTTPRequestHandler):
    server: GatewayServer

    def respond(self):
        text = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        token = (self.headers.get("Authorization") or "").removeprefix("Bearer ")
        status, document = self.server.gateway.respond(self.command, self.path, token, json.loads(text) if text else {})
        data = document if isinstance(document, bytes) else json.dumps(document).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = do_PATCH = respond

    def log_message(self, format, *arguments):
        pass


class GatewayCase(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.services = yaml_json((MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8"))["services"]
        cls.sample = read_sample(MIDDLEWARE / "hosts/linux.env.example")

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.record = Path(temporary.name) / "applied.json"
        self.models = ModelServer(("127.0.0.1", 0), UPSTREAM_KEY, quiet=True)
        self.upstream = self.serve(self.models)
        # 一份填好的 .env：私有值各不相同，上游的密钥还空着，两家的地址都指到假上游。
        self.host = {key: value or FILLED.get(key, "") if generate is None else "value-of-" + key.lower()
                     for key, (value, generate) in self.sample.items()}
        self.host.update(MW_QWEN_BASE_URL=self.upstream + "/v1", MW_DEEPSEEK_BASE_URL=self.upstream + "/v1")
        self.gateway = Gateway(self.variables("litellm")["LITELLM_MASTER_KEY"])
        self.address = self.serve(GatewayServer(self.gateway))

    def serve(self, server):
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return "http://127.0.0.1:{}".format(server.server_port)

    def variables(self, service):
        """compose.yaml 给这个容器的环境变量，按现在的 .env 代入。"""
        return {key: interpolate(value, self.host) for key, value in environment(self.services[service]).items()}

    def script(self, *arguments, **changes):
        """改几行 .env 再跑一次，返回结果。哪一次的输出里都不许有私有值。"""
        self.host.update(changes)
        self.gateway.writes.clear()
        result = subprocess.run(
            [sys.executable, str(SCRIPT), *arguments], capture_output=True, encoding="utf-8", timeout=60,
            env={"PATH": os.environ["PATH"], **self.variables("litellm-init"), "LITELLM_URL": self.address,
                 "FLEET_STATE_DIR": str(self.record.parent)})
        private = [value for key, value in self.host.items() if value and (self.sample[key][1] or key.endswith("_API_KEY"))]
        for value in [*private, UPSTREAM_KEY]:
            self.assertNotIn(value, result.stdout + result.stderr)
        return result

    def initialized(self, **changes):
        result = self.script(**changes)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def names(self):
        return sorted(item["model_name"] for item in self.gateway.models)

    def rename(self, name, other):
        item, = [item for item in self.gateway.models if item["model_name"] == name]
        item["model_name"] = other

    def aliases(self):
        return {key["key_alias"]: token for token, key in self.gateway.keys.items()}


class InitializeTests(GatewayCase):

    def test_without_upstream_keys_every_consumer_still_gets_its_own_access_key(self):
        """上游密钥可以以后再填：模型先不登记，并说清楚少的是哪个键。"""
        output = self.initialized()
        self.assertEqual((self.gateway.credentials, self.gateway.models), ({}, []))
        for word in (*MODELS, "MW_QWEN_API_KEY", "MW_DEEPSEEK_API_KEY"):
            self.assertIn(word, output)
        limits = {key["key_alias"]: (key["rpm_limit"], key["allowed_routes"], sorted(key["models"])) for key in self.gateway.keys.values()}
        chat, embed, rerank = "/v1/chat/completions", "/v1/embeddings", "/v1/rerank"
        self.assertEqual(limits, {
            "agent": (60, [chat], ["deepseek-v4-flash", "qwen-plus"]),
            "rag-vector": (1800, [embed], ["text-embedding-v4"]),
            "rag-engine": (1800, [chat, embed, rerank], ["qwen3-rerank", "qwen3.7-plus-2026-05-26", "text-embedding-v4"]),
            "model-catalog": (60, ["/v1/model/info"], sorted(MODELS)),
            # 空名单在网关里是“都许用”，所以要写一个不存在的模型。
            "prometheus": (60, ["/metrics", "/metrics/"], ["no-default-models"])})

    def test_filling_in_the_upstream_keys_registers_the_models_once(self):
        self.initialized()
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        self.assertEqual(self.names(), [name for name in MODELS if name != "deepseek-v4-flash"])
        self.initialized(MW_DEEPSEEK_API_KEY=UPSTREAM_KEY)
        self.assertEqual(self.names(), MODELS)
        self.assertEqual({name: item["credential_values"] for name, item in self.gateway.credentials.items()},
                         dict.fromkeys(("qwen", "deepseek"), {"api_key": UPSTREAM_KEY, "api_base": self.upstream + "/v1"}))
        output = self.initialized()
        self.assertEqual(self.gateway.writes, [])
        self.assertEqual([line for line in output.splitlines() if not line.endswith(" 未变")], [])

    def test_models_carry_what_the_services_leave_to_the_gateway(self):
        """ai-agent 自己不带生成参数，全由登记的缺省定；没有输出上限，一次回答可以一直写下去。
        ai 的模型目录页只收字母、数字、横线和下划线的编号。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY, MW_DEEPSEEK_API_KEY=UPSTREAM_KEY)
        models = {item["model_name"]: item for item in self.gateway.models}
        for name in ("deepseek-v4-flash", "qwen-plus"):
            parameters = models[name]["litellm_params"]
            with self.subTest(model=name):
                self.assertEqual((parameters["max_tokens"], parameters["temperature"], parameters["top_p"]), (8192, 0.3, 0.8))
        self.assertEqual(models["text-embedding-v4"]["litellm_params"]["dimensions"], 1024)
        for name, item in models.items():
            with self.subTest(model=name):
                self.assertRegex(item["model_info"]["id"], r"\A[A-Za-z0-9][A-Za-z0-9_-]{0,127}\Z")
                self.assertIn(item["model_info"]["mode"], ("chat", "embedding", "rerank"))
                self.assertEqual(item["litellm_params"]["max_retries"], 0)
                self.assertNotIn(UPSTREAM_KEY, json.dumps(item), "密钥只放在凭据里，换的时候只改一处")

    def test_what_was_changed_on_the_page_survives_a_rerun(self):
        """在网关页面上换过的密钥，重跑不会盖掉；.env 里真的改了，才写进去，而且只写改了的那一项。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        stored = self.gateway.credentials["qwen"]["credential_values"]
        stored.update(api_key="from-the-page", api_base="https://from-the-page.example/v1")
        self.gateway.models[0]["litellm_params"]["max_tokens"] = 1
        self.initialized()
        self.assertEqual((self.gateway.writes, stored["api_key"]), ([], "from-the-page"))
        self.initialized(MW_QWEN_API_KEY="rotated-in-the-file")
        self.assertEqual(stored, {"api_key": "rotated-in-the-file", "api_base": "https://from-the-page.example/v1"})
        self.assertEqual(self.gateway.models[0]["litellm_params"]["max_tokens"], 1)

    def test_clearing_the_file_leaves_the_gateway_alone(self):
        """填进去以后把 .env 里的删掉，网关照用原来的；再填回同一把，也不算改过。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        for value in ("", UPSTREAM_KEY):
            with self.subTest(value=bool(value)):
                self.initialized(MW_QWEN_API_KEY=value)
                self.assertEqual(self.gateway.writes, [])
        self.assertEqual(self.gateway.credentials["qwen"]["credential_values"]["api_key"], UPSTREAM_KEY)

    def test_a_lost_record_is_made_again_without_touching_the_gateway(self):
        """记着“上次写进去的是哪一把”的文件丢了：分不出谁新谁旧，就不动网关里的，从现在起重新记。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        stored = self.gateway.credentials["qwen"]["credential_values"]
        for broken in ("", "{"):
            with self.subTest(broken=broken):
                stored["api_key"] = "from-the-page"
                self.record.write_text(broken, encoding="utf-8")
                self.initialized()
                self.assertEqual((self.gateway.writes, stored["api_key"]), ([], "from-the-page"))
                self.initialized(MW_QWEN_API_KEY="rotated-" + str(len(broken)))
                self.assertEqual(stored["api_key"], "rotated-" + str(len(broken)))

    def test_the_record_is_private_and_holds_no_key(self):
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        self.assertEqual(stat.S_IMODE(self.record.stat().st_mode), 0o600)
        text = self.record.read_text(encoding="utf-8")
        self.assertNotIn(UPSTREAM_KEY, text)
        self.assertNotIn(digest(UPSTREAM_KEY), text, "没有加盐的指纹，拿一把密钥来比就知道是不是它")
        self.assertEqual([path.name for path in self.record.parent.iterdir()], [self.record.name])

    def test_a_model_registered_by_hand_is_not_registered_again(self):
        self.gateway.models.append({"model_name": "qwen-plus", "litellm_params": {}, "model_info": {"id": "made-by-hand"}})
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        self.assertEqual([item["model_info"]["id"] for item in self.gateway.models if item["model_name"] == "qwen-plus"], ["made-by-hand"])

    def test_a_model_renamed_on_the_page_does_not_stop_the_start(self):
        """改名只换名字，编号不变，照原来的编号再登记会失败。服务按名字调它，所以不替人改，只点名。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY)
        self.rename("qwen-plus", "my-model")
        output = self.initialized()
        self.assertEqual(self.gateway.writes, [])
        line, = [line for line in output.splitlines() if "my-model" in line]
        self.assertIn("qwen-plus", line)

    def test_a_rotated_access_key_replaces_the_old_one_only(self):
        self.initialized()
        before, original = self.aliases(), self.host["MW_LITELLM_AGENT_SECRET"]
        self.initialized(MW_LITELLM_AGENT_SECRET="another-secret-0123456789")
        after = self.aliases()
        self.assertEqual({name for name in after if after[name] != before[name]}, {"agent"})
        self.assertEqual(self.gateway.writes, ["/key/delete", "/key/generate"])
        # 换回原来那一把：网关还查得到它，但已经作废，要重新建。
        self.initialized(MW_LITELLM_AGENT_SECRET=original)
        self.assertEqual(self.aliases(), before)

    def test_limits_raised_on_the_page_stay(self):
        self.initialized()
        for key in self.gateway.keys.values():
            key["rpm_limit"] = 9000
        self.initialized()
        self.assertEqual({key["rpm_limit"] for key in self.gateway.keys.values()}, {9000})

    def test_a_value_pasted_with_something_else_is_refused_before_anything_is_sent(self):
        good = {"MW_QWEN_API_KEY": UPSTREAM_KEY, "MW_QWEN_BASE_URL": self.upstream + "/v1"}
        for key, value in (("MW_QWEN_API_KEY", "two words"), ("MW_QWEN_API_KEY", "密钥：abc"), ("MW_QWEN_API_KEY", "tab\tinside"),
                           ("MW_QWEN_BASE_URL", "dashscope.example/v1"), ("MW_QWEN_BASE_URL", "https://two words/v1")):
            with self.subTest(key=key, value=value):
                result = self.script(**{**good, key: value})
                self.assertEqual(result.returncode, 1)
                self.assertIn(key, result.stderr)
                self.assertEqual((self.gateway.credentials, self.gateway.keys), ({}, {}))

    def test_a_slash_at_the_end_of_the_address_does_no_harm(self):
        """地址多半是从网页上拷来的，常带着它；网关是直接在后面接上 /chat/completions。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY, MW_QWEN_BASE_URL=self.upstream + "/v1/")
        self.assertEqual(self.gateway.credentials["qwen"]["credential_values"]["api_base"], self.upstream + "/v1")

    def test_a_refused_request_is_reported_by_status_only(self):
        """响应体里可能带着密钥。"""
        for path in ("/credentials", "/model/new", "/key/generate"):
            with self.subTest(path=path):
                self.gateway.broken = path
                result = self.script(MW_QWEN_API_KEY=UPSTREAM_KEY)
                self.assertEqual(result.returncode, 1)
                self.assertIn(path, result.stderr)
                self.assertIn("500", result.stderr)
        self.address = "http://127.0.0.1:9"
        self.assertIn("连不上", self.script().stderr)

    def test_an_unknown_argument_is_refused(self):
        self.assertEqual(self.script("chek").returncode, 2)
        self.assertEqual(self.gateway.writes, [])

    def test_the_services_are_given_the_keys_and_models_registered_here(self):
        """环境参数文件给服务的密钥与模型名，要和网关里登记的是同一套，不然每次调用都被拒。"""
        self.initialized(MW_QWEN_API_KEY=UPSTREAM_KEY, MW_DEEPSEEK_API_KEY=UPSTREAM_KEY)
        values = provision.derived_values("demo", {**self.host, "MW_PROFILES": "ai"})
        for key, alias, models in (
                ("GITHUB_DEEPSEEK_API_KEY", "agent", [values["GITHUB_DEEPSEEK_MODEL"]]),
                ("GITHUB_QWEN_API_KEY", "agent", [values["GITHUB_QWEN_CHAT_MODEL"]]),
                # rag 的向量化模型写在它自己的代码里。
                ("GITHUB_RAG_QWEN_API_KEY", "rag-vector", ["text-embedding-v4"]),
                ("GITHUB_AI_MODEL_CATALOG_KEY", "model-catalog", MODELS)):
            registered = self.gateway.keys[digest(values[key])]
            with self.subTest(key=key):
                self.assertEqual(registered["key_alias"], alias)
                self.assertLessEqual(set(models), set(registered["models"]))


class CheckTests(GatewayCase):

    def ready(self, **changes):
        self.initialized(**{"MW_QWEN_API_KEY": UPSTREAM_KEY, "MW_DEEPSEEK_API_KEY": UPSTREAM_KEY, **changes})

    def checked(self):
        """跑一次核对，它不许改网关里的东西。返回 (退出码, 正常输出的最后一行, 报错的最后一行)，bootstrap.py 只给人看最后一行。"""
        result = self.script("check")
        self.assertEqual(self.gateway.writes, [])
        line, error = ([""] + text.strip().splitlines() for text in (result.stdout, result.stderr))
        return result.returncode, line[-1], error[-1]

    def test_every_registered_model_is_really_called(self):
        self.ready()
        code, line, error = self.checked()
        self.assertEqual(code, 0, error)
        self.assertIn("5 个模型都调得通", line)
        self.assertEqual(self.gateway.streamed, {"deepseek-v4-flash", "qwen-plus"}, "ai-agent 走流式，要照它的样子调")

    def test_models_without_an_upstream_key_are_listed_and_do_not_fail(self):
        self.ready(MW_DEEPSEEK_API_KEY="")
        code, line, error = self.checked()
        self.assertEqual(code, 0, error)
        for word in ("4 个模型", "deepseek-v4-flash", "MW_DEEPSEEK_API_KEY"):
            self.assertIn(word, line)

    def test_nothing_filled_in_yet_is_not_a_failure(self):
        self.initialized()
        code, line, error = self.checked()
        self.assertEqual(code, 0, error)
        for word in ("MW_QWEN_API_KEY", "MW_DEEPSEEK_API_KEY"):
            self.assertIn(word, line)

    def test_a_key_filled_in_but_not_applied_points_at_up(self):
        self.initialized()
        self.host["MW_QWEN_API_KEY"] = UPSTREAM_KEY
        code, _, error = self.checked()
        self.assertEqual(code, 1)
        for word in ("qwen-plus", "bootstrap.py up"):
            self.assertIn(word, error)

    def test_a_wrong_upstream_key_names_every_model_it_breaks(self):
        self.ready(MW_QWEN_API_KEY="not-the-upstream-key")
        code, _, error = self.checked()
        self.assertEqual(code, 1)
        for name in MODELS:
            self.assertEqual(name in error, name != "deepseek-v4-flash", name)
        self.assertIn("401", error)

    def test_answers_of_the_wrong_shape_are_found(self):
        """维数不对，写进向量库才会报错；流式回答断在半路，状态码照样是 200。"""
        self.ready()
        for name, path, answer in (("text-embedding-v4", "/v1/embeddings", {"data": [{"embedding": [0.1] * 512}]}),
                                   ("qwen3-rerank", "/v1/reranks", {"results": []}),
                                   ("qwen3.7-plus-2026-05-26", "/v1/chat/completions", {"choices": [{"message": {"content": ""}}]}),
                                   ("qwen-plus", "/v1/chat/completions", 'data: {"choices": [{"delta": {"content": "好"}}]}\n\n' * 2)):
            with self.subTest(model=name):
                self.models.answers = {(path, name): answer}
                code, _, error = self.checked()
                self.assertEqual(code, 1)
                self.assertEqual([item for item in MODELS if item in error], [name])

    def test_a_key_that_can_do_more_than_it_should_is_found(self):
        self.ready()
        for alias, change in (("agent", {"allowed_routes": ["/v1/chat/completions", "/v1/embeddings"]}),
                              ("agent", {"models": MODELS}),
                              ("rag-engine", {"allowed_routes": ["/v1/chat/completions", "/v1/embeddings", "/v1/rerank", "/v1/model/info"]}),
                              ("rag-vector", {"allowed_routes": ["/v1/embeddings", "/metrics"]}),
                              ("prometheus", {"allowed_routes": ["/metrics", "/v1/chat/completions"], "models": MODELS})):
            token = self.aliases()[alias]
            original = dict(self.gateway.keys[token])
            with self.subTest(alias=alias, change=list(change)):
                self.gateway.keys[token].update(change)
                code, _, error = self.checked()
                self.assertEqual(code, 1)
                self.assertIn(alias, error)
            self.gateway.keys[token] = original

    def test_a_key_that_can_do_less_than_it_should_is_found(self):
        self.ready()
        for alias, route in (("prometheus", "/metrics"), ("model-catalog", "/v1/model/info"), ("rag-vector", "/v1/embeddings")):
            token = self.aliases()[alias]
            original = dict(self.gateway.keys[token])
            with self.subTest(alias=alias):
                self.gateway.keys[token]["allowed_routes"] = []
                code, _, error = self.checked()
                self.assertEqual(code, 1)
                self.assertIn(route if alias != "rag-vector" else "text-embedding-v4", error)
            self.gateway.keys[token] = original

    def test_an_access_key_the_gateway_does_not_know_is_found_without_any_model(self):
        """一个模型都没登记时，没有能真调的。密钥没登记、停用了，也是样样都进不去，不能当成都拦对了。"""
        self.initialized()
        for alias, token in self.aliases().items():
            with self.subTest(alias=alias):
                removed = self.gateway.keys.pop(token)
                code, _, error = self.checked()
                self.gateway.keys[token] = removed
                self.assertEqual(code, 1)
                self.assertEqual([name for name in self.aliases() if "访问密钥 " + name in error], [alias])
        self.assertEqual(self.checked()[0], 0)

    def test_a_renamed_model_is_named_and_not_sent_to_up(self):
        self.ready()
        self.rename("qwen-plus", "my-model")
        code, _, error = self.checked()
        self.assertEqual(code, 1)
        for word in ("qwen-plus", "my-model"):
            self.assertIn(word, error)
        self.assertNotIn("bootstrap.py up", error)

    def test_a_gateway_that_lets_strangers_in_is_found(self):
        self.ready()
        for route in ("/v1/model/info", "/v1/chat/completions", "/metrics"):
            with self.subTest(route=route):
                self.gateway.open = [route]
                code, _, error = self.checked()
                self.assertEqual(code, 1)
                self.assertIn("没带密钥", error)


class FakeModelTests(unittest.TestCase):
    """演练靠它预先知道检索该命中哪一段。"""

    def test_the_same_text_always_gives_the_same_unit_vector(self):
        self.assertEqual(embedding("年假 有几天"), embedding("年假有几天"))
        self.assertEqual(len(embedding("", 1024)), 1024)
        self.assertAlmostEqual(sum(value * value for value in embedding("年假有几天")), 1)

    def test_texts_about_the_same_thing_are_closer(self):
        def closeness(left, right):
            return sum(a * b for a, b in zip(embedding(left), embedding(right)))
        question, answer, other = "年假一共有几天", "年假一共有十五天", "停车场在地下二层"
        self.assertGreater(closeness(question, answer), closeness(question, other) + 0.3)
        self.assertGreater(relevance(question, answer), relevance(question, other))


if __name__ == "__main__":
    unittest.main()
