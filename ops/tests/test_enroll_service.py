"""enroll_service.py：用 tls-init 真建出来的 CA 起一个假 OpenBao，走一遍登记。

核对的是：写出来的目录正是 fleet-identity 认的样子，始终只有一份有效凭据，出错时旧凭据照用，输出里没有凭据。
"""
import contextlib
import http.server
import io
import json
import os
import ssl
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

TESTS = Path(__file__).resolve().parent
sys.path[:0] = [str(TESTS), str(TESTS.parent / "openbao")]
import enroll_service
from middleware_init_harness import Host, openssl

TOKEN = "root-token-value"


class FakeOpenBao(http.server.BaseHTTPRequestHandler):
    def answer(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(length)) if length else {}
        status, reply = self.server.answer(self.command, self.path.removeprefix("/v1/"), self.headers.get("X-Vault-Token"), body)
        content = json.dumps(reply).encode() if reply else b""
        self.send_response(status)
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    do_GET = do_POST = do_LIST = answer

    def log_message(self, *_):
        pass


class OpenBaoServer(http.server.HTTPServer):
    """登记用到的几个接口：读 role_id、发 secret_id、登录、列出与作废、吊销登录令牌。"""

    def __init__(self, chain, key):
        super().__init__(("127.0.0.1", 0), FakeOpenBao)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(chain, key)
        self.socket = context.wrap_socket(self.socket, server_side=True)

    def reset(self, *services):
        self.roles = {name: {"role_id": f"role-{name}", "policies": ["default", f"{name}-sign"], "secrets": {}} for name in services}
        self.login_tokens, self.issued, self.requests = set(), 0, 0
        self.on_destroy = lambda accessor: None

    def handle_error(self, request, client_address):
        """客户端不认证书而断开时不往标准错误打堆栈。"""

    def credentials(self, service):
        """这个角色现在有效的全部凭据。"""
        role = self.roles[service]
        return [{"role_id": role["role_id"], "secret_id": secret} for secret in role["secrets"].values()]

    def answer(self, method, path, token, body):
        self.requests += 1
        if (method, path) == ("POST", "auth/approle/login"):
            for name, role in self.roles.items():
                if body in self.credentials(name):
                    self.issued += 1
                    self.login_tokens.add(f"login-token-{self.issued}")
                    return 200, {"auth": {"client_token": f"login-token-{self.issued}", "policies": role["policies"]}}
            return 400, {"errors": ["invalid role or secret ID"]}
        if (method, path) == ("POST", "auth/token/revoke-self") and token in self.login_tokens:
            self.login_tokens.remove(token)
            return 204, None
        if token != TOKEN:
            return 403, {"errors": ["permission denied"]}
        name, _, rest = path.removeprefix("auth/approle/role/").partition("/")
        role = self.roles.get(name)
        if role is None:
            return 404, {"errors": []}
        if (method, rest) == ("GET", "role-id"):
            return 200, {"data": {"role_id": role["role_id"]}}
        if (method, rest) == ("POST", "secret-id"):
            self.issued += 1
            role["secrets"][f"accessor-{self.issued}"] = f"secret-value-{self.issued}"
            return 200, {"data": {"secret_id": f"secret-value-{self.issued}", "secret_id_accessor": f"accessor-{self.issued}"}}
        if (method, rest) == ("LIST", "secret-id"):
            return 200, {"data": {"keys": list(role["secrets"])}}
        if (method, rest) == ("POST", "secret-id-accessor/destroy"):
            self.on_destroy(body["secret_id_accessor"])
            del role["secrets"][body["secret_id_accessor"]]
            return 204, None
        return 405, {"errors": ["unsupported operation"]}


@unittest.skipIf(openssl() is None, "没有 openssl")
class EnrollServiceTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        host = Host(work.name)
        created = host.run("tls/init.sh", MW_ADVERTISE_HOST="mw.example.test")
        if created.returncode:
            raise AssertionError(created.stderr)
        # 与真的监听证书一样：中间 CA 签，叶子在前、中间 CA 在后，名字里没有机器的地址
        host.sign("listener.pem", "tls/openbao/server.key", "tls/identity/intermediate.pem", "tls/identity/intermediate.key",
                  "DNS:openbao.prod-a.internal,URI:spiffe://prod-a/openbao", 1)
        chain = host.data / "chain.pem"
        chain.write_text((host.data / "listener.pem").read_text() + (host.data / "tls/identity/intermediate.pem").read_text())
        cls.public = host.data / "public"
        cls.server = OpenBaoServer(chain, host.data / "tls/openbao/server.key")
        cls.addClassCleanup(cls.server.server_close)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.addClassCleanup(cls.server.shutdown)

    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        self.identity = self.work / "identity"
        self.server.reset("user", "gateway")

    def private(self, name, text):
        path = self.work / name
        path.write_text(text)
        path.chmod(0o600)
        return path

    def enroll(self, *services, **options):
        """跑一次命令行，返回退出码与全部输出。"""
        settings = {"trust_domain": "prod-a", "identity_root": self.identity, "ca_file": self.public / "trust-bundle.pem",
                    "addr": f"https://127.0.0.1:{self.server.server_port}", "token_file": self.private("token", TOKEN + "\n"), **options}
        arguments = ["--service", *services]
        for name, value in settings.items():
            arguments += ["--" + name.replace("_", "-"), str(value)]
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            try:
                code = enroll_service.main(arguments)
            except SystemExit as stop:
                code = stop.code
        return code, output.getvalue()

    def succeed(self, *services, **options):
        code, output = self.enroll(*services, **options)
        self.assertEqual(code, 0, output)
        return output

    def written(self, service):
        return json.loads((self.identity / "prod-a" / service / "approle.json").read_text())

    def test_writes_exactly_what_the_identity_client_reads(self):
        """两层目录恰好 0700、凭据恰好 0600、信任包只有一张根：差一点 fleet-identity 就拒绝启动。"""
        self.succeed("user", "gateway")
        modes = {str(path.relative_to(self.identity)): path.stat().st_mode & 0o777 for path in self.identity.rglob("*")}
        self.assertEqual(modes, {"prod-a": 0o700, "prod-a/bundle.pem": 0o644, "prod-a/user": 0o700, "prod-a/gateway": 0o700,
                                 "prod-a/user/approle.json": 0o600, "prod-a/gateway/approle.json": 0o600})
        for service in ("user", "gateway"):
            self.assertEqual([self.written(service)], self.server.credentials(service))
        self.assertEqual((self.identity / "prod-a/bundle.pem").read_text(), (self.public / "trust-bundle.pem").read_text())

    def test_output_has_the_bundle_fingerprint_and_no_credentials(self):
        output = self.succeed("user")
        self.assertIn("信任包指纹：" + (self.public / "trust-bundle.sha256").read_text(), output)
        for secret in (TOKEN, *self.written("user").values()):
            self.assertNotIn(secret, output)

    def test_running_again_replaces_the_credentials_and_leaves_only_one(self):
        self.succeed("user")
        first = self.written("user")
        self.assertIn("作废旧凭据 1 份", self.succeed("user"))
        self.assertNotEqual(self.written("user"), first)
        self.assertEqual([self.written("user")], self.server.credentials("user"))

    def test_the_old_credentials_are_destroyed_only_after_the_new_file_is_in_place(self):
        """反过来做，中间断了就一份能用的都没有。"""
        self.succeed("user")
        old, seen = self.written("user"), []
        secrets = self.server.roles["user"]["secrets"]
        self.server.on_destroy = lambda accessor: seen.append((secrets[accessor], self.written("user")["secret_id"]))
        self.succeed("user")
        self.assertEqual(seen, [(old["secret_id"], self.written("user")["secret_id"])])
        self.assertNotEqual(old, self.written("user"))

    def test_credentials_without_the_signing_policy_change_nothing(self):
        self.succeed("user")
        old = self.written("user")
        self.server.roles["user"]["policies"] = ["default"]
        code, output = self.enroll("user")
        self.assertEqual(code, 1)
        self.assertIn("没有策略 user-sign", output)
        self.assertEqual(self.written("user"), old)
        self.assertIn(old, self.server.credentials("user"))

    def test_the_login_used_for_checking_is_always_revoked(self):
        self.succeed("user", "gateway")
        self.server.roles["user"]["policies"] = ["default"]
        self.enroll("user")
        self.assertEqual(self.server.login_tokens, set())

    def test_a_role_that_does_not_exist_yet_points_to_apply_env(self):
        code, output = self.enroll("report")
        self.assertEqual(code, 1)
        self.assertIn("先跑 ops/openbao/apply_env.py", output)
        self.assertFalse((self.identity / "prod-a/report").exists())

    def test_openbao_is_recognized_by_name_not_by_address(self):
        """地址是 127.0.0.1，证书里没有它，照样连得上；换一个信任域，名字对不上就不发令牌。"""
        self.succeed("user")
        before = self.server.requests
        code, output = self.enroll("user", trust_domain="prod-b")
        self.assertEqual(code, 1)
        self.assertIn("连不上 OpenBao", output)
        self.assertEqual(self.server.requests, before)

    def test_unusable_input_is_refused_before_anything_happens(self):
        two_roots = self.private("two.pem", (self.public / "trust-bundle.pem").read_text() * 2)
        readable = self.private("readable", TOKEN)
        readable.chmod(0o644)
        for options in ({"ca_file": two_roots}, {"token_file": readable}, {"token_file": self.work / "missing"},
                        {"token_file": self.private("empty", "")}, {"addr": "http://127.0.0.1:8200"},
                        {"trust_domain": "Prod"}, {"owner": "app"}):
            with self.subTest(options=options):
                self.assertEqual(self.enroll("user", **options)[0], 2)
        self.assertEqual(self.enroll("../user")[0], 2)
        self.assertEqual(self.server.requests, 0)
        self.assertFalse(self.identity.exists())

    def test_the_token_file_can_be_the_init_output(self):
        self.succeed("user", token_file=self.private("init.json", json.dumps({"recovery_keys_b64": [], "root_token": TOKEN})))

    def test_owner_is_set_on_both_directories_and_both_files(self):
        """镜像里的服务以 10001 跑，属主不是它就读不到。"""
        with mock.patch.object(os, "chown") as chown, mock.patch.object(os, "fchown") as fchown:
            self.succeed("user", owner="10001:10001")
        domain = self.identity / "prod-a"
        self.assertEqual([call.args for call in chown.call_args_list], [(domain, 10001, 10001), (domain / "user", 10001, 10001)])
        self.assertEqual([call.args[1:] for call in fchown.call_args_list], [(10001, 10001)] * 2)


if __name__ == "__main__":
    unittest.main()
