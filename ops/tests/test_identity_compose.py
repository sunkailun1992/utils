"""compose.yaml 里 tls-init、keycloak、openbao、openbao-init、openbao-agent 五个服务：换地址只改一处、口令不进连接串与命令行、
谁等谁、谁能写哪里。

两条健康检查命令都真跑一遍：Keycloak 的对着假的管理端口，OpenBao 的对着假的 bao。其余只读 YAML，真实启动以中间件演练工作流为准。
镜像锁定、内存上限、依赖条件这些各服务共同的约定在 test_middleware_compose.py。
"""
import http.server
import json
import re
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "openbao")]
from enroll_service import _CREDENTIALS as CREDENTIAL_FILES
from render_nacos import yaml_json

MIDDLEWARE = OPS / "compose/middleware"
SERVICES = ("tls-init", "keycloak", "openbao", "openbao-init", "openbao-agent")
DATA_ROOT = r"\$\{MW_DATA_ROOT(?::\?[^}]*)?\}"

# bao status 的替身，退出码与输出由用例给；带 -tls-skip-verify 才连得上，等于监听证书已经过期。
# 别的命令一律退出 2，照真命令连不上时的样子：拿 operator init -status 判断“没初始化”，会把连不上也当成没初始化。
FAKE_BAO = """#!/bin/sh
case "$*" in "status "*-tls-skip-verify*) ;; *) exit 2 ;; esac
case "$*" in *-format=json*) printf '%s\\n' "$STATUS" ;; esac
exit "$STATUS_CODE"
"""


class ManagementPort(http.server.BaseHTTPRequestHandler):
    """Keycloak 管理端口的替身：就绪时 200，没就绪 503。"""
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        ready = self.server.ready and self.path == "/health/ready" and self.headers.get("Host")
        self.send_response(200 if ready else 503)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"{}")

    def log_message(self, *_):
        pass


class IdentityComposeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.services = yaml_json((MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8"))["services"]

    def test_everything_that_varies_comes_from_the_host_file(self):
        """插值只认 MW_*；主环境名、对外地址、口令没给就停在解析阶段，不带着空值起来。"""
        text = json.dumps([self.services[name] for name in SERVICES], ensure_ascii=False)
        self.assertEqual({key for key in re.findall(r"\$\{(\w+)", text) if not key.startswith("MW_")}, set())
        for key in ("MW_HOME_ENV", "MW_ADVERTISE_HOST", "MW_DATA_ROOT", "MW_KEYCLOAK_DB_PASSWORD",
                    "MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET", "MW_OPENBAO_DB_PASSWORD"):
            self.assertIn("${" + key + ":?", text, key)

    def test_the_address_browsers_use_reaches_keycloak_and_its_certificate_from_the_same_keys(self):
        """公开域名优先，没有就是对外地址。"""
        keycloak, tls = self.services["keycloak"], self.services["tls-init"]
        self.assertRegex(keycloak["environment"]["KC_HOSTNAME"],
                         r"^https://\$\{MW_PUBLIC_HOST:-\$\{MW_ADVERTISE_HOST:\?[^}]*\}\}:\$\{MW_KEYCLOAK_PORT:-8443\}$")
        self.assertRegex(tls["environment"]["MW_ADVERTISE_HOST"], r"^\$\{MW_ADVERTISE_HOST:\?[^}]*\}$")
        self.assertEqual(tls["environment"]["MW_PUBLIC_HOST"], "${MW_PUBLIC_HOST:-}")
        self.assertEqual(keycloak["ports"], ["${MW_BIND_ADDRESS:-0.0.0.0}:${MW_KEYCLOAK_PORT:-8443}:8443"])

    def test_containers_that_call_keycloak_find_the_public_name_on_this_machine(self):
        """OpenBao 开维护者登录要去 Keycloak 取公钥，Prometheus 抓 RAG 引擎之前要去取令牌，用的都是公开域名：直接指到这台机器，不靠
        DNS，也不到外网绕一圈。"""
        for name in ("openbao", "prometheus"):
            with self.subTest(service=name):
                self.assertEqual(["${MW_PUBLIC_HOST:-host.docker.internal}:${MW_PUBLIC_HOST_ADDRESS:-host-gateway}"],
                                 self.services[name].get("extra_hosts"))

    def test_a_replaced_certificate_is_picked_up_without_a_restart(self):
        """放好正式证书、重跑一次就换上。Keycloak 缺省一小时才重读，等那么久会以为没换成；它不收 30 秒以下的。"""
        self.assertEqual("1m", self.services["keycloak"]["environment"]["KC_HTTPS_CERTIFICATES_RELOAD_PERIOD"])
        self.assertEqual("1", self.services["rustfs"]["environment"]["RUSTFS_TLS_RELOAD_ENABLE"])

    def test_passwords_only_travel_as_environment_variables(self):
        for name in SERVICES:
            service = self.services[name]
            shown = json.dumps([service.get(key) for key in ("command", "entrypoint", "healthcheck", "volumes")])
            self.assertNotRegex(shown, r"PASSWORD|SECRET", name)
        self.assertNotIn("${", self.services["openbao"]["environment"]["BAO_PG_CONNECTION_URL"])

    def test_the_bootstrap_client_is_the_one_terraform_logs_in_with(self):
        source = (OPS / "keycloak/apply_env.py").read_text(encoding="utf-8")
        client = self.services["keycloak"]["environment"]["KC_BOOTSTRAP_ADMIN_CLIENT_ID"]
        self.assertIn(f'ADMIN_CLIENT_ID = "{client}"', source)

    def test_one_shot_tasks_reuse_the_pinned_images_and_publish_nothing(self):
        self.assertEqual(self.services["tls-init"]["image"], self.services["postgres"]["image"])
        self.assertEqual(self.services["openbao-init"]["image"], self.services["openbao"]["image"])
        for name in ("tls-init", "openbao-init"):
            self.assertNotIn("ports", self.services[name], name)

    def test_openbao_is_healthy_before_initialization_but_not_while_sealed_or_unreachable(self):
        """openbao-init 等它健康才起来：没初始化、监听证书过期都要算健康，不然互相等死；初始化过却封着、连不上才算坏。"""
        kind, command = self.services["openbao"]["healthcheck"]["test"]
        self.assertEqual(kind, "CMD-SHELL")
        with tempfile.TemporaryDirectory() as directory:
            bao = Path(directory) / "bao"
            bao.write_text(FAKE_BAO, encoding="utf-8")
            bao.chmod(0o755)
            for state, code, status, healthy in (
                    ("已解封", 0, {"initialized": True, "sealed": False}, True),
                    ("没初始化", 2, {"initialized": False, "sealed": True}, True),
                    ("初始化过却封着", 2, {"initialized": True, "sealed": True}, False),
                    ("连不上", 1, None, False)):
                with self.subTest(state=state):
                    # Compose 把 $$ 还原成 $；bao 的 JSON 也是缩进两格、冒号后一个空格
                    result = subprocess.run(["sh", "-c", command.replace("$$", "$")], capture_output=True, timeout=20,
                                            env={"PATH": f"{directory}:/usr/bin:/bin", "STATUS_CODE": str(code),
                                                 "STATUS": json.dumps(status, indent=2) if status else ""})
                    self.assertEqual(result.returncode == 0, healthy)

    def test_openbao_init_shares_the_process_namespace_it_signals(self):
        """换好监听证书后给 openbao 的 PID 1 发 SIGHUP，不共用进程命名空间就发不到。"""
        self.assertEqual(self.services["openbao-init"]["pid"], "service:openbao")
        self.assertEqual(self.services["openbao-init"]["user"], "0:0")

    def test_no_long_running_service_depends_on_the_processes_of_another(self):
        """主机重启时 Docker 不按先后起这样的容器，先起的那个失败了也不再试；代理因此只写文件，不发信号。"""
        self.assertEqual([name for name, service in self.services.items() if "pid" in service], ["openbao-init"])

    def test_openbao_and_its_agent_run_what_tls_init_prepared(self):
        """两个容器都不以 root 运行，在只认主组的 NAS 上读不到绑进来的 init/。"""
        for name, file in (("openbao", "serve.sh"), ("openbao-agent", "agent.hcl")):
            service = self.services[name]
            with self.subTest(service=name):
                self.assertIn(f"/openbao/run/{file}", " ".join([*service.get("entrypoint", []), *service["command"]]))
                self.assertTrue((MIDDLEWARE / "init/openbao" / file).is_file())
                self.assertEqual([volume for volume in service["volumes"] if volume.startswith("./")], [])
                self.assertRegex("\n".join(service["volumes"]), rf"(?m)^{DATA_ROOT}/openbao/run:/openbao/run:ro$")

    def test_the_agent_configuration_fits_its_container(self):
        """配置里用到的变量、目录与凭据文件，编排和登记脚本都真的给；有效期与 openbao-init 签的一样长。"""
        agent = self.services["openbao-agent"]
        config = (MIDDLEWARE / "init/openbao/agent.hcl").read_text(encoding="utf-8")
        self.assertEqual(set(re.findall(r'env "(\w+)"', config)), {"MW_HOME_ENV", "LISTENER_TTL"})
        self.assertLessEqual({"MW_HOME_ENV", "LISTENER_TTL", "BAO_ADDR", "BAO_CACERT", "BAO_TLS_SERVER_NAME"},
                             set(agent["environment"]))
        targets = {volume.removesuffix(":ro").rsplit(":", 1)[1] for volume in agent["volumes"]}
        self.assertEqual(set(re.findall(r'"(/openbao/[a-z]+)/', config)) | {"/openbao/run"}, targets)
        self.assertEqual(re.findall(r'"/openbao/agent/(\w+)"', config), list(CREDENTIAL_FILES))
        script = (MIDDLEWARE / "init/openbao/init.sh").read_text(encoding="utf-8")
        self.assertEqual(re.findall(r" ttl=(\d+h)", script), [agent["environment"]["LISTENER_TTL"]])

    def test_an_agent_that_cannot_do_its_work_exits(self):
        """登录不上、签不了都要退出，由 Docker 反复拉起，status 才看得出来。缺省是自己一直重试：容器照样健康，要到监听证书过期那天
        才会发现。"""
        config = (MIDDLEWARE / "init/openbao/agent.hcl").read_text(encoding="utf-8")
        for name in ("exit_on_err", "exit_on_retry_failure"):
            self.assertRegex(config, rf"(?m)^\s*{name}\s*=\s*true$")

    def test_failing_logins_do_not_lock_an_approle_out(self):
        """OpenBao 缺省连错 5 次就锁 15 分钟：凭据失效的代理一直在重试，重新登记时核对新凭据的那次登录也会跟着被拒。"""
        template = (MIDDLEWARE / "init/openbao/openbao.hcl.template").read_text(encoding="utf-8")
        self.assertRegex(template, r'(?m)^user_lockout "approle" \{\n\s+disable_lockout = "true"\n\}$')

    def test_the_agent_can_only_write_the_listener_certificate(self):
        agent = self.services["openbao-agent"]
        self.assertEqual([volume for volume in agent["volumes"] if not volume.endswith(":ro")],
                         ["${MW_DATA_ROOT}/openbao/tls:/openbao/tls"])
        self.assertEqual((agent["image"], agent["cap_drop"], agent["security_opt"]),
                         tuple(self.services["openbao"][key] for key in ("image", "cap_drop", "security_opt")))

    def test_servers_wait_for_certificates_and_their_databases(self):
        for name in ("keycloak", "openbao"):
            self.assertEqual(set(self.services[name]["depends_on"]), {"tls-init", "postgres", "postgres-init"}, name)

    def test_openbao_can_only_write_its_audit_directory(self):
        openbao = self.services["openbao"]
        writable = [volume for volume in openbao["volumes"] if not volume.endswith(":ro")]
        self.assertEqual(len(writable), 1)
        self.assertRegex(writable[0], rf"^{DATA_ROOT}/openbao/audit:/openbao/audit$")
        self.assertEqual(openbao["cap_drop"], ["ALL"])
        self.assertEqual(openbao["security_opt"], ["no-new-privileges:true"])

    def test_no_container_but_the_one_shot_tasks_sees_a_ca_key(self):
        """引导 CA 在 tls/ 下，中间 CA 在 tls/identity 下，身份根与 root 令牌在 openbao/operator 下。"""
        for name, service in self.services.items():
            if name in ("prepare", "tls-init", "openbao-init"):
                continue
            for volume in service.get("volumes", []):
                if isinstance(volume, str) and re.match(DATA_ROOT, volume):
                    path = re.sub(rf"^{DATA_ROOT}", "", volume).split(":")[0].rstrip("/")
                    self.assertNotIn(path, ("", "/tls", "/tls/identity", "/openbao", "/openbao/operator"), name)

    def test_openbao_configuration_paths_are_the_mounted_ones(self):
        template = (MIDDLEWARE / "init/openbao/openbao.hcl.template").read_text(encoding="utf-8")
        targets = {volume.removesuffix(":ro").rsplit(":", 1)[1] for volume in self.services["openbao"]["volumes"]}
        used = set(re.findall(r'"(?:file://)?(/openbao/[a-z]+)', template))
        self.assertEqual(used | {"/openbao/config", "/openbao/run"}, targets)

    def test_keycloak_health_check_follows_the_management_endpoint(self):
        command = self.services["keycloak"]["healthcheck"]["test"]
        self.assertEqual(command[0], "CMD")
        with http.server.HTTPServer(("127.0.0.1", 0), ManagementPort) as server:
            threading.Thread(target=server.serve_forever, daemon=True).start()
            check = [word.replace("$$", "$").replace("/9000", f"/{server.server_address[1]}") for word in command[1:]]
            for ready in (True, False):
                server.ready = ready
                self.assertEqual(subprocess.run(check, capture_output=True, timeout=20).returncode == 0, ready)
            server.shutdown()
        self.assertNotEqual(subprocess.run(check, capture_output=True, timeout=20).returncode, 0)


if __name__ == "__main__":
    unittest.main()
