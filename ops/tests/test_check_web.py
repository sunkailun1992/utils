"""ops/scripts/check_web.py：替身是一个管理后台（连同它后面的网关）、一个 Keycloak 登录页和网关自己的端口，证书用 openssl 现做。"""
import contextlib
import io
import json
import shutil
import socket
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs, urlencode, urlsplit

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(Path(__file__).resolve().parent)]
import check_support
import check_web
from test_check_engine import Server, certificate

NAME, PUBLIC = "demo-a", "fleet.example.test"
CALLBACK = "/login/oauth2/code/keycloak"
APPS = [{"entry": f"/remotes/{name}/mf-manifest.json"} for name in ("system", "rag")]
HSTS = {"Strict-Transport-Security": "max-age=31536000; includeSubDomains"}


@unittest.skipUnless(shutil.which("openssl"), "这台机器没有 openssl")
class CheckWebTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.root = Path(temporary.name)
        certificate(cls.root / "bootstrap", "bootstrap", ("basicConstraints=critical,CA:TRUE", "keyUsage=critical,keyCertSign"))
        for name, names in (("right", "DNS:" + PUBLIC), ("wrong", "DNS:other.example.test")):
            certificate(cls.root / name, name, ["subjectAltName=" + names], cls.root / "bootstrap")
        (cls.root / "public").mkdir()
        shutil.copy(cls.root / "bootstrap/cert.pem", cls.root / "public/bootstrap-ca.pem")

    def setUp(self):
        self.now = 0
        for name, value in (("monotonic", lambda: self.now), ("sleep", self.sleep)):
            patcher = mock.patch.object(check_support.time, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds

    def web(self, caller, path, headers, body):
        """后台自己给页面，接口与登录转给网关。api 是预先写好的回答，有几个就依次给，最后一个一直给。"""
        plan = self.plan
        if path == "/":
            return 200, plan["page"], plan["page_headers"]
        if path == "/apps.json":
            return 200, json.dumps(APPS).encode()
        if path in [app["entry"] for app in APPS]:
            return plan["manifest"], b"{}"
        if path == "/oauth2/authorization/keycloak":
            host = plan["trusts"] and headers["X-Forwarded-Host"] or headers["Host"]
            callback = plan["callback"] or f"https://{host}{CALLBACK}"
            return 302, b"", {"Location": f"{plan['login'] or self.issuer}/protocol/openid-connect/auth?" + urlencode({"redirect_uri": callback})}
        self.assertEqual("/api/", path[:5])
        self.uploaded = len(body)
        status = plan["api"].pop(0) if len(plan["api"]) > 1 else plan["api"][0]
        return status, b"{}", plan["api_headers"]

    def keycloak(self, caller, path, headers, body):
        """登录回调没登记过的，Keycloak 回 400。"""
        callback = parse_qs(urlsplit(path).query)["redirect_uri"][0]
        if not path.startswith(f"/realms/{NAME}/") or callback not in self.plan["registered"]:
            return 400, b"Invalid parameter: redirect_uri"
        return 200, b'<form id="kc-form-login">', self.plan["login_headers"]

    def check(self, listening=True, identity="right", host="127.0.0.1", exposed=False, web_url=None, **plan):
        web, keycloak = Server(self.root / identity, self.web), Server(self.root / "right", self.keycloak)
        self.addCleanup(keycloak.close)
        self.addCleanup(web.close) if listening else web.close()
        gateway = socket.create_server(("127.0.0.1", 0))
        self.addCleanup(gateway.close)
        port = gateway.getsockname()[1]
        if not exposed:
            gateway.close()
        url = f"https://{PUBLIC}:{web.port}"
        self.issuer = f"https://{PUBLIC}:{keycloak.port}/realms/{NAME}"
        self.plan = {"page": b'<div id="root"></div>', "manifest": 200, "api": [401], "trusts": False, "callback": "", "login": "",
                     "registered": [url + CALLBACK], "page_headers": {}, "api_headers": {}, "login_headers": {}, **plan}
        path = self.root / "demo-a.env"
        path.write_text(f"GITHUB_NACOS_NAMESPACE={NAME}\nGITHUB_ADMIN_WEB_URL={url if web_url is None else web_url}\n"
                        f"GITHUB_KEYCLOAK_ISSUER_URI={self.issuer}\nGITHUB_POSTGRESQL_HOST={host}\n", encoding="utf-8")
        path.chmod(0o600)
        output, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(error):
            code = check_web.main(["--env", NAME, "--env-file", str(path), "--public", str(self.root / "public"),
                                   "--gateway-port", str(port), "--wait", "120"])
        return code, output.getvalue(), error.getvalue()

    def test_a_working_console_passes(self):
        """公开域名在这台机器上解析不到也行：连的是它的对外地址，证书按域名核对。"""
        code, output, error = self.check()
        self.assertEqual((0, "", 4, 0), (code, error, len(output.splitlines()), self.now))
        self.assertIn(f"{len(APPS)} 个子应用", output)
        self.assertEqual(20 << 20, self.uploaded, "页面上最大能传 20 MiB，中间哪一层都攒不下，才看得出提前拒绝时会怎样")

    def test_a_gateway_that_is_still_starting_is_waited_for(self):
        code, _, error = self.check(api=[502, 502, 401])
        self.assertEqual((0, "", 2 * check_support.POLL_SECONDS), (code, error, self.now))

    def test_each_broken_piece_is_named(self):
        for change, reason in (({"listening": False}, "连不上管理后台"), ({"identity": "wrong"}, "Hostname mismatch"),
                               ({"page": b"Welcome to nginx!"}, "打开的不是管理后台"), ({"manifest": 404}, APPS[0]["entry"]),
                               ({"api": [502]}, "连不上网关"), ({"api": [200]}, "应该是 401"),
                               ({"api": [401, 502]}, "没登录就传文件"), ({"api": [401, 200]}, "没登录就传文件"),
                               ({"login": "https://login.invalid/realms/demo-a"}, "没有去这个环境的 Keycloak"),
                               ({"callback": "http://gateway:7100" + CALLBACK}, "compose.web.yaml"), ({"trusts": True}, "冒充"),
                               ({"registered": []}, "状态码 400"), ({"exposed": True}, "FLEET_GATEWAY_PUBLISH=127.0.0.1:"),
                               ({"page_headers": HSTS}, "后台发了 Strict-Transport-Security"),
                               ({"api_headers": HSTS}, "网关的 Strict-Transport-Security 传到了浏览器")):
            with self.subTest(change=change):
                self.now = 0
                code, _, error = self.check(**change)
                self.assertEqual(1, code)
                self.assertIn(reason, error)

    def test_a_login_page_may_only_ask_for_https_when_other_pages_are_elsewhere(self):
        """浏览器按主机名记这一条，不分端口，连着子域名：Grafana 这类 http 页面在记住的名字上，就再也打不开。名字不同的不受影响。"""
        connect = socket.create_connection
        with mock.patch.object(socket, "create_connection", lambda address, *more: connect(("127.0.0.1", address[1]), *more)):
            for host, code in (("127.0.0.1", 0), (PUBLIC, 1), ("NAS." + PUBLIC.upper(), 1), ("nas" + PUBLIC, 0)):
                with self.subTest(host=host):
                    found, _, error = self.check(host=host, login_headers=HSTS)
                    self.assertEqual(code, found, error)
                    self.assertEqual(bool(code), "keycloak/apply_env.py" in error)

    def test_an_environment_without_the_console_or_the_authority_is_a_wrong_argument(self):
        code, _, error = self.check(web_url="")
        self.assertEqual(2, code)
        self.assertIn("GITHUB_ADMIN_WEB_URL", error)
        with mock.patch.object(check_web, "AUTHORITY", "missing.pem"):
            code, _, error = self.check()
        self.assertEqual(2, code)
        self.assertIn("missing.pem", error)


if __name__ == "__main__":
    unittest.main()
