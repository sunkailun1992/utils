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
    """登记用到的几个接口：读 role_id、发 secret_id、登录、查标识、列出与作废、吊销登录令牌。"""

    def __init__(self, chain, key):
        super().__init__(("127.0.0.1", 0), FakeOpenBao)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(chain, key)
        self.socket = context.wrap_socket(self.socket, server_side=True)

    def reset(self, services, agents):
        self.roles = {name: {"role_id": f"role-{name}", "policies": ["default", f"{name}-{kind}"], "secrets": {}}
                      for kind, names in (("sign", services), ("issue", agents)) for name in names}
        self.login_tokens, self.issued, self.requests, self.login_status = set(), 0, 0, None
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
            if self.login_status:
                return self.login_status, {"errors": ["not now"]}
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
        if (method, rest) == ("POST", "secret-id/lookup"):
            accessor, = [accessor for accessor, secret in role["secrets"].items() if secret == body["secret_id"]]
            return 200, {"data": {"secret_id_accessor": accessor}}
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
        self.identity, self.agents = self.work / "identity", self.work / "agents"
        self.server.reset(services=("user", "gateway"), agents=("openbao", "prometheus"))

    def private(self, name, text):
        path = self.work / name
        path.write_text(text)
        path.chmod(0o600)
        return path

    def enroll(self, *services, agents=(), **options):
        """跑一次命令行，返回退出码与全部输出。选项给 None 就是不带它，给 True 就是只带名字。"""
        settings = {"trust_domain": "prod-a", "ca_file": self.public / "trust-bundle.pem",
                    "addr": f"https://127.0.0.1:{self.server.server_port}", "token_file": self.private("token", TOKEN + "\n"),
                    "identity_root": self.identity if services else None, "agent_root": self.agents if agents else None, **options}
        arguments = [*(["--service", *services] if services else []), *(["--agent", *agents] if agents else [])]
        for name, value in settings.items():
            if value is not None:
                arguments += ["--" + name.replace("_", "-"), *([] if value is True else [str(value)])]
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

    def files(self):
        """身份目录与代理目录下的每个文件：内容、inode、权限。重写过的文件哪怕内容一样，inode 也会变。"""
        return {str(path.relative_to(self.work)): (path.read_bytes(), path.stat().st_ino, path.stat().st_mode & 0o777)
                for root in (self.identity, self.agents) for path in root.rglob("*") if path.is_file() and path.name != "bundle.pem"}

    def test_running_again_keeps_credentials_that_still_work(self):
        self.succeed("user", agents=["openbao"])
        files, issued = self.files(), len(self.server.credentials("user") + self.server.credentials("openbao"))
        output = self.succeed("user", agents=["openbao"])
        self.assertEqual(files, self.files())
        self.assertEqual(issued, len(self.server.credentials("user") + self.server.credentials("openbao")))
        self.assertIn("user：现有凭据仍可用，没有更换", output)
        self.assertIn("openbao：现有凭据仍可用，没有更换", output)
        self.assertEqual(self.server.login_tokens, set())

    def test_rotating_replaces_the_credentials_and_leaves_only_one(self):
        self.succeed("user", agents=["openbao"])
        first = self.files()
        self.assertEqual(2, self.succeed("user", agents=["openbao"], rotate=True).count("作废旧凭据 1 份"))
        self.assertNotEqual(self.written("user")["secret_id"], json.loads(first["identity/prod-a/user/approle.json"][0])["secret_id"])
        self.assertNotEqual((self.agents / "openbao/secret_id").read_bytes(), first["agents/openbao/secret_id"][0])
        self.assertEqual([self.written("user")], self.server.credentials("user"))
        self.assertEqual([self.agent_credentials("openbao")], self.server.credentials("openbao"))

    def test_credentials_that_openbao_no_longer_accepts_are_replaced(self):
        """库恢复过、或者有人作废过：文件还在，凭据已经没用了。"""
        self.succeed("user")
        self.server.roles["user"]["secrets"].clear()
        self.assertIn("凭据已写入", self.succeed("user"))
        self.assertEqual([self.written("user")], self.server.credentials("user"))
        for damaged in ("{", "[]", '{"role_id": "role-user"}', '{"role_id": "role-user", "secret_id": ""}'):
            with self.subTest(damaged=damaged):
                (self.identity / "prod-a/user/approle.json").write_text(damaged)
                self.succeed("user")
                self.assertEqual([self.written("user")], self.server.credentials("user"))

    def test_a_failing_openbao_never_costs_credentials_that_work(self):
        """只有明确说凭据无效才换。封着、限流、内部出错都说明不了凭据坏了，换掉就要重启用着它的服务。"""
        self.succeed("user", agents=["openbao"])
        files = self.files()
        for status in (403, 429, 500, 503):
            self.server.login_status = status
            for options in ({"services": ["user"]}, {"agents": ["openbao"]}):
                with self.subTest(status=status, options=options):
                    code, output = self.enroll(*options.get("services", ()), agents=options.get("agents", ()))
                    self.assertEqual(code, 1)
                    self.assertIn(f"返回 {status}", output)
                    self.assertEqual(files, self.files())
        self.assertEqual([1, 1], [len(self.server.credentials(name)) for name in ("user", "openbao")])

    def test_leftovers_of_an_interrupted_run_are_destroyed_although_the_current_one_is_kept(self):
        self.succeed("user")
        self.server.roles["user"]["secrets"]["accessor-left"] = "secret-left"
        self.assertIn("没有更换，作废多余凭据 1 份", self.succeed("user"))
        self.assertEqual([self.written("user")], self.server.credentials("user"))

    def test_the_old_credentials_are_destroyed_only_after_the_new_file_is_in_place(self):
        """反过来做，中间断了就一份能用的都没有。"""
        self.succeed("user")
        old, seen = self.written("user"), []
        secrets = self.server.roles["user"]["secrets"]
        self.server.on_destroy = lambda accessor: seen.append((secrets[accessor], self.written("user")["secret_id"]))
        self.succeed("user", rotate=True)
        self.assertEqual(seen, [(old["secret_id"], self.written("user")["secret_id"])])
        self.assertNotEqual(old, self.written("user"))

    def test_new_credentials_survive_a_power_cut_before_the_old_ones_are_destroyed(self):
        """只写在缓存里的文件，断电后可能是空的，改名也可能丢掉；旧的那份这时已经作废，就一份能用的都没有了。"""
        self.succeed("user", agents=["openbao"])
        synced, at_destroy, fsync = [], [], os.fsync
        self.server.on_destroy = lambda accessor: at_destroy.append(list(synced))

        def recorded(descriptor):
            synced.append(os.fstat(descriptor).st_ino)
            fsync(descriptor)
        with mock.patch.object(os, "fsync", recorded):
            self.succeed("user", agents=["openbao"], rotate=True)
        for directory, names, done in ((self.identity / "prod-a/user", ["approle.json"], at_destroy[0]),
                                       (self.agents / "openbao", ["role_id", "secret_id"], at_destroy[1])):
            for name in names:
                self.assertIn((directory / name).stat().st_ino, done)
            self.assertEqual(directory.stat().st_ino, done[-1])

    def test_a_directory_is_renamed_into_place_only_after_its_files_are_on_disk(self):
        """起不起代理只看这个目录在不在：断电后目录在、文件却是空的，代理就一直起不来。"""
        synced, renamed, fsync, rename = [], [], os.fsync, Path.rename

        def recorded(descriptor):
            synced.append(os.fstat(descriptor).st_ino)
            fsync(descriptor)
        with mock.patch.object(os, "fsync", recorded), \
                mock.patch.object(Path, "rename", lambda path, target: renamed.append(list(synced)) or rename(path, target)):
            self.succeed(agents=["openbao"])
        for name in ("role_id", "secret_id"):
            self.assertIn((self.agents / "openbao" / name).stat().st_ino, renamed[0])
        self.assertIn(self.agents.stat().st_ino, synced[len(renamed[0]):])

    def agent_credentials(self, name):
        return {key: (self.agents / name / key).read_text() for key in ("role_id", "secret_id")}

    def test_an_agent_gets_the_two_files_its_configuration_names(self):
        """OpenBao Agent 从两个单值文件读凭据；它的容器用户与服务的不同，所以放在另一个根目录下。"""
        output = self.succeed(agents=["openbao", "prometheus"])
        modes = {str(path.relative_to(self.agents)): path.stat().st_mode & 0o777 for path in self.agents.rglob("*")}
        self.assertEqual(modes, {f"{name}{file}": mode for name in ("openbao", "prometheus")
                                 for file, mode in (("", 0o700), ("/role_id", 0o600), ("/secret_id", 0o600))})
        self.assertEqual(0o755, self.agents.stat().st_mode & 0o777)
        for name in ("openbao", "prometheus"):
            self.assertEqual([self.agent_credentials(name)], self.server.credentials(name))
            self.assertNotIn(self.agent_credentials(name)["secret_id"], output)
        self.assertFalse(self.identity.exists())

    def test_an_agent_directory_is_there_only_once_it_is_complete(self):
        """起不起代理的容器只看这个目录在不在：写到一半断了，不能留下一个缺文件的目录。"""
        real, written = enroll_service.write_file, []

        def interrupted(path, *arguments):
            if written:
                raise OSError("断电")
            written.append(path)
            real(path, *arguments)

        with mock.patch.object(enroll_service, "write_file", interrupted):
            self.assertEqual(1, self.enroll(agents=["openbao"])[0])
        self.assertFalse((self.agents / "openbao").exists())
        self.succeed(agents=["openbao"])
        self.assertEqual(["openbao"], [path.name for path in self.agents.iterdir()])
        self.assertEqual([self.agent_credentials("openbao")], self.server.credentials("openbao"))

    def test_rotating_keeps_the_directory_a_running_agent_has_mounted(self):
        """容器挂的是这个目录本身，换成另一个同名目录，它读到的还是旧文件。"""
        self.succeed(agents=["openbao"])
        directory = (self.agents / "openbao").stat().st_ino
        self.succeed(agents=["openbao"], rotate=True)
        self.assertEqual(directory, (self.agents / "openbao").stat().st_ino)

    def test_unreadable_credentials_stop_the_run_instead_of_being_replaced(self):
        """不是 root 又不是属主时读不到旧凭据：这不等于没有。"""
        self.succeed("user")
        issued = self.server.issued
        with mock.patch.object(Path, "read_text", side_effect=PermissionError(13, "Permission denied")), \
                mock.patch.object(enroll_service, "single_certificate", return_value=(self.public / "trust-bundle.pem").read_bytes().decode()), \
                mock.patch.object(enroll_service, "management_token", return_value=TOKEN):
            code, output = self.enroll("user")
        self.assertEqual((1, issued), (code, self.server.issued))
        self.assertIn("登记停止", output)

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
        self.assertEqual(self.enroll(agents=["../openbao"])[0], 2)
        for options in ({}, {"identity_root": self.identity}, {"services": ["user"], "identity_root": None},
                        {"agents": ["openbao"], "agent_root": None}):
            with self.subTest(options=options):
                self.assertEqual(self.enroll(*options.pop("services", ()), **options)[0], 2)
        self.assertEqual(self.server.requests, 0)
        self.assertFalse(self.identity.exists() or self.agents.exists())

    def test_the_token_can_come_from_the_environment_when_the_file_has_been_moved_away(self):
        with mock.patch.dict(os.environ, {"BAO_TOKEN": TOKEN}):
            self.succeed("user", token_file=None)
        with mock.patch.dict(os.environ, {"BAO_TOKEN": ""}):
            code, output = self.enroll("user", token_file=None)
        self.assertEqual(code, 2)
        self.assertIn("BAO_TOKEN", output)

    def test_the_token_file_can_be_the_init_output(self):
        self.succeed("user", token_file=self.private("init.json", json.dumps({"recovery_keys_b64": [], "root_token": TOKEN})))

    def test_owner_is_set_on_both_directories_and_both_files(self):
        """镜像里的服务以 10001 跑，属主不是它就读不到。"""
        with mock.patch.object(os, "chown") as chown, mock.patch.object(os, "fchown") as fchown:
            self.succeed("user", agents=["openbao"], owner="10001:10001", agent_owner="100:1000")
        self.assertEqual([call.args[1:] for call in chown.call_args_list], [(10001, 10001)] * 2 + [(100, 1000)])
        self.assertEqual([call.args[1:] for call in fchown.call_args_list], [(10001, 10001)] + [(100, 1000)] * 2 + [(10001, 10001)])

    def test_kept_credentials_get_their_owner_and_modes_back(self):
        """从备份拷回来的文件常常变成 root 的或人人可读：内容不用换，属主与权限要校正。"""
        self.succeed("user", agents=["openbao"])
        files = [self.identity / "prod-a/user/approle.json", self.agents / "openbao/role_id", self.agents / "openbao/secret_id"]
        for path in files:
            path.chmod(0o644)
            path.parent.chmod(0o755)
        with mock.patch.object(os, "chown") as chown, mock.patch.object(os, "fchown"):
            self.succeed("user", agents=["openbao"], owner="10001:10001", agent_owner="100:1000")
        self.assertEqual({(0o600, 0o700)}, {(path.stat().st_mode & 0o777, path.parent.stat().st_mode & 0o777) for path in files})
        owners = {call.args[0]: call.args[1:] for call in chown.call_args_list}
        self.assertEqual({(10001, 10001)}, {owners[path] for path in (files[0], files[0].parent, self.identity / "prod-a")})
        self.assertEqual({(100, 1000)}, {owners[path] for path in (*files[1:], files[1].parent)})


if __name__ == "__main__":
    unittest.main()
