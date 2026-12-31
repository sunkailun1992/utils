"""从零搭环境的编排：依次调哪些命令、带什么参数、失败停在哪一步。子命令一律换成假的，不需要 Docker 与 terraform。"""
import contextlib
import io
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / "scripts"))
import fresh_environment
from nacos_groups import GROUPS

BOOTSTRAP, ENVIRONMENT = "W/middleware/bootstrap.py", ["--env", "github-ci", "--env-file", "W/env/github-ci.env"]
SYNC, ENROLL = "R/ops/scripts/sync_nacos.py", "R/ops/openbao/enroll_service.py"
IMAGES, OFFLINE = "R/ops/scripts/service_images.py", "R/ops/scripts/offline_images.py"
CHECK = ["R/ops/scripts/self_check.py", *ENVIRONMENT, "--work-dir", "W"]
ADDRESSES = ("GITHUB_GATEWAY_PUBLIC_URL", "GITHUB_ADMIN_WEB_ORIGINS")
FIRST_TIME = ("--env", "github-ci", "--host-type", "linux", "--advertise-host", "192.0.2.10")
SERVICES = ("gateway", "user", "message", "report", "ai", "ai-agent", "ai-memory", "rag", "mcp")
PROBES = "GITHUB_FLEET_HTTP_ANONYMOUS_PROBES=true"
DEFAULTS = ("GITHUB_GATEWAY_PUBLIC_URL=http://192.0.2.10:7100", "GITHUB_ADMIN_WEB_ORIGINS=http://192.0.2.10:7100", PROBES)


def read_settings(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines())


def rendered(group):
    return "W/rendered/github-ci/" + group


class FreshEnvironmentTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.work, self.compose = self.root / "fleet", self.root / "compose"
        for name in ("middleware/bootstrap.py", "services/compose.yaml"):
            (self.compose / name).parent.mkdir(parents=True)
            (self.compose / name).write_text("# 假的\n")
        self.commands, self.codes, self.user = [], {}, 0
        for target, name, value in ((fresh_environment, "COMPOSE", self.compose), (subprocess, "run", self.fake_run),
                                    (fresh_environment.os, "geteuid", lambda: self.user),
                                    (fresh_environment.shutil, "which", lambda tool: "/usr/bin/" + tool)):
            patcher = mock.patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def fake_run(self, command, **options):
        """记下命令（工作目录写成 W、仓库写成 R），并留下那条命令会写出的文件，后面的步骤要用。"""
        self.assertEqual(sys.executable, command[0])
        self.assertEqual(fresh_environment.REPOSITORY, options["cwd"])
        words = [word.replace(str(self.work), "W").replace(str(fresh_environment.REPOSITORY), "R") for word in command[1:]]
        self.commands.append(words)
        code = next((code for word, code in self.codes.items() if word in words), 0)
        if words[1] == "init" and not (self.work / "middleware" / ".env").exists():
            self.server(MW_PROFILES=words[words.index("--profiles") + 1] if "--profiles" in words else "")
        if words[1] == "env-file":
            self.environment(Path(command[command.index("--out") + 1]),
                             dict(item.split("=", 1) for flag, item in zip(command, command[1:]) if flag == "--set"))
        if words[0] == IMAGES and not code:
            (self.work / "images.env").touch()
        if words[0].endswith("render_nacos.py"):
            output = Path(command[command.index("--output") + 1])
            output.mkdir(parents=True, exist_ok=True)
            (output / "a.yaml").write_text(output.name + ": 1\n")
        if words[0] == ENROLL and not code:
            for name in words[words.index("--agent") + 1:words.index("--agent-root")]:
                (self.work / "data" / "agents" / name).mkdir(parents=True, exist_ok=True)
        return subprocess.CompletedProcess(command, code)

    def environment(self, path, given):
        """env-file 写出来的环境参数文件，只有后面要读的几个键：开着管理后台，两个地址由它给；关掉了就是空的，除非人另外给。"""
        server, path_exists = read_settings(self.work / "middleware" / ".env"), path.exists()
        values, web = read_settings(path) if path_exists else {}, "web" in server["MW_PROFILES"]
        before, console = values.get("GITHUB_ADMIN_WEB_URL", ""), f"https://{server['MW_ADVERTISE_HOST']}" if web else ""
        for key in ADDRESSES:
            values[key] = console if web or values.get(key) == before else values.get(key, "")
        path.parent.mkdir(exist_ok=True)
        values.update(GITHUB_NACOS_NAMESPACE="github-ci", GITHUB_POSTGRESQL_HOST=server["MW_ADVERTISE_HOST"], GITHUB_ADMIN_WEB_URL=console, **given)
        path.write_text("".join(f"{key}={value}\n" for key, value in values.items()))
        path.chmod(0o600)

    def listed(self, path):
        """自己写的一份镜像清单：9 个服务都有，没有可选分组的。"""
        path.parent.mkdir(exist_ok=True)
        path.write_text("".join(f"FLEET_{name.upper().replace('-', '_')}_IMAGE=own/{name}:1\n" for name in SERVICES))
        return path

    def server(self, **changes):
        """这台机器的服务器参数文件。"""
        values = {"MW_HOST_TYPE": "linux", "MW_ADVERTISE_HOST": "192.0.2.10", "MW_HOME_ENV": "github-ci",
                  "MW_DATA_ROOT": self.work / "data", "MW_OPENBAO_PORT": "18200", "MW_PROFILES": "", **changes}
        path = self.work / "middleware" / ".env"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("".join(f"{key}={value}\n" for key, value in values.items()))
        path.chmod(0o600)

    def run_command(self, *arguments):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = fresh_environment.main(["--work-dir", str(self.work), *map(str, arguments)])
        return code, out.getvalue() + error.getvalue()

    def expected(self, settings=(), previous=False, given=FIRST_TIME, agents=("openbao",), enrolled=("--service", *SERVICES, "--identity-root", "W/identity",
                                                                            "--owner", "10001:10001"),
                 images=None, admins=()):
        """整条从头到尾的命令。given 是交给 init 的参数，agents 是登记哪些证书代理，enrolled 是登记哪些服务；images 是交给镜像清单那一步的
        参数，只装到中间件与配置的是 None；admins 是要建的管理员。"""
        settings = [part for item in settings for part in ("--set", item)]
        service = ["R/ops/scripts/provision_env.py", "service-env", *ENVIRONMENT, "--trust-bundle",
                   "W/data/public/trust-bundle.pem", "--extra-ca", "W/data/public/bootstrap-ca.pem"]
        return [
            [BOOTSTRAP, "init", *given, "--data-root", "W/data"],
            [BOOTSTRAP, "env-file", "--env", "github-ci", "--out", "W/env/github-ci.env", *settings],
            *([] if images is None else [[IMAGES, "--middleware-dir", "W/middleware", "--out", "W/images.env", *images]]),
            [BOOTSTRAP, "up", "--skip-identity"],
            [BOOTSTRAP, "provision", *ENVIRONMENT],
            ["R/ops/keycloak/apply_env.py", *ENVIRONMENT, "--middleware-dir", "W/middleware", "--state-dir", "W/tf/keycloak"],
            ["R/ops/openbao/apply_env.py", *ENVIRONMENT, "--middleware-dir", "W/middleware", "--state-dir", "W/tf/openbao"],
            *(["R/ops/scripts/render_nacos.py", *ENVIRONMENT, "--group", group, "--output", rendered(group)] for group in GROUPS),
            *([SYNC, *ENVIRONMENT, "--group", group, "--directory", rendered(group), "--publish",
               *(["--previous", "W/published/github-ci/" + group] if previous else [])] for group in GROUPS),
            *([SYNC, *ENVIRONMENT, "--group", group, "--directory", rendered(group)] for group in GROUPS),
            *([*service, "--format", kind, "--out", "W/service-env/" + kind] for kind in ("compose", "k8s")),
            [ENROLL, "--trust-domain", "github-ci", "--addr", "https://192.0.2.10:18200", "--ca-file", "W/data/public/trust-bundle.pem",
             "--agent", *agents, "--agent-root", "W/data/agents", "--agent-owner", "100:1000", *enrolled],
            [BOOTSTRAP, "up"],
            *([] if images is None else [["R/ops/scripts/deploy_services.py", *ENVIRONMENT, "--work-dir", "W"]]),
            *(["R/ops/scripts/first_admin.py", *ENVIRONMENT, "--middleware-dir", "W/middleware", "--username", name,
               "--password-file", f"W/admin/{name}.txt"] for name in admins),
            CHECK,
        ]

    def test_the_whole_run_and_the_run_after_it(self):
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(0, code, output)
        self.assertEqual(self.expected(DEFAULTS), self.commands)
        self.assertIn(str(self.work / "middleware" / "README.adjust.md"), output)
        for name in ("middleware/bootstrap.py", "services/compose.yaml"):
            self.assertTrue((self.work / name).is_file())
        for group in GROUPS:
            published = self.work / "published" / "github-ci" / group / "a.yaml"
            self.assertEqual((group + ": 1\n", 0o600), (published.read_text(), published.stat().st_mode & 0o777))
        # 环境参数文件已经在了：不再补缺省，免得盖掉人改过的值；发布时带上一次的快照。参数可以照样给，也可以只给工作目录。
        for given in (FIRST_TIME, ()):
            self.commands.clear()
            self.assertEqual(0, self.run_command(*given)[0])
            self.assertEqual(self.expected(previous=True, given=("--env", "github-ci", *given[2:])), self.commands)

    def test_with_images_the_services_come_up_as_well(self):
        """给过一次就记住：以后只带工作目录重跑，服务照记着的镜像起，管理员照记着的登录名建。"""
        code, output = self.run_command(*FIRST_TIME, "--images", "latest", "--admin", "alice")
        self.assertEqual(0, code, output)
        self.assertEqual(self.expected(DEFAULTS, images=("--images", "latest"), admins=("alice",)), self.commands)
        file = self.work / "admin" / "alice.txt"
        self.assertEqual(("", 0o600), (file.read_text(), file.stat().st_mode & 0o777))
        file.write_text("# 建好了\n")
        for given, images, admins in (((), (), ("alice",)), (("--admin", "alice"), (), ("alice",)),
                                      (("--upgrade", "--admin", "bob"), ("--upgrade",), ("alice", "bob"))):
            with self.subTest(given=given):
                self.commands.clear()
                self.assertEqual(0, self.run_command(*given)[0])
                self.assertEqual(self.expected(previous=True, given=("--env", "github-ci"), images=images, admins=admins), self.commands)
        self.assertEqual("# 建好了\n", file.read_text())

    def test_a_stop_before_the_images_are_there_forgets_nothing(self):
        """没登录镜像仓库、网断了，就停在查镜像那一步。第一次给的 --images、--admin、--set 那时都已经记下，照说明只带工作目录重跑也接着装。"""
        given = "GITHUB_NACOS_PASSWORD=given-only-once"
        for images in ("latest", str(self.listed(self.root / "own" / "images.env"))):
            for stopped in (IMAGES, "env-file"):
                with self.subTest(images=images, stopped=stopped):
                    shutil.rmtree(self.work, ignore_errors=True)
                    self.commands, self.codes = [], {stopped: 1}
                    self.assertEqual(1, self.run_command(*FIRST_TIME, "--set", given, "--images", images, "--admin", "alice")[0])
                    self.assertIn(given, self.commands[1])
                    self.commands, self.codes = [], {}
                    self.assertEqual(0, self.run_command()[0])
                    self.assertEqual(self.expected(given=("--env", "github-ci"), images=("--images", images), admins=("alice",)), self.commands)
                    self.commands.clear()  # 定下以后照 images.env 来，不再带
                    self.assertEqual(0, self.run_command()[0])
                    self.assertEqual(self.expected(previous=True, given=("--env", "github-ci"), images=(), admins=("alice",)), self.commands)

    def test_a_list_that_cannot_be_used_is_refused_before_the_first_step(self):
        """要到起服务前才看，中间件已经装了一半；照说明只带工作目录重跑，用的又成了别的镜像。"""
        listed = self.listed(self.root / "own.env")
        for given, said in (((self.root / "nowhere",), "-v "), ((listed, "--profiles", "web"), "FLEET_ADMIN_WEB_IMAGE")):
            with self.subTest(said=said):
                code, output = self.run_command(*FIRST_TIME, "--images", *given)
                self.assertEqual((2, []), (code, self.commands))
                self.assertIn(said, output)
                self.assertFalse(self.work.exists())
        self.assertEqual(0, self.run_command(*FIRST_TIME, "--images", listed)[0])
        self.server(MW_PROFILES="web")  # 后来加开了分组，自己的清单里没有它
        self.commands.clear()
        self.assertEqual((2, []), (self.run_command("--images", listed)[0], self.commands))

    def test_a_name_that_was_mistyped_is_not_created_as_well(self):
        """建出来的人管得了整个平台：打错的名字还没建，换一个重跑，就不该连它一起建。"""
        self.codes = {"up": 4}
        self.assertEqual(4, self.run_command(*FIRST_TIME, "--images", "latest", "--admin", "alcie")[0])
        self.commands, self.codes = [], {}
        code, output = self.run_command("--admin", "alice")
        self.assertEqual(0, code, output)
        self.assertEqual(["alice"], [words[words.index("--username") + 1] for words in self.commands if "--username" in words])
        self.assertIn("alcie", output)

    def test_without_images_it_says_what_is_left(self):
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(0, code)
        for word in ("--images latest", "--admin", str(self.work / "services" / "README.md")):
            self.assertIn(word, output)

    def test_a_set_saved_elsewhere_is_imported_before_anything_is_started(self):
        saved = self.listed(self.root / "offline" / "images.env").parent
        self.codes = {OFFLINE: 1}  # 包坏了一个：换好以后只带工作目录重跑，从头再导
        self.assertEqual(1, self.run_command(*FIRST_TIME, "--images", os.path.relpath(saved))[0])
        self.commands, self.codes = [], {}
        self.assertEqual(0, self.run_command()[0])
        imported = [[OFFLINE, "load", "--from", str(saved), "--work-dir", "W"], [BOOTSTRAP, "images", "load", "--from", str(saved / "middleware")]]
        self.assertEqual([*imported, [BOOTSTRAP, "up", "--skip-identity"]], self.commands[3:6])
        shutil.rmtree(self.work)
        self.commands.clear()
        self.assertEqual(0, self.run_command(*FIRST_TIME, "--images", os.path.relpath(saved))[0])
        self.assertEqual(imported, self.commands[3:5])
        self.assertEqual(self.expected(DEFAULTS, images=("--images", str(saved))), [words for words in self.commands if "load" not in words])
        # 已经在这台机器上了，重跑不带它就不再导。自己给的清单也不用导。
        for given in ((), ("--images", saved / "images.env")):
            self.commands.clear()
            self.assertEqual(0, self.run_command(*given)[0])
            self.assertNotIn(OFFLINE, [words[0] for words in self.commands])

    def test_services_are_only_started_by_root_on_a_server_of_their_own(self):
        cluster = ("--kubernetes-auth", "--kubernetes-host", "https://192.0.2.10:6443", "--kubernetes-ca-file", self.root / "ca.crt",
                   "--token-reviewer-jwt-file", self.root / "reviewer.jwt", "--kubernetes-namespace", "fleet")
        for user, given, said in ((1000, ("--images", "latest"), "root"), (0, ("--images", "latest", *cluster), "集群"), (0, ("--admin", "alice"), "--images"),
                                  (0, ("--images", "latest", "--admin", "Alice"), "登录名")):
            with self.subTest(given=given[:3]):
                self.user = user
                code, output = self.run_command(*FIRST_TIME, *given)
                self.assertEqual((2, []), (code, self.commands))
                self.assertIn(said, output)
                self.assertFalse(self.work.exists())
        self.assertEqual(0, self.run_command(*FIRST_TIME, "--images", "latest")[0])
        self.commands, self.user = [], 1000  # 记着镜像清单的，重跑也要用 root
        self.assertEqual((2, []), (self.run_command()[0], self.commands))

    def test_addresses_filled_in_for_people_follow_the_server(self):
        """网关对外的地址、允许的来源，人没给时是安装程序按服务器地址填的：服务器换了地址，它们跟着换。人自己填的不动。"""
        def moved(host, **changes):
            self.server(MW_ADVERTISE_HOST=host, **changes)
            self.commands.clear()
            code, output = self.run_command()
            self.assertEqual(0, code, output)
            return [word for word in self.commands[1][6:] if word != "--set"], output
        self.assertEqual(0, self.run_command(*FIRST_TIME)[0])
        path = self.work / "env" / "github-ci.env"
        settings, output = moved("192.0.2.20")
        self.assertEqual([f"{key}=http://192.0.2.20:7100" for key in ADDRESSES], settings)
        self.assertIn("GITHUB_GATEWAY_PUBLIC_URL", output)
        self.assertEqual([], moved("192.0.2.20")[0])
        # 只有一个是自己填的
        path.write_text(path.read_text().replace("GITHUB_GATEWAY_PUBLIC_URL=http://192.0.2.20:7100", "GITHUB_GATEWAY_PUBLIC_URL=https://gateway.example.test"))
        self.assertEqual(["GITHUB_ADMIN_WEB_ORIGINS=http://192.0.2.30:7100"], moved("192.0.2.30")[0])
        # 开着管理后台时由它给，这里再给就会被拒绝；关掉以后回到网关自己的地址，不会留空。
        self.assertEqual([], moved("192.0.2.40", MW_PROFILES="web")[0])
        self.assertEqual([f"{key}=http://192.0.2.40:7100" for key in ADDRESSES], moved("192.0.2.40")[0])

    def test_an_empty_work_directory_is_made_private(self):
        """挂载点不存在时 Docker 会先建好它，权限是 0755。已经有东西的目录不动：可能是给错了，也可能别人在用。"""
        self.work.mkdir(mode=0o755)
        self.assertEqual(0, self.run_command(*FIRST_TIME)[0])
        self.assertEqual(0o700, self.work.stat().st_mode & 0o777)
        self.work.chmod(0o755)
        self.assertEqual(0, self.run_command()[0])
        self.assertEqual(0o755, self.work.stat().st_mode & 0o777)

    def test_the_first_run_names_every_argument_it_misses(self):
        for given, missing in (((), "--env、--host-type、--advertise-host"), (("--env", "github-ci"), "--host-type、--advertise-host")):
            with self.subTest(missing=missing):
                code, output = self.run_command(*given)
                self.assertEqual((2, []), (code, self.commands))
                self.assertIn(" " + missing + "\n", output)
                self.assertFalse(self.work.exists())

    @unittest.skipIf(os.geteuid() == 0, "root 不受目录权限限制")
    def test_settings_out_of_reach_are_not_mistaken_for_a_first_run(self):
        """用 root 装的，换成普通用户重跑：要说读不了哪个文件，而不是叫人把第一次的参数再给一遍。"""
        self.server()
        (self.work / "middleware").chmod(0o000)
        self.addCleanup((self.work / "middleware").chmod, 0o700)
        code, output = self.run_command()
        self.assertEqual((2, []), (code, self.commands))
        self.assertIn("middleware/.env", output)
        self.assertNotIn("第一次", output)

    def test_a_run_that_broke_off_early_is_finished_without_arguments(self):
        """第一次多半停在起中间件（镜像没拉完）：那时给的设置已经记进环境参数文件，重跑不用再给。"""
        self.codes, given, groups = {"up": 4}, "GITHUB_NACOS_PASSWORD=given-only-once", "vector,graph,monitoring,ai,engine"
        self.assertEqual(4, self.run_command(*FIRST_TIME, "--profiles", groups, "--set", given)[0])
        self.assertEqual([[BOOTSTRAP, "init", *FIRST_TIME, "--data-root", "W/data", "--profiles", groups],
                          [BOOTSTRAP, "env-file", "--env", "github-ci", "--out", "W/env/github-ci.env",
                           *(part for item in (*DEFAULTS, given) for part in ("--set", item))]], self.commands[:2])
        self.commands, self.codes = [], {}
        self.assertEqual(0, self.run_command()[0])
        agents = ("openbao", "prometheus", "rag-engine")  # 记下的分组里有监控与引擎，它们要的代理也登记
        self.assertEqual(self.expected(given=("--env", "github-ci"), agents=agents), self.commands)
        # 停得更早，环境参数文件还没有：网关地址按记下的对外地址补。
        (self.work / "env" / "github-ci.env").unlink()
        self.commands.clear()
        self.assertEqual(0, self.run_command()[0])
        self.assertEqual(self.expected(DEFAULTS, given=("--env", "github-ci"), previous=True, agents=agents), self.commands)

    def test_a_group_opened_later_gets_its_agent_on_the_next_run(self):
        self.assertEqual(0, self.run_command(*FIRST_TIME)[0])
        for groups, agent in (("monitoring", "prometheus"), ("vector,graph,ai,engine", "rag-engine")):
            with self.subTest(groups=groups):
                self.server(MW_PROFILES=groups)
                self.commands.clear()
                self.assertEqual(0, self.run_command()[0])
                self.assertEqual(self.expected(given=("--env", "github-ci"), previous=True, agents=("openbao", agent)), self.commands)

    def test_what_the_operator_gives_wins_over_the_first_time_defaults(self):
        given = ["GITHUB_GATEWAY_PUBLIC_URL=https://gateway.example.test", "GITHUB_REDIS_DATABASE=3"]
        arguments = [*FIRST_TIME, *(part for item in given for part in ("--set", item))]
        self.assertEqual(0, self.run_command(*arguments)[0])
        self.assertEqual(self.expected(["GITHUB_ADMIN_WEB_ORIGINS=https://gateway.example.test",
                                        "GITHUB_FLEET_HTTP_ANONYMOUS_PROBES=true", *given]), self.commands)
        self.commands.clear()
        self.assertEqual(0, self.run_command(*arguments)[0])
        self.assertEqual(self.expected(given, previous=True), self.commands)

    def test_the_admin_web_gives_the_addresses_people_open(self):
        """开了分组 web，网关对外的地址与管理台的来源由它给，--set 会被拒：第一次装时就不能再替人补这两项。"""
        self.assertEqual(0, self.run_command(*FIRST_TIME, "--profiles", "web")[0])
        self.assertEqual([BOOTSTRAP, "env-file", "--env", "github-ci", "--out", "W/env/github-ci.env", "--set", PROBES], self.commands[1])

    def test_the_address_filled_in_is_spelt_the_way_browsers_send_it(self):
        """浏览器把主机名一律变成小写，Keycloak 逐字比对回调地址。"""
        self.server(MW_ADVERTISE_HOST="DiskStation")
        self.assertEqual(0, self.run_command()[0])
        self.assertLessEqual({"GITHUB_GATEWAY_PUBLIC_URL=http://diskstation:7100", "GITHUB_ADMIN_WEB_ORIGINS=http://diskstation:7100"},
                             set(self.commands[1]))

    def test_a_public_name_has_to_be_reachable_from_here(self):
        """Terraform 按公开域名连 Keycloak。解析不到，要走到配置 Keycloak 那一步才失败，前面已经装了一半。"""
        given = (*FIRST_TIME, "--public-host", "fleet.example.test")
        with mock.patch.object(socket, "getaddrinfo", side_effect=socket.gaierror):
            code, output = self.run_command(*given)
            self.assertEqual((3, []), (code, self.commands))
            for word in ("fleet.example.test", "/etc/hosts"):
                self.assertIn(word, output)
            self.assertFalse(self.work.exists())
            self.assertEqual((2, []), (self.run_command(*FIRST_TIME, "--public-host", "Fleet.example.test")[0], self.commands))
        with mock.patch.object(socket, "getaddrinfo", return_value=[]):
            self.assertEqual(0, self.run_command(*given)[0])
        self.assertEqual(self.expected(DEFAULTS, given=given), self.commands)
        # 重跑时不带参数，按记下的核对。
        self.server(MW_PUBLIC_HOST="fleet.example.test")
        self.commands.clear()
        with mock.patch.object(socket, "getaddrinfo", side_effect=socket.gaierror):
            self.assertEqual((3, []), (self.run_command()[0], self.commands))

    def test_the_installer_points_the_public_name_at_this_machine(self):
        """安装镜像里的 hosts 文件是那个容器自己的，写进去不动服务器。写在最前面：服务器上那份也许把它指到了别处。端口只开在一个地址上的，
        指到那个地址。"""
        hosts = self.root / "hosts"
        for bound, address in (("0.0.0.0", "127.0.0.1"), ("", "127.0.0.1"), ("192.0.2.10", "192.0.2.10")):
            self.server(MW_PUBLIC_HOST="fleet.example.test", MW_PUBLIC_HOST_ADDRESS=bound, MW_BIND_ADDRESS=bound)
            hosts.write_text("198.51.100.7 fleet.example.test")
            with self.subTest(bound=bound), mock.patch.dict(os.environ, {"FLEET_HOSTS_FILE": str(hosts)}):
                self.assertEqual(0, self.run_command()[0])
                self.assertEqual(f"{address} fleet.example.test\n198.51.100.7 fleet.example.test", hosts.read_text())

    def test_a_failure_stops_there_and_names_the_step(self):
        self.codes = {"up": 4}
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(4, code)
        self.assertIn("起中间件：失败，停在这一步（bootstrap.py 退出码 4）", output)
        self.assertEqual(["init", "env-file", "up"], [words[1] for words in self.commands])
        self.codes = {"up": -9}  # 被信号结束
        self.assertEqual(1, self.run_command(*FIRST_TIME)[0])

    def test_a_failed_publication_points_to_its_log_and_leaves_no_snapshot(self):
        self.codes = {SYNC: 1}
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(1, code)
        self.assertIn(str(self.work / "env" / "last-nacos-sync.log"), output)
        self.assertEqual(SYNC, self.commands[-1][0])
        self.assertFalse((self.work / "published").exists())

    def test_without_root_the_identities_are_left_to_the_operator(self):
        """凭据归容器里的用户，写成别人的属主要 root。没登记也要说清后果；以前登记过的代理照样带起来。"""
        self.user = 1000
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(0, code, output)
        self.assertEqual([*self.expected(DEFAULTS)[:-3], CHECK], self.commands)
        for word in ("root", "enroll_service.py", "每周"):
            self.assertIn(word, output)
        (self.work / "data" / "agents" / "openbao").mkdir(parents=True)
        self.commands.clear()
        code, output = self.run_command()
        self.assertEqual(0, code)
        self.assertEqual([[BOOTSTRAP, "up"], CHECK], self.commands[-2:])
        self.assertNotIn(ENROLL, [words[0] for words in self.commands])
        self.assertNotIn("每周", output)

    def test_without_root_a_prometheus_that_does_not_run_is_named(self):
        """监控开着、它的代理没登记：别的容器都健康，看不出指标没有人抓。"""
        self.user = 1000
        for enrolled, said in ((None, True), ("openbao", True), ("prometheus", False)):
            if enrolled:
                (self.work / "data" / "agents" / enrolled).mkdir(parents=True)
            code, output = self.run_command(*FIRST_TIME, "--profiles", "monitoring")
            with self.subTest(enrolled=enrolled):
                self.assertEqual(0, code, output)
                self.assertEqual(said, "Prometheus 没有起" in output)

    def test_the_management_token_comes_from_the_file_when_it_is_there(self):
        """初始化产出已经挪走时不给文件，登记脚本改用环境变量 BAO_TOKEN。"""
        token = self.work / "data" / "openbao" / "operator" / "root-token"
        token.parent.mkdir(parents=True)
        token.write_text("only-for-this-test\n")
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(0, code)
        self.assertNotIn("only-for-this-test", output)
        enroll, = [words for words in self.commands if words[0] == ENROLL]
        self.assertEqual("W/data/openbao/operator/root-token", enroll[enroll.index("--token-file") + 1])

    def test_cluster_arguments_come_together_and_reach_only_openbao(self):
        cluster = ["--kubernetes-host", "https://192.0.2.10:6443", "--kubernetes-ca-file", str(self.root / "ca.crt"),
                   "--token-reviewer-jwt-file", str(self.root / "reviewer.jwt"), "--kubernetes-namespace", "fleet"]
        self.assertEqual(2, self.run_command(*FIRST_TIME, "--kubernetes-auth")[0])
        self.assertEqual(2, self.run_command(*FIRST_TIME, *cluster)[0])
        self.assertEqual([], self.commands)
        relative = [os.path.relpath(word) if word.startswith("/") else word for word in cluster]
        self.assertEqual(0, self.run_command(*FIRST_TIME, "--kubernetes-auth", *relative)[0])
        carried, = [words for words in self.commands if "--kubernetes-auth" in words]
        self.assertEqual("R/ops/openbao/apply_env.py", carried[0])
        self.assertEqual(["--kubernetes-auth", *cluster], carried[-9:])
        # 服务在集群里凭 ServiceAccount 取证，服务器上不留它们的凭据；证书代理照样登记。
        self.assertEqual(self.expected(enrolled=())[-3:], self.commands[-3:])

    def test_a_rerun_that_would_switch_the_cluster_login_off_has_to_say_so(self):
        """只带 --work-dir 重跑，不能把集群里全部服务的登录方式悄悄删掉。"""
        self.server()
        state = self.work / "tf" / "openbao" / "terraform.tfstate"
        state.parent.mkdir(parents=True)
        state.write_text(json.dumps({"resources": [{"type": "vault_auth_backend", "name": "kubernetes", "instances": [{}]}]}))
        code, output = self.run_command()
        self.assertEqual((2, []), (code, self.commands))
        self.assertIn(" --kubernetes-auth", output)
        self.assertIn(" --no-kubernetes-auth", output)
        self.assertEqual(0, self.run_command("--no-kubernetes-auth")[0])
        carried, = [words for words in self.commands if words[0] == "R/ops/openbao/apply_env.py"]
        self.assertEqual("--no-kubernetes-auth", carried[-1])

    def test_a_template_retired_by_a_newer_version_does_not_block_the_rerun(self):
        """上一版渲染过、这一版没有的那份要先拿掉：render_nacos.py 见到不认识的文件就停。"""
        self.assertEqual(0, self.run_command(*FIRST_TIME)[0])
        retired = self.work / "rendered" / "github-ci" / GROUPS[0] / "retired.yaml"
        retired.write_text("retired: 1\n")
        seen, run = [], self.fake_run
        with mock.patch.object(subprocess, "run", lambda command, **options: seen.append(retired.exists()) or run(command, **options)):
            self.assertEqual(0, self.run_command()[0])
        rendering = [words[0].endswith("render_nacos.py") for words in self.commands[-len(seen):]].index(True)
        self.assertEqual((True, False), (seen[0], seen[rendering]))

    def test_an_interrupt_is_reported_with_the_step_it_stopped_at(self):
        with mock.patch.object(fresh_environment, "run", side_effect=KeyboardInterrupt):
            code, output = self.run_command(*FIRST_TIME)
        self.assertEqual(130, code)
        self.assertIn("生成服务器参数文件", output)
        self.assertIn("--work-dir", output)

    def test_problems_that_show_beforehand_stop_it_before_the_first_step(self):
        (self.root / ".git").mkdir()
        code, output = self.run_command(*FIRST_TIME)
        self.assertEqual((2, []), (code, self.commands))
        self.assertIn("Git", output)
        (self.root / ".git").rmdir()
        self.assertEqual(2, self.run_command(*FIRST_TIME, "--env", "Github_CI")[0])
        with mock.patch.dict(os.environ, {"FLEET_TERRAFORM": "/opt/terraform"}), \
                mock.patch.object(fresh_environment.shutil, "which", lambda tool: None if tool.startswith("/opt") else tool):
            code, output = self.run_command(*FIRST_TIME)
        self.assertEqual((3, []), (code, self.commands))
        self.assertIn("/opt/terraform", output)
        self.assertFalse(self.work.exists())


# terraform 的替身：正在建资源时收到 Ctrl-C，做完手上的、再写好状态才退出。
SLOW_TERRAFORM = """
import signal
import sys
import time
from pathlib import Path

home = Path(__file__).resolve().parent


def finish(*_):
    time.sleep(1)
    print('{"type": "log"}', flush=True)
    (home / "saved").touch()
    raise SystemExit(1)


if sys.argv[2] == "apply":
    signal.signal(signal.SIGINT, finish)
    (home / "applying").touch()
    while True:
        signal.pause()
"""


class InterruptTests(unittest.TestCase):
    def test_terraform_finishes_what_it_is_doing_before_anything_exits(self):
        """Ctrl-C 发给前台的全部进程。上面的抢先退出，terraform 就被一起带走，建好却没记进状态的资源下次成了“已经存在”。"""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        home = Path(temporary.name).resolve()
        terraform = home / "terraform"
        terraform.write_text(f"#!{sys.executable}\n{SLOW_TERRAFORM}")
        terraform.chmod(0o700)
        middle, top = home / "middle.py", home / "top.py"
        middle.write_text(f"""
import os, sys
sys.path.insert(0, {str(OPS / "scripts")!r})
from terraform_env import run_terraform
raise SystemExit(run_terraform("测试", {str(home)!r}, {str(home / "state")!r}, {str(terraform)!r}, dict(os.environ), False))
""")
        top.write_text(f"""
import sys
sys.path.insert(0, {str(OPS / "scripts")!r})
import fresh_environment
fresh_environment.run([sys.executable, {str(middle)!r}])
print("接着做下一步")
""")
        process = subprocess.Popen([sys.executable, str(top)], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, start_new_session=True)
        deadline = time.monotonic() + 30
        while not (home / "applying").exists():
            self.assertLess(time.monotonic(), deadline)
            self.assertIsNone(process.poll())
            time.sleep(0.05)
        os.killpg(process.pid, signal.SIGINT)
        output, _ = process.communicate(timeout=30)
        self.assertTrue((home / "saved").exists())
        self.assertNotEqual(0, process.returncode)
        self.assertNotIn("接着做下一步", output)


class CopyTests(unittest.TestCase):
    def copied(self, name, files):
        """仓库里的目录是 files（路径与权限），连拷两遍；副本里原来就有一份 .env。返回副本里每条路径与权限。"""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        source, self.copy = Path(temporary.name) / "compose", Path(temporary.name) / "work" / name
        for path, mode in files.items():
            (source / name / path).parent.mkdir(parents=True, exist_ok=True)
            (source / name / path).write_text("来自检出")
            (source / name / path).chmod(mode)
        self.copy.mkdir(parents=True)
        (self.copy / ".env").write_text("这台机器自己的")
        with mock.patch.object(fresh_environment, "COMPOSE", source):
            fresh_environment.copy_deployment(name, self.copy)
            fresh_environment.copy_deployment(name, self.copy)
        self.assertEqual("这台机器自己的", (self.copy / ".env").read_text())
        return {path.relative_to(self.copy).as_posix(): path.stat().st_mode & 0o777 for path in self.copy.rglob("*") if path.is_file()}

    def test_the_copies_have_everything_but_what_a_deployment_generates(self):
        for name, kept, generated in (
                ("middleware", ["bootstrap.py", "compose.yaml", "init/nacos/init.sh", "init/images/note.txt"],
                 [".env", "env/x.env", "images/a.tar", "compose.images.yaml", "last-up-failure.log", "__pycache__/a.pyc",
                  "init/__pycache__/b.pyc"]),
                ("services", ["compose.yaml", "README.md"], [".env", "compose.override.yaml", "service-env/user.env", "identity/x/bundle.pem"])):
            with self.subTest(name=name):
                self.assertEqual(sorted(kept + [".env"]), sorted(self.copied(name, dict.fromkeys(kept + generated, 0o644))))

    def test_containers_can_read_the_scripts_even_under_a_strict_umask(self):
        modes = self.copied("middleware", {"init/nacos/init.sh": 0o600, "init/nacos/run.sh": 0o700, "bootstrap.py": 0o600})
        self.assertEqual({"init/nacos/init.sh": 0o644, "init/nacos/run.sh": 0o755, "bootstrap.py": 0o600},
                         {path: mode for path, mode in modes.items() if path != ".env"})
        for directory in ("init", "init/nacos"):
            self.assertEqual(0o755, (self.copy / directory).stat().st_mode & 0o777)

    def test_generated_files_are_ignored_by_git_too(self):
        for name, generated in fresh_environment.GENERATED.items():
            with self.subTest(name=name):
                ignored = {line.rstrip("/") for line in (OPS / "compose" / name / ".gitignore").read_text().split()}
                self.assertLessEqual(set(generated), ignored)


if __name__ == "__main__":
    unittest.main()
