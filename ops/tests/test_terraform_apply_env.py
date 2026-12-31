"""ops/keycloak/apply_env.py 与 ops/openbao/apply_env.py：用假的 terraform 跑，核对它拿到哪些变量与凭据、状态放哪里、退出码与输出的意思。

真实生效以中间件演练工作流为准。
"""
import contextlib
import importlib.util
import io
import json
import os
import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(Path(__file__).resolve().parent)]
import check_support
import terraform_env
from test_check_engine import Server, certificate

# terraform 的替身。它的环境变量是白名单，怎么表现只能写在它旁边的文件里。
FAKE_TERRAFORM = '''
import json
import os
from pathlib import Path
import sys

home, action = Path(__file__).resolve().parent, sys.argv[2]
with open(home / "calls.jsonl", "a") as log:
    log.write(json.dumps({"arguments": sys.argv[1:], "environment": dict(os.environ)}) + "\\n")
if action == "init":
    Path(next(word for word in sys.argv if word.startswith("-backend-config=path=")).split("=", 2)[2]).write_text("{}")
behaviour = json.loads((home / "behaviour.json").read_text())
for line in behaviour["output"]:
    print(line)
raise SystemExit(behaviour["exit"].get(action, 0))
'''


def load(name):
    """两份脚本同名，各用一个模块名加载。"""
    spec = importlib.util.spec_from_file_location(f"{name}_apply_env", OPS / name / "apply_env.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


SCRIPTS = {name: load(name) for name in ("keycloak", "openbao")}
SECRETS = {**SCRIPTS["keycloak"].CLIENT_SECRETS, **SCRIPTS["keycloak"].OPTIONAL_CLIENT_SECRETS}


def declared_variables(name):
    """模块声明的变量名 -> 有没有缺省值。"""
    text = "\n".join(path.read_text(encoding="utf-8") for path in sorted((OPS / name / "terraform").glob("*.tf")))
    return {variable: re.search(r"(?m)^  default\s*=", body) is not None
            for variable, body in re.findall(r'(?ms)^variable "(\w+)" \{\n(.*?)^\}', text)}


class ApplyEnvTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        # macOS 的临时目录经过软链接，脚本给出的都是解析过的路径
        self.work = Path(work.name).resolve()
        self.data, self.state = self.work / "data", self.work / "state"
        for name in ("public/bootstrap-ca.pem", "public/trust-bundle.pem", "openbao/operator/root-token"):
            self.write(f"data/{name}", "root-token-value\n")
        self.write("bin/terraform", f"#!{sys.executable}\n{FAKE_TERRAFORM}").chmod(0o700)
        self.behave()
        self.server = {"MW_HOME_ENV": "prod-a", "MW_ADVERTISE_HOST": "mw.example.test", "MW_DATA_ROOT": str(self.data),
                       "MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET": "bootstrap-value"}
        self.values = {"GITHUB_NACOS_NAMESPACE": "prod-a", "GITHUB_GATEWAY_PUBLIC_URL": "https://app.example.test",
                       "GITHUB_KEYCLOAK_ISSUER_URI": "https://mw.example.test:8443/realms/prod-a",
                       **{key: f"{client}-value" for client, key in SECRETS.items()}}

    def write(self, name, text):
        path = self.work / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        path.chmod(0o600)
        return path

    def behave(self, output=(), **exit_codes):
        """假 terraform 接下来打印什么、每个动作以什么退出。"""
        self.write("bin/behaviour.json", json.dumps({"output": list(output), "exit": exit_codes}))

    def calls(self):
        log = self.work / "bin/calls.jsonl"
        return [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []

    def apply(self, name, *options, **environment):
        """写好两份参数文件跑一次，返回退出码与全部输出。"""
        self.write("stack/.env", "".join(f"{key}={value}\n" for key, value in self.server.items()))
        env_file = self.write("prod-a.env", "".join(f"{key}={value}\n" for key, value in self.values.items()))
        output = io.StringIO()
        with mock.patch.dict(os.environ), contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            os.environ.pop("BAO_TOKEN", None)
            os.environ.update(FLEET_TERRAFORM=str(self.work / "bin/terraform"), **environment)
            try:
                code = SCRIPTS[name].main(["--env", "prod-a", "--env-file", str(env_file), "--middleware-dir",
                                           str(self.work / "stack"), "--state-dir", str(self.state), *map(str, options)])
            except SystemExit as stop:
                code = stop.code
        return code, output.getvalue()

    def given(self, name, *options, **environment):
        """跑成功，返回交给 terraform 的环境变量。"""
        code, output = self.apply(name, *options, **environment)
        self.assertEqual(code, 0, output)
        return self.calls()[-1]["environment"]

    def refuse(self, name, reason, *options):
        """以 2 停下，原因在最后一行（前面是 argparse 的用法），terraform 一次都没多跑。"""
        before = len(self.calls())
        code, output = self.apply(name, *options)
        self.assertEqual(code, 2, output)
        self.assertIn(reason, output.splitlines()[-1])
        self.assertEqual(len(self.calls()), before)

    def kubernetes_options(self, **changes):
        options = {"kubernetes-host": "https://192.0.2.20:6443", "kubernetes-ca-file": self.write("k8s/ca.pem", "ca"),
                   "token-reviewer-jwt-file": self.write("k8s/token", "reviewer-value\n"), "kubernetes-namespace": "prod-a"}
        options.update({name.replace("_", "-"): value for name, value in changes.items()})
        return [word for name, value in options.items() if value for word in (f"--{name}", value)]

    def test_every_variable_given_is_declared_and_every_required_one_is_given(self):
        """名字写错时 terraform 不报错，只当没给；没有缺省值的漏给则直接失败。"""
        for name, options in (("keycloak", []), ("openbao", ["--kubernetes-auth", *self.kubernetes_options()])):
            given = {key.removeprefix("TF_VAR_") for key in self.given(name, *options) if key.startswith("TF_VAR_")}
            declared = declared_variables(name)
            self.assertLessEqual(given, set(declared), name)
            self.assertLessEqual({variable for variable, has_default in declared.items() if not has_default}, given, name)

    def test_client_secret_names_are_the_ones_the_module_looks_up(self):
        clients = (OPS / "keycloak/terraform/clients.tf").read_text(encoding="utf-8")
        self.assertEqual(set(re.findall(r'lookup\(var\.client_secrets, "(\w+)", null\)', clients)), set(SECRETS))

    def test_keycloak_gets_its_realm_addresses_and_secrets_from_the_two_files(self):
        self.server.update(MW_KEYCLOAK_PORT="9443", MW_OPENBAO_PORT="9200")
        self.values["GITHUB_KEYCLOAK_ISSUER_URI"] = "https://mw.example.test:9443/realms/prod-a"
        given = self.given("keycloak")
        self.assertEqual(given["TF_VAR_realm"], "prod-a")
        self.assertEqual(given["TF_VAR_keycloak_url"], "https://mw.example.test:9443")
        self.assertEqual(given["TF_VAR_openbao_url"], "https://mw.example.test:9200")
        self.assertEqual(given["TF_VAR_root_ca_file"], str(self.data / "public/bootstrap-ca.pem"))
        self.assertEqual(given["TF_VAR_admin_client_id"], "fleet-bootstrap")
        self.assertEqual(given["TF_VAR_admin_client_secret"], "bootstrap-value")
        self.assertEqual(given["TF_VAR_manage_master"], "false")
        self.assertEqual(json.loads(given["TF_VAR_client_secrets"]), {client: f"{client}-value" for client in SECRETS})

    def test_keycloak_is_reached_by_its_public_name_and_openbao_by_the_internal_one(self):
        """签发地址、证书都用公开域名；OpenBao 只有维护者与服务连，照旧走内网地址。"""
        self.server["MW_PUBLIC_HOST"] = "fleet.example.test"
        self.values["GITHUB_KEYCLOAK_ISSUER_URI"] = "https://fleet.example.test:8443/realms/prod-a"
        given = self.given("keycloak", NO_PROXY="localhost")
        self.assertEqual(("https://fleet.example.test:8443", "https://mw.example.test:8200", "localhost,fleet.example.test"),
                         (given["TF_VAR_keycloak_url"], given["TF_VAR_openbao_url"], given["NO_PROXY"]))
        given = self.given("openbao")
        self.assertEqual(("https://mw.example.test:8200", "https://fleet.example.test:8443/realms/prod-a"),
                         (given["VAULT_ADDR"], given["TF_VAR_keycloak_issuer"]))
        self.values["GITHUB_KEYCLOAK_ISSUER_URI"] = "https://mw.example.test:8443/realms/prod-a"
        self.refuse("keycloak", "先用 bootstrap.py env-file 刷新")

    @unittest.skipUnless(shutil.which("openssl"), "这台机器没有 openssl")
    def test_terraform_waits_until_keycloak_serves_a_certificate_it_can_trust(self):
        """拿走正式证书、换一家 CA 时，public 里的 CA 当场就换，Keycloak 最多一分钟后才重读自己的那张：Terraform 不等，一连就失败。"""
        authority = ("basicConstraints=critical,CA:TRUE", "keyUsage=critical,keyCertSign")
        for name in ("old", "new"):
            certificate(self.work / name, name, authority)
            certificate(self.work / name / "keycloak", "keycloak", ["subjectAltName=IP:127.0.0.1"], self.work / name)
        shutil.copy(self.work / "new/cert.pem", self.data / "public/bootstrap-ca.pem")
        for title, replaced_after, waited in (("过一会儿换上", 10, 10), ("一直没换", None, 120), ("连不上", None, 0)):
            keycloak, now = Server(self.work / "old/keycloak", lambda *_: (200, b"")), [0]
            self.addCleanup(keycloak.close)
            if title == "连不上":
                keycloak.close()
            self.server.update(MW_ADVERTISE_HOST="127.0.0.1", MW_KEYCLOAK_PORT=str(keycloak.port))
            self.values["GITHUB_KEYCLOAK_ISSUER_URI"] = f"https://127.0.0.1:{keycloak.port}/realms/prod-a"

            def sleep(seconds):
                now[0] += seconds
                if now[0] == replaced_after:
                    keycloak.server.socket.context.load_cert_chain(self.work / "new/keycloak/cert.pem", self.work / "new/keycloak/key.pem")

            with self.subTest(title), mock.patch.object(check_support.time, "sleep", sleep), \
                    mock.patch.object(check_support.time, "monotonic", lambda: now[0]):
                code, output = self.apply("keycloak")
                self.assertEqual((0, waited), (code, now[0]), output)
                self.assertEqual(title == "一直没换", "信不过" in output)

    def test_login_callbacks_follow_the_origins_in_the_environment_file(self):
        self.values["GITHUB_ADMIN_WEB_ORIGINS"] = "https://admin.example.test/,https://app.example.test"
        given = self.given("keycloak")
        self.assertEqual(json.loads(given["TF_VAR_gateway_redirect_uris"]),
                         ["https://app.example.test/login/oauth2/code/keycloak", "https://admin.example.test/login/oauth2/code/keycloak"])
        self.assertEqual(json.loads(given["TF_VAR_gateway_post_logout_redirect_uris"]),
                         ["https://app.example.test/", "https://admin.example.test/"])

    def test_empty_origins_fall_back_to_loopback_and_say_so(self):
        """env-file 首次把两个来源写成空值：从零部署先把域建起来，填好地址再跑一次。"""
        self.values.update(GITHUB_GATEWAY_PUBLIC_URL="", GITHUB_ADMIN_WEB_ORIGINS="")
        code, output = self.apply("keycloak")
        self.assertEqual(code, 0, output)
        self.assertIn("还空着", output)
        self.assertEqual(json.loads(self.calls()[-1]["environment"]["TF_VAR_gateway_redirect_uris"]),
                         ["http://localhost:7100/login/oauth2/code/keycloak"])

    def test_openbao_is_reached_by_its_certificate_name_with_the_initial_root_token(self):
        given = self.given("openbao")
        self.assertEqual({key: value for key, value in given.items() if key.startswith("VAULT_")}, {
            "VAULT_ADDR": "https://mw.example.test:8200", "VAULT_CACERT": str(self.data / "public/trust-bundle.pem"),
            "VAULT_TLS_SERVER_NAME": "openbao.prod-a.internal", "VAULT_TOKEN": "root-token-value"})
        self.assertEqual(given["TF_VAR_trust_domain"], "prod-a")
        self.assertEqual(given["TF_VAR_enable_oidc_admin"], "true")
        self.assertEqual(given["TF_VAR_admin_ui_url"], "https://mw.example.test:8200")
        self.assertEqual(given["TF_VAR_oidc_client_secret"], "openbao-value")
        self.assertNotIn("TF_VAR_enable_kubernetes_auth", given)

    def test_another_management_token_is_used_once_the_root_token_has_been_put_away(self):
        (self.data / "openbao/operator/root-token").unlink()
        self.assertEqual(self.given("openbao", BAO_TOKEN="admin-token-value")["VAULT_TOKEN"], "admin-token-value")
        self.refuse("openbao", "BAO_TOKEN")

    def test_maintainer_login_stays_off_without_its_client_secret(self):
        del self.values["GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET"]
        given = self.given("openbao")
        self.assertEqual(given["TF_VAR_enable_oidc_admin"], "false")
        self.assertNotIn("TF_VAR_oidc_client_secret", given)

    def test_kubernetes_login_needs_the_switch_and_all_four_inputs(self):
        given = self.given("openbao", "--kubernetes-auth", *self.kubernetes_options())
        self.assertEqual({key.removeprefix("TF_VAR_"): value for key, value in given.items() if "kubernetes" in key}, {
            "enable_kubernetes_auth": "true", "kubernetes_host": "https://192.0.2.20:6443",
            "kubernetes_ca_pem_file": str(self.work / "k8s/ca.pem"), "kubernetes_token_reviewer_jwt": "reviewer-value",
            "kubernetes_namespace": "prod-a"})
        for missing in ("kubernetes_host", "kubernetes_ca_file", "token_reviewer_jwt_file", "kubernetes_namespace"):
            self.refuse("openbao", "--" + missing.replace("_", "-"), "--kubernetes-auth", *self.kubernetes_options(**{missing: None}))
        self.refuse("openbao", "要和 --kubernetes-auth 一起给", *self.kubernetes_options())
        self.refuse("openbao", "https://主机:端口", "--kubernetes-auth",
                    *self.kubernetes_options(kubernetes_host="http://192.0.2.20:6443"))

    def test_a_cluster_login_in_use_is_only_switched_off_when_told_so(self):
        """terraform 照参数收敛：漏带这几个参数，集群里全部服务的登录方式就被删掉，还以 0 退出。"""
        def state(kind="vault_auth_backend", name="kubernetes", instances=({"index_key": 0},)):
            self.write("state/terraform.tfstate", json.dumps(
                {"version": 4, "resources": [{"mode": "managed", "type": kind, "name": name, "instances": instances}]}))

        state()
        self.refuse("openbao", "--no-kubernetes-auth")
        self.refuse("openbao", "--no-kubernetes-auth", "--plan-only")
        self.assertNotIn("TF_VAR_enable_kubernetes_auth", self.given("openbao", "--no-kubernetes-auth"))
        state()
        given = self.given("openbao", "--kubernetes-auth", *self.kubernetes_options())
        self.assertEqual(given["TF_VAR_enable_kubernetes_auth"], "true")
        for changes in ({"name": "approle"}, {"kind": "vault_policy"}, {"instances": ()}):
            with self.subTest(changes=changes):
                state(**changes)
                self.given("openbao")

    def test_mismatched_or_incomplete_files_stop_before_terraform(self):
        def changed(target, **changes):
            return mock.patch.dict(target, changes)

        with changed(self.values, GITHUB_KEYCLOAK_ISSUER_URI="https://old.example.test:8443/realms/prod-a"):
            self.refuse("keycloak", "先用 bootstrap.py env-file 刷新")
        with changed(self.values, GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET=""):
            self.refuse("keycloak", "GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET")
        with changed(self.values, GITHUB_GATEWAY_PUBLIC_URL="https://app.example.test/console"):
            self.refuse("keycloak", "GITHUB_GATEWAY_PUBLIC_URL")
        with changed(self.server, MW_HOME_ENV="prod-b"):
            self.refuse("openbao", "主环境")
        for name in SCRIPTS:
            with changed(self.values, GITHUB_NACOS_NAMESPACE="prod-b"):
                self.refuse(name, "GITHUB_NACOS_NAMESPACE=prod-a")
        for file in ("bootstrap-ca.pem", "trust-bundle.pem"):
            (self.data / "public" / file).unlink()
        for name in SCRIPTS:
            self.refuse(name, "先跑 bootstrap.py up")

    def test_exit_codes(self):
        for name in SCRIPTS:
            for options, exit_codes, expected in (([], {}, 0), ([], {"apply": 1}, 1), ([], {"init": 1}, 1),
                                                  (["--plan-only"], {}, 0), (["--plan-only"], {"plan": 2}, 3),
                                                  (["--plan-only"], {"plan": 1}, 1)):
                with self.subTest(name=name, options=options, exit_codes=exit_codes):
                    self.behave(**exit_codes)
                    self.assertEqual(self.apply(name, *options)[0], expected)

    def test_plan_only_never_applies_and_a_failed_init_stops(self):
        self.apply("keycloak", "--plan-only")
        self.assertEqual([call["arguments"][1] for call in self.calls()], ["init", "plan"])
        self.behave(init=1)
        self.apply("keycloak")
        self.assertEqual([call["arguments"][1] for call in self.calls()], ["init", "plan", "init"])

    def test_state_and_log_stay_private_in_the_given_directory(self):
        given = self.given("keycloak")
        init = self.calls()[0]["arguments"]
        self.assertEqual(init[0], f"-chdir={OPS / 'keycloak/terraform'}")
        self.assertIn(f"-backend-config=path={self.state / 'terraform.tfstate'}", init)
        self.assertEqual(given["TF_DATA_DIR"], str(self.state / ".terraform"))
        for name, mode in ((".", 0o700), ("terraform.tfstate", 0o600), ("terraform.log", 0o600)):
            self.assertEqual((self.state / name).stat().st_mode & 0o777, mode, name)

    def test_outside_terraform_and_vault_settings_are_not_inherited(self):
        given = self.given("openbao", TF_VAR_enable_approle="false", VAULT_NAMESPACE="other", TF_LOG="trace", NO_PROXY="localhost")
        self.assertEqual({"TF_VAR_enable_approle", "VAULT_NAMESPACE", "TF_LOG"} & set(given), set())
        # 这台机器直连，不经代理
        self.assertEqual(given["NO_PROXY"], "localhost,mw.example.test")

    def test_output_has_resource_names_and_summaries_only(self):
        """诊断正文与变更内容可能带地址或值，只进状态目录里的日志。"""
        self.behave([*map(json.dumps, (
            {"type": "planned_change", "change": {"resource": {"addr": "keycloak_realm.this"}, "action": "update"}, "note": "private"},
            {"type": "change_summary", "changes": {"add": 0, "change": 1, "remove": 0, "operation": "plan"}},
            {"type": "diagnostic", "diagnostic": {"severity": "warning", "summary": "Deprecated", "detail": "private",
                                                  "address": "keycloak_realm.this"}})), "private, not json"], plan=2)
        code, output = self.apply("keycloak", "--plan-only")
        self.assertEqual(code, 3)
        self.assertEqual(output.splitlines(), [
            "Keycloak prod-a：keycloak_realm.this：update", "Keycloak prod-a：新增 0，修改 1，删除 0",
            "Keycloak prod-a：warning：Deprecated（keycloak_realm.this）", "Keycloak prod-a：有变更"])
        self.assertIn("private, not json", (self.state / "terraform.log").read_text(encoding="utf-8"))

    def test_an_unfamiliar_line_never_interrupts_a_running_apply(self):
        """这时 terraform 已经在改远端：看不懂的行只进日志，一行输出都没有也照样走完。"""
        odd = ["null", "5", "[]", '"text"', "{}", '{"type": "diagnostic"}', '{"type": "diagnostic", "diagnostic": null}',
               '{"type": "diagnostic", "diagnostic": "text"}', '{"type": "change_summary", "changes": []}']
        for lines in (odd, []):
            with self.subTest(lines=len(lines)):
                self.behave(lines)
                code, output = self.apply("keycloak")
                self.assertEqual((code, output.splitlines()), (0, ["Keycloak prod-a：已是目标状态"]))
                log = (self.state / "terraform.log").read_text(encoding="utf-8").splitlines()
                self.assertEqual(log, lines * 2)  # init 与 apply 各一遍

    def test_the_server_file_is_read_like_compose_reads_it(self):
        path = self.write("other/.env", "# 注释\nMW_A=plain\nMW_B='kept # here'\nMW_C=\"double\"  # 注释\nMW_D=value # 注释\nMW_E=with#hash\n\nMW_F=\n")
        self.assertEqual(terraform_env.server_settings(path.parent), {
            "MW_A": "plain", "MW_B": "kept # here", "MW_C": "double", "MW_D": "value", "MW_E": "with#hash", "MW_F": ""})
        path.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "0600"):
            terraform_env.server_settings(path.parent)


if __name__ == "__main__":
    unittest.main()
