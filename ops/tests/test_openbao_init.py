"""openbao-init 的脚本：先真跑 tls-init 备好数据根，再用假的 bao 命令和一个收 SIGHUP 的进程跑它。

假 bao 真用 openssl 校验“进程手里的证书”，也真用导入的中间 CA 签证书，所以核对得了：首次初始化走完、第二次不动东西、快到期续签、
过期后恢复、中途断了接着做、库不是原来那个就停下。真 OpenBao 的行为以中间件演练工作流为准。
"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
import re
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from middleware_init_harness import Host, openssl, run_openssl

TERRAFORM = Path(__file__).resolve().parents[1] / "openbao/terraform"
DAY = 86400

# bao 的替身：只认脚本用到的几条命令，退出码与输出形状照真命令；状态放 $FAKE_BAO/state.json。
FAKE_BAO = '''
import json
import os
from pathlib import Path
import subprocess
import sys
import time

HOME = Path(os.environ["FAKE_BAO"])
state = json.loads((HOME / "state.json").read_text())


def save():
    (HOME / "state.part").write_text(json.dumps(state))
    os.replace(HOME / "state.part", HOME / "state.json")


def fail(code, message):
    print(message, file=sys.stderr)
    raise SystemExit(code)


def show(value):
    print(json.dumps(value, indent=2))


def openssl(*arguments):
    return subprocess.run(["openssl", *map(str, arguments)], capture_output=True, text=True)


def connect():
    """每条命令都先连上：进程手里的证书 loaded.pem 要能按 BAO_CACERT 校验，名字也要对。
    连不上时 status 退出 1，别的命令都退出 2；operator init -status 也是 2，所以脚本不能拿它判断“没初始化”。"""
    failed = 1 if command == "status" else 2
    loaded = HOME / "loaded.pem"
    if not loaded.exists():
        fail(failed, "dial tcp: connect: connection refused")
    checked = openssl("verify", "-CAfile", os.environ["BAO_CACERT"], "-untrusted", loaded,
                      "-verify_hostname", os.environ["BAO_TLS_SERVER_NAME"], loaded)
    if checked.returncode:
        fail(failed, "tls: failed to verify certificate: x509: " + checked.stderr)


def authorize(*policies):
    """令牌有效并带其中一个策略；root 什么都能做，不给策略名就是只有 root 能做。"""
    held = state["tokens"].get(os.environ.get("BAO_TOKEN", ""), [])
    if not {"root", *policies} & set(held):
        fail(2, "permission denied")


def issue(name, uri):
    key, request, extensions, leaf = (HOME / file for file in ("leaf.key", "leaf.csr", "leaf.cnf", "leaf.pem"))
    extensions.write_text("authorityKeyIdentifier = keyid\\nsubjectAltName = DNS:%s,URI:%s\\n" % (name, uri))
    openssl("genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", key)
    openssl("req", "-new", "-key", key, "-subj", "/CN=" + name, "-out", request)
    openssl("x509", "-req", "-in", request, "-CA", HOME / "issuer.pem", "-CAkey", HOME / "issuer.pem",
            "-set_serial", "0x01" + os.urandom(8).hex(), "-days", "30", "-extfile", extensions, "-out", leaf)
    issuer = openssl("x509", "-in", HOME / "issuer.pem").stdout.strip()
    show({"request_id": "x", "lease_duration": 0, "data": {
        "ca_chain": [issuer], "certificate": leaf.read_text().strip(), "expiration": int(time.time()) + 30 * 86400,
        "issuing_ca": issuer, "private_key": key.read_text().strip(), "private_key_type": "ec"}, "warnings": None})


options = {word for word in sys.argv[1:] if word.startswith("-") and word != "-"}
words = [word for word in sys.argv[1:] if word not in options]
fields = dict(word.split("=", 1) for word in words[2:] if "=" in word)
command = " ".join(words[:2]) + (" -status" if "-status" in options else "")
with open(HOME / "calls.log", "a") as log:
    log.write(command + "\\n")
connect()
if state.get("fail_next") == command:
    del state["fail_next"]
    save()
    fail(2, "interrupted")

if command == "status":
    if "-format=json" in options:
        show({"type": "static", "initialized": state["initialized"], "sealed": not state["initialized"]})
    raise SystemExit(0 if state["initialized"] else 2)
elif command == "operator init -status":
    raise SystemExit(0 if state["initialized"] else 2)
elif command == "operator init":
    if state["initialized"]:
        fail(2, "already initialized")
    state.update(initialized=True, tokens={"root-token-value": ["root"]})
    save()
    show({"unseal_keys_b64": [], "recovery_keys_b64": ["share-%d" % number for number in range(5)],
          "recovery_keys_shares": 5, "recovery_keys_threshold": 3, "root_token": "root-token-value"})
elif command in ("token lookup", "token renew"):
    if os.environ.get("BAO_TOKEN") not in state["tokens"]:
        fail(2, "permission denied")
elif command == "token create":
    authorize()
    name = "renew-token-value-%d" % len(state["tokens"])
    state["tokens"][name] = [option.split("=", 1)[1] for option in options if option.startswith("-policy=")]
    save()
    print(name, end="")
elif command == "policy write":
    authorize()
    state["policies"][words[2]] = sys.stdin.read()
    save()
elif command == "audit list":
    authorize()
    show({"file/": {"type": "file"}} if (HOME / "audited").exists() else {})
elif command == "secrets list":
    authorize()
    show({"sys/": {}, **state["mounts"]})
elif command == "secrets enable":
    authorize()
    state["mounts"][words[2] + "/"] = dict(option[1:].split("=", 1) for option in options)
    save()
elif command == "list pki/issuers":
    authorize()
    raise SystemExit(0 if state["imports"] else 2)
elif command == "write pki/config/ca":
    authorize()
    (HOME / "issuer.pem").write_text(sys.stdin.read())
    state["imports"] += 1
    save()
elif command == "read pki/roles/openbao":
    authorize()
    raise SystemExit(0 if state["role"] else 2)
elif command == "write pki/roles/openbao":
    authorize()
    state["role"] = fields
    save()
elif command == "write pki/issue/openbao":
    authorize("openbao-issue")
    issue(fields["common_name"], fields["uri_sans"])
else:
    fail(1, "unknown command: " + command)
'''

# OpenBao 进程的替身：启动时读一次监听证书，收到 SIGHUP 再读；库已初始化时，这两个时刻都会打开声明式审计。
FAKE_SERVER = '''
import json
import os
from pathlib import Path
import shutil
import signal
import sys

home, listener = Path(sys.argv[1]), Path(sys.argv[2])


def load(*_):
    if json.loads((home / "state.json").read_text())["initialized"]:
        (home / "audited").touch()
    shutil.copyfile(listener / "server.pem", home / "loaded.part")
    os.replace(home / "loaded.part", home / "loaded.pem")
    with open(home / "loads.log", "a") as log:
        log.write("x")


signal.signal(signal.SIGHUP, load)
load()
print("ready", flush=True)
while True:
    signal.pause()
'''


@unittest.skipIf(openssl() is None, "没有 openssl")
class OpenBaoInitTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.host = Host(work.name)
        self.data, self.bao = self.host.data, self.host.work / "bao"
        self.bao.mkdir()
        self.host.stand_in("bao", f"#!{sys.executable}\n{FAKE_BAO}")
        self.set_state(initialized=False, tokens={}, policies={}, mounts={}, role=None, imports=0)
        self.prepare()
        self.server = subprocess.Popen([sys.executable, "-c", FAKE_SERVER, str(self.bao), str(self.data / "openbao/tls")],
                                       stdout=subprocess.PIPE, text=True)
        self.addCleanup(self.stop_server)
        self.assertEqual(self.server.stdout.readline(), "ready\n")

    def stop_server(self):
        self.server.kill()
        self.server.wait()
        self.server.stdout.close()

    def set_state(self, **state):
        (self.bao / "state.json").write_text(json.dumps(state))

    def state(self):
        return json.loads((self.bao / "state.json").read_text())

    def calls(self):
        return (self.bao / "calls.log").read_text().splitlines()

    def loads(self):
        return len((self.bao / "loads.log").read_text())

    def prepare(self):
        """tls-init 每次 up 都排在前面。"""
        result = self.host.run("tls/init.sh", MW_ADVERTISE_HOST="mw.example.test")
        self.assertEqual(result.returncode, 0, result.stderr)

    def start(self, wait="20"):
        return self.host.run("openbao/init.sh", FAKE_BAO=str(self.bao), FLEET_OPENBAO_PID=str(self.server.pid),
                             FLEET_WAIT_SECONDS=wait)

    def succeed(self):
        result = self.start()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return result.stdout + result.stderr

    def refuse(self, reason, **options):
        result = self.start(**options)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(reason, result.stderr)

    def up(self):
        """一次 up：两个任务按编排里的顺序各跑一遍。"""
        self.prepare()
        return self.succeed()

    def listener_from_elsewhere(self, days):
        """监听证书被别人换成了 PKI 签的另一张（平时是 openbao-agent），进程也重读了；days 是还剩几天，-1 是已经过期。"""
        issuer, listener = self.bao / "issuer.pem", self.data / "openbao/tls/server.pem"
        self.host.sign(listener, "openbao/tls/server.key", issuer, issuer,
                       "DNS:openbao.prod-a.internal,URI:spiffe://prod-a/openbao", days)
        with listener.open("a") as chain:
            chain.write((self.data / "tls/identity/intermediate.pem").read_text())
        os.kill(self.server.pid, signal.SIGHUP)
        deadline = time.monotonic() + 10
        while (self.bao / "loaded.pem").read_bytes() != listener.read_bytes():
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.05)

    def serves_identity_certificate(self):
        """进程手里的证书是 PKI 签的 spiffe://<主环境>/openbao，只信身份根也认。"""
        loaded = self.bao / "loaded.pem"
        names = run_openssl("x509", "-in", loaded, "-noout", "-ext", "subjectAltName").stdout
        return ("URI:spiffe://prod-a/openbao" in names
                and self.host.verifies(loaded, "public/trust-bundle.pem", "-untrusted", loaded,
                                       "-verify_hostname", "openbao.prod-a.internal"))

    def test_first_run_initializes_openbao_and_switches_the_listener(self):
        output = self.succeed()
        produced = json.loads((self.data / "openbao/operator/init.json").read_text())
        token = (self.data / "openbao/operator/root-token").read_text().strip()
        self.assertEqual(token, produced["root_token"])
        self.assertEqual(len(produced["recovery_keys_b64"]), 5)
        for name in ("openbao/operator/init.json", "openbao/operator/root-token"):
            self.assertEqual((self.data / name).stat().st_mode & 0o777, 0o600, name)
            self.assertEqual(self.host.owner(name), "1000:1000", name)
        self.assertTrue(self.serves_identity_certificate())
        # 叶子之后带上中间 CA，对方只有一张根也能拼出链
        self.assertEqual((self.data / "openbao/tls/server.pem").read_text().count("BEGIN CERTIFICATE"), 2)
        self.assertEqual(self.host.owner("openbao/tls/server.key"), "100:1000")
        # 审计先打开，PKI 的操作才都有记录
        self.assertLess(self.calls().index("audit list"), self.calls().index("secrets enable"))
        # 中间 CA 的私钥只留在 OpenBao 里
        self.assertFalse((self.data / "tls/identity/intermediate.key").exists())
        renewal = (self.data / "openbao/state/renew-token").read_text()
        self.assertEqual(self.state()["tokens"][renewal], ["openbao-issue"])
        for secret in (token, renewal, "PRIVATE KEY", *produced["recovery_keys_b64"]):
            self.assertNotIn(secret, output)

    def test_second_run_only_extends_the_renewal_token(self):
        self.succeed()
        files, loads, done = self.host.snapshot(), self.loads(), len(self.calls())
        self.prepare()
        self.succeed()
        self.assertEqual(self.host.snapshot(), files)
        self.assertEqual(self.loads(), loads)
        self.assertEqual(set(self.calls()[done:]), {"status", "token lookup", "token renew"})

    def test_the_listener_is_renewed_with_ten_days_left_and_without_the_operator(self):
        """操作者已经挪走初始化产出、吊销 root 令牌，续签照样进行。"""
        self.succeed()
        for name in ("init.json", "root-token"):
            (self.data / "openbao/operator" / name).unlink()
        state = self.state()
        del state["tokens"]["root-token-value"]
        self.set_state(**state)
        certificate = self.data / "openbao/tls/server.pem"
        self.listener_from_elsewhere(11)
        first = certificate.read_bytes()
        self.up()
        self.assertEqual(certificate.read_bytes(), first)
        self.listener_from_elsewhere(9)
        first = certificate.read_bytes()
        self.up()
        self.assertNotEqual(certificate.read_bytes(), first)
        self.assertTrue(self.serves_identity_certificate())
        run_openssl("x509", "-in", certificate, "-noout", "-checkend", 29 * DAY)
        renewed = certificate.read_bytes()
        self.up()
        self.assertEqual(certificate.read_bytes(), renewed)

    def leave_it_to_the_agent(self, days):
        """openbao-agent 签过一张还剩 days 天的；操作者挪走了初始化产出，几个月没跑 up，续签令牌也失效了。返回那张证书。"""
        self.listener_from_elsewhere(days)
        (self.data / "openbao/tls/agent-cache.pem").write_text("cache")
        (self.data / "openbao/operator/root-token").unlink(missing_ok=True)
        self.set_state(**{**self.state(), "tokens": {}})
        return (self.data / "openbao/tls/server.pem").read_bytes()

    def test_a_listener_kept_fresh_by_the_agent_needs_no_token_at_all(self):
        """代理要到剩两三天才续签：这之前跑 up，证书原样留给它换，也不催人去换用不着的续签令牌。"""
        self.succeed()
        for days, expected in ((25, "监听证书不用换"), (5, "留给 openbao-agent 续签")):
            with self.subTest(days=days):
                certificate = self.leave_it_to_the_agent(days)
                output = self.up()
                self.assertIn(expected, output)
                self.assertNotIn("失效", output)
                self.assertEqual((self.data / "openbao/tls/server.pem").read_bytes(), certificate)

    def test_after_a_long_outage_the_agent_replaces_the_listener_while_up_waits(self):
        """停机太久、证书过期：代理连不上，别的令牌也没有。up 放回引导证书之后代理就连得上了，等它换好，不叫人去找令牌。"""
        self.succeed()
        self.leave_it_to_the_agent(-1)
        self.prepare()
        done = len(self.calls())

        def agent():
            """试过令牌才轮到等代理；这时 OpenBao 手里已经是引导证书。"""
            deadline = time.monotonic() + 20
            while "token lookup" not in self.calls()[done:]:
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.05)
            self.listener_from_elsewhere(30)

        with ThreadPoolExecutor() as background:
            renewal = background.submit(agent)
            self.assertIn("留给 openbao-agent 续签", self.succeed())
            renewal.result()
        self.assertTrue(self.serves_identity_certificate())

    def test_an_expired_listener_recovers_by_running_up_again(self):
        """进程手里还是过期的那张，谁都连不上：tls-init 放回引导证书，这里让进程重读，再换成新签的。"""
        self.succeed()
        self.listener_from_elsewhere(-1)
        self.up()
        self.assertTrue(self.serves_identity_certificate())

    def test_an_interrupted_first_run_continues_where_it_stopped(self):
        for step in ("secrets enable", "write pki/config/ca", "write pki/issue/openbao", "token create"):
            self.set_state(**self.state(), fail_next=step)
            self.assertNotEqual(self.start().returncode, 0, step)
            self.assertTrue((self.data / "tls/identity/intermediate.key").exists(), step)
        self.succeed()
        self.assertEqual(self.calls().count("operator init"), 1)
        self.assertEqual(self.state()["imports"], 1)
        self.assertFalse((self.data / "tls/identity/intermediate.key").exists())

    def test_a_lost_renewal_token_is_replaced_while_the_root_token_is_still_there(self):
        self.succeed()
        state = self.state()
        state["tokens"] = {"root-token-value": ["root"]}
        self.set_state(**state)
        self.succeed()
        renewal = (self.data / "openbao/state/renew-token").read_text()
        self.assertEqual(self.state()["tokens"][renewal], ["openbao-issue"])

    def test_renewal_without_any_usable_token_says_what_to_put_where(self):
        self.succeed()
        self.set_state(**{**self.state(), "tokens": {}})
        # 证书还长：只提醒，不算失败
        self.assertIn("续签令牌失效了", self.succeed())
        self.listener_from_elsewhere(9)
        self.prepare()
        self.refuse("openbao/operator/root-token")
        # 照它说的放一个管理员令牌进去：留在 state/ 里的仍是只能签监听证书的那种，不是管理员的
        self.set_state(**{**self.state(), "tokens": {"admin-token-value": ["root"]}})
        (self.data / "openbao/operator/root-token").write_text("admin-token-value\n")
        self.succeed()
        renewal = (self.data / "openbao/state/renew-token").read_text()
        self.assertEqual(self.state()["tokens"][renewal], ["openbao-issue"])

    def test_a_different_database_is_never_initialized_over_existing_output(self):
        produced = self.data / "openbao/operator/init.json"
        produced.write_text("{}")
        self.refuse("挪走后重跑")
        self.assertEqual(produced.read_text(), "{}")
        produced.unlink()
        self.succeed()
        self.set_state(**{**self.state(), "initialized": False})
        self.refuse("这不是原来那个库")
        self.assertEqual(self.calls().count("operator init"), 1)

    def test_an_unreachable_openbao_is_waited_for_and_never_taken_for_an_empty_one(self):
        (self.bao / "loaded.pem").unlink()
        loads = self.loads()
        self.refuse("一直连不上 OpenBao", wait="1")
        self.assertEqual(self.loads(), loads)
        self.assertNotIn("operator init", self.calls())

    def test_mount_role_and_policy_equal_what_terraform_declares(self):
        """Terraform 随后按 import 接管挂载与角色、按名字接管策略；参数不同，首次 apply 就会改它们。"""
        def declared(file, kind, name):
            text = (TERRAFORM / file).read_text(encoding="utf-8").replace("${local.trust_domain}", "prod-a")
            body = re.search(rf'resource "{kind}" "{name}" {{\n(.*?)\n}}', text, re.S).group(1)
            return dict(re.findall(r"(?m)^  (\w+)\s*=\s*(.+)$", body))

        def plain(value):
            return ",".join(re.findall(r'"([^"]*)"', value)) if value.startswith("[") else value.strip('"')

        self.succeed()
        role = declared("pki.tf", "vault_pki_secret_backend_role", "openbao")
        self.assertEqual(self.state()["role"], {name: plain(value) for name, value in role.items()
                                                if name not in ("backend", "name")})
        mount, created = declared("pki.tf", "vault_mount", "pki"), self.state()["mounts"]["pki/"]
        self.assertEqual(created["description"], plain(mount["description"]))
        self.assertEqual(int(created["max-lease-ttl"].removesuffix("h")) * 3600, int(mount["max_lease_ttl_seconds"]))
        policy = declared("policies.tf", "vault_policy", "openbao_issue")
        self.assertEqual(self.state()["policies"], {plain(policy["name"]): json.loads(policy["policy"])})


if __name__ == "__main__":
    unittest.main()
