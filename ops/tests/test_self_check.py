"""装完以后的自检：该核对的都跑到，一项没过不挡后面的，端口、内存与还要调整的说得清楚。

子命令换成假的，Docker 换成按表应答的函数。真的在一台机器上跑，由流水线里从零装的那一遍核对。
"""
import contextlib
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
import bootstrap
import self_check
from fleet_provision import SERVICES as JAVA

EVERYWHERE, LOCAL = ("0.0.0.0", "::"), ("127.0.0.1",)
MIDDLEWARE = {"postgres": (5432, EVERYWHERE), "keycloak": (8443, EVERYWHERE), "openbao": (8200, EVERYWHERE)}
SERVICES = {**dict.fromkeys(JAVA), "gateway": (7100, LOCAL), "admin-web": (443, EVERYWHERE), "rag-engine-envoy": (18091, EVERYWHERE)}


class SelfCheckTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.commands, self.codes, self.unhealthy, self.missing, self.memory = [], {}, set(), set(), {}
        self.stacks = {"middleware": dict(MIDDLEWARE), "services": dict(SERVICES)}
        self.server(MW_PROFILES="vector,graph,ai,engine,web")
        self.environment()
        self.write("services/.env", {"COMPOSE_FILE": "compose.yaml"})
        self.write("images.env", {})  # 服务由安装程序起
        for target, name, value in ((bootstrap.Docker, "run", self.docker), (bootstrap.Docker, "preflight", lambda *_: ("linux/amd64", 0)),
                                    (subprocess, "run", self.fake_run)):
            patcher = mock.patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def write(self, name, values):
        path = self.root / name
        path.parent.mkdir(exist_ok=True)
        path.write_text("".join(f"{key}={value}\n" for key, value in values.items()))
        path.chmod(0o600)

    def server(self, **changes):
        keys = {key: "0123456789abcdef" for keys in bootstrap.GROUP_KEYS.values() for key in keys}
        self.write("middleware/.env", {"MW_ADVERTISE_HOST": "192.0.2.10", "MW_PUBLIC_HOST": "fleet.example.test", "MW_HOME_ENV": "demo", "MW_DATA_ROOT": self.root / "data",
                                       "MW_NACOS_PORT": "8848", "MW_NACOS_GRPC_PORT": "9848", "MW_PROJECT": "middleware", "MW_QWEN_API_KEY": "own-qwen-key",
                                       "MW_DEEPSEEK_API_KEY": "own-deepseek-key", **keys, **changes})

    def environment(self, **changes):
        reminded = {key: "filled-in" for key, _, remind, _ in self_check.EXTERNAL if remind}
        self.write("env/demo.env", {**reminded, "GITHUB_NACOS_NAMESPACE": "demo", "GITHUB_ADMIN_WEB_URL": "https://fleet.example.test",
                                    "GITHUB_GATEWAY_PUBLIC_URL": "https://fleet.example.test", "GITHUB_ADMIN_WEB_ORIGINS": "https://fleet.example.test", **changes})

    def docker(self, command, text=None, timeout=None):
        """两个项目各有哪些服务看 self.stacks，没有容器的写在 self.missing 里；编号就是“项目/服务”。"""
        directory = command[command.index("--project-directory") + 1] if "--project-directory" in command else ""
        rows = {f"{Path(directory).name}/{name}": ports for name, ports in self.stacks.get(Path(directory).name, {}).items()}
        if command[-2:] == ["config", "--services"]:
            return bootstrap.Result(0, "".join(number.partition("/")[2] + "\n" for number in rows), "")
        if "ps" in command:
            return bootstrap.Result(0, "".join(number + "\n" for number in rows if number.partition("/")[2] not in self.missing), "")
        asked = [word for word in command if word.partition("/")[0] in self.stacks]
        if "stats" in command and not asked:  # 不带编号就是全部，别人的也在里面
            return bootstrap.Result(0, "someone-else 1GiB / 2GiB\n", "")
        lines = []
        for number in asked:
            stack, _, service = number.partition("/")
            if "stats" in command:
                lines.append(f"{number} {self.memory.get(service, '512MiB / 1GiB')}")
            elif self_check._PORTS in command:
                ports = self.stacks[stack][service]
                lines.append(service + " " + json.dumps({"8080/tcp": [{"HostIp": address, "HostPort": str(ports[0])} for address in ports[1]] if ports else None}))
            else:
                lines.append(json.dumps({"service": service, "oneoff": "False", "image": "sha256:1", "restart": "unless-stopped", "state": "running", "exit": 0,
                                         "health": "unhealthy" if service in self.unhealthy else "healthy"}))
        return bootstrap.Result(0, "".join(line + "\n" for line in lines), "")

    def fake_run(self, command, **options):
        self.assertEqual((sys.executable, subprocess.DEVNULL), (command[0], options["stdin"]))
        self.commands.append([word.replace(str(self.root), "W").replace(str(OPS), "R") for word in command[1:]])
        return subprocess.CompletedProcess(command, self.codes.get(Path(command[1]).name, 0))

    def check(self):
        self.commands.clear()
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = self_check.main(["--env", "demo", "--env-file", str(self.root / "env/demo.env"), "--work-dir", str(self.root)])
        output = out.getvalue() + error.getvalue()
        for value in ("own-qwen-key", "0123456789abcdef", "临时口令："):
            self.assertNotIn(value, output)
        return code, output

    def line(self, output, word):
        found, = [line for line in output.splitlines() if word in line]
        return found

    def test_everything_that_runs_is_used_once(self):
        code, output = self.check()
        self.assertEqual(0, code, output)
        common = ["--env", "demo", "--env-file", "W/env/demo.env", "--public", "W/data/public"]
        self.assertEqual([["W/middleware/bootstrap.py", "check"], ["R/scripts/check_engine.py", *common, "--identity-root", "W/identity"],
                          ["R/scripts/check_web.py", *common, "--gateway-port", "7100"]], self.commands)
        self.assertIn("还要你调整的：没有", output)
        self.assertIn("自检：都过了", output)

    def test_one_failure_does_not_hide_the_rest(self):
        self.codes = {"bootstrap.py": 1, "check_web.py": 1}
        code, output = self.check()
        self.assertEqual((1, 3), (code, len(self.commands)))
        last = output.splitlines()[-1]
        for word in ("中间件", "管理后台"):
            self.assertIn(word, last)
        self.assertNotIn("RAG 引擎", last)
        self.assertIn("开着的端口", output)

    def test_a_container_that_is_not_well_is_named(self):
        """单独跑的时候，前面没有“等到全部健康”那一步。"""
        self.unhealthy = {"user", "openbao"}
        code, output = self.check()
        self.assertEqual(1, code)
        self.assertEqual(["没有正常在跑：openbao：running，unhealthy", "没有正常在跑：user：running，unhealthy"],
                         [line for line in output.splitlines() if "没有正常在跑" in line])

    def test_services_started_by_hand_may_be_only_some_of_them(self):
        """自己起的，先只起几个也行：没起的只点名，不算没过；起了的照样看。由安装程序起的，少一个都不行。"""
        self.missing = {"user", "mcp", "rag-engine-envoy"}
        code, output = self.check()
        self.assertEqual(1, code)
        self.assertIn("没有正常在跑：user：没有容器", output)
        (self.root / "images.env").unlink()
        code, output = self.check()
        self.assertEqual(0, code, output)
        self.assertNotIn("没有正常在跑", output)
        self.assertIn("9 个服务里的 user、mcp 还没有起", output)
        self.line(output, "RAG 引擎还没有起")
        self.assertEqual(["bootstrap.py", "check_web.py"], [Path(words[0]).name for words in self.commands])
        self.unhealthy = {"message"}
        self.assertEqual(1, self.check()[0])
        self.unhealthy, self.missing = set(), {"postgres"}  # 中间件的一个都不能少
        self.assertEqual(1, self.check()[0])

    def test_nothing_running_is_a_finding_and_not_a_crash(self):
        """一个编号都没有时，docker stats 会把这台机器上别的容器全列出来。"""
        self.missing = {*MIDDLEWARE, *SERVICES}
        code, output = self.check()
        self.assertEqual((1, []), (code, self.commands), output)
        self.assertIn("没有正常在跑：postgres：没有容器", output)
        self.assertNotIn("一共用了", output)

    def test_the_gateway_is_looked_for_on_the_port_it_really_has(self):
        """人把它挪到了别的端口：还照 7100 去看，开在外面也看不出来。"""
        self.stacks["services"]["gateway"] = (17100, EVERYWHERE)
        self.check()
        self.assertEqual(["--gateway-port", "17100"], self.commands[-1][-2:])

    def test_only_the_middleware_is_a_complete_installation_too(self):
        """不给 --images 就只装到中间件与配置：没起的不去核对，也不算没过，但要说一声。"""
        for name in ("services/.env", "images.env"):
            (self.root / name).unlink()
        self.server(MW_PROFILES="", MW_QWEN_API_KEY="")
        self.environment(GITHUB_ADMIN_WEB_URL="")
        code, output = self.check()
        self.assertEqual((0, [["W/middleware/bootstrap.py", "check"]]), (code, self.commands), output)
        self.assertNotIn("MW_QWEN_API_KEY", output)  # 没开模型网关，用不着它
        self.assertIn("--images", self.line(output, "9 个服务还没有起"))
        self.assertNotIn("后台", output)
        self.server(MW_PROFILES="vector,graph,ai,engine,web")
        self.environment()
        code, output = self.check()
        self.assertEqual((0, 1), (code, len(self.commands)))
        for title in ("RAG 引擎", "管理后台"):
            self.line(output, title + "还没有起")
        self.assertNotIn("-- 后台", output)

    def test_ports_are_sorted_by_who_should_reach_them(self):
        output = self.check()[1]
        self.assertIn("ufw", output)
        for title, ports in (("浏览器要连的", "443 admin-web、8443 keycloak"), ("只该给内网的", "5432 postgres、8200 openbao、18091 rag-engine-envoy"),
                             ("只有本机连得到的", "7100 gateway")):
            self.assertEqual(f"  {title}：{ports}", self.line(output, title))
        # 没有管理后台时，浏览器直接打开网关。
        self.server(MW_PROFILES="")
        self.stacks["services"] = {"gateway": (7100, EVERYWHERE)}
        output = self.check()[1]
        self.assertIn("7100 gateway", self.line(output, "浏览器要连的"))
        self.assertNotIn("只有本机", output)

    def test_memory_is_listed_and_whoever_is_nearly_full_is_named(self):
        self.memory = {"postgres": "1.5GiB / 1.5GiB", "user": "900KiB / 1GiB", "gateway": "921MiB / 1GiB", "keycloak": "922MiB / 1GiB"}
        output = self.check()[1]
        line = self.line(output, "一共用了")
        self.assertIn("14 个容器一共用了 8.3 GB", line)
        self.assertLess(line.index("postgres 1536 MB"), line.index("keycloak 922 MB"))
        self.assertIn("user 1 MB", line)
        full = self.line(output, "快到上限的")
        for service, named in (("postgres", True), ("keycloak", True), ("gateway", False)):
            self.assertEqual(named, service in full)
        self.memory = {"user": "-- / --"}  # 正好这时停掉的
        output = self.check()[1]
        self.assertIn("13 个容器", output)
        self.assertNotIn("快到上限的", output)
        self.memory = dict.fromkeys((*MIDDLEWARE, *SERVICES), "0B / 0B")  # 系统没有开内存统计
        self.assertNotIn("快到上限的", self.check()[1])

    def test_what_is_left_for_people_is_listed_with_the_place_to_change_it(self):
        self.server(MW_PROFILES="vector,graph,ai,engine,web", MW_QWEN_API_KEY="")
        self.environment(GITHUB_GOOGLE_API_KEY="")
        code, output = self.check()
        self.assertEqual(0, code)
        self.assertIn(str(self.root / "middleware/.env"), self.line(output, "MW_QWEN_API_KEY 空着"))
        self.assertIn(str(self.root / "env/demo.env"), self.line(output, "GITHUB_GOOGLE_API_KEY 空着"))
        self.assertNotIn("MW_DEEPSEEK_API_KEY", output)
        self.assertIn("--work-dir", self.line(output, "还要你调整的"))

    def test_an_address_left_over_from_another_machine_is_named(self):
        """换过主机地址、手填的没跟着换：登录会跳去旧机器，别处都看不出来。自己有代理的也会列出来，由人判断。"""
        self.server(MW_PROFILES="", MW_ADVERTISE_HOST="DiskStation")
        self.environment(GITHUB_ADMIN_WEB_URL="", GITHUB_GATEWAY_PUBLIC_URL="http://192.0.2.77:7100",
                         GITHUB_ADMIN_WEB_ORIGINS="http://diskstation:7100,https://fleet.example.test:8443,https://old.example.test")
        output = self.check()[1]
        self.assertIn("http://192.0.2.77:7100 不是这台机器的地址", self.line(output, "GITHUB_GATEWAY_PUBLIC_URL"))
        self.assertIn("里的 https://old.example.test 不是", self.line(output, "GITHUB_ADMIN_WEB_ORIGINS"))

    def test_the_end_says_where_to_sign_in(self):
        (self.root / "admin").mkdir()
        (self.root / "admin/alice.txt").write_text("# 说明\n登录名：alice\n临时口令：abcde\n")
        (self.root / "admin/bob.txt").write_text("")
        output = self.check()[1]
        self.assertIn(str(self.root / "data/public/bootstrap-ca.pem"), self.line(output, "https://fleet.example.test"))
        self.assertIn(str(self.root / "admin/alice.txt"), self.line(output, "管理员 alice"))
        self.assertNotIn("bob", output)

    def test_parameters_that_do_not_fit_are_refused(self):
        self.environment(GITHUB_NACOS_NAMESPACE="another")
        code, output = self.check()
        self.assertEqual((2, []), (code, self.commands))
        self.assertIn("another" if "another" in output else "GITHUB_NACOS_NAMESPACE", output)
        with mock.patch.object(bootstrap.Docker, "preflight", side_effect=bootstrap.ProvisionError("连不上 Docker 守护进程", 3)):
            self.environment()
            self.assertEqual(3, self.check()[0])


if __name__ == "__main__":
    unittest.main()
