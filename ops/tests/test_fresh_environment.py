"""从零搭环境的编排：依次调哪些命令、带什么参数、失败停在哪一步。子命令一律换成假的，不需要 Docker 与 terraform。"""
import contextlib
import io
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / "scripts"))
import fresh_environment
from nacos_groups import GROUPS

BOOTSTRAP, ENVIRONMENT = "W/middleware/bootstrap.py", ["--env", "github-ci", "--env-file", "W/env/github-ci.env"]
SYNC = "R/ops/scripts/sync_nacos.py"


def rendered(group):
    return "W/rendered/github-ci/" + group


class FreshEnvironmentTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.work, self.source = self.root / "fleet", self.root / "source"
        self.source.mkdir()
        (self.source / "bootstrap.py").write_text("# 假的\n")
        self.commands, self.codes = [], {}
        for target, name, value in ((fresh_environment, "MIDDLEWARE", self.source), (subprocess, "run", self.fake_run),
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
        if words[1] == "env-file":
            path = Path(command[command.index("--out") + 1])
            path.parent.mkdir(exist_ok=True)
            path.write_text("GITHUB_A=1\n")
        if words[0].endswith("render_nacos.py"):
            output = Path(command[command.index("--output") + 1])
            output.mkdir(parents=True, exist_ok=True)
            (output / "a.yaml").write_text(output.name + ": 1\n")
        return subprocess.CompletedProcess(command, next((code for word, code in self.codes.items() if word in words), 0))

    def run_command(self, *arguments):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = fresh_environment.main(["--env", "github-ci", "--host-type", "linux", "--advertise-host", "192.0.2.10",
                                           "--work-dir", str(self.work), *map(str, arguments)])
        return code, out.getvalue() + error.getvalue()

    def expected(self, settings=(), previous=False):
        """整条从头到尾的命令。"""
        settings = [part for item in settings for part in ("--set", item)]
        service = ["R/ops/scripts/provision_env.py", "service-env", *ENVIRONMENT, "--profile", "test", "--trust-bundle",
                   "W/data/public/trust-bundle.pem", "--extra-ca", "W/data/public/bootstrap-ca.pem"]
        return [
            [BOOTSTRAP, "init", "--host-type", "linux", "--advertise-host", "192.0.2.10", "--env", "github-ci", "--data-root", "W/data"],
            [BOOTSTRAP, "up"],
            [BOOTSTRAP, "env-file", "--env", "github-ci", "--out", "W/env/github-ci.env", *settings],
            [BOOTSTRAP, "provision", *ENVIRONMENT],
            ["R/ops/keycloak/apply_env.py", *ENVIRONMENT, "--middleware-dir", "W/middleware", "--state-dir", "W/tf/keycloak"],
            ["R/ops/openbao/apply_env.py", *ENVIRONMENT, "--middleware-dir", "W/middleware", "--state-dir", "W/tf/openbao"],
            *(["R/ops/scripts/render_nacos.py", *ENVIRONMENT, "--group", group, "--output", rendered(group)] for group in GROUPS),
            *([SYNC, *ENVIRONMENT, "--group", group, "--directory", rendered(group), "--publish",
               *(["--previous", "W/published/github-ci/" + group] if previous else [])] for group in GROUPS),
            *([SYNC, *ENVIRONMENT, "--group", group, "--directory", rendered(group)] for group in GROUPS),
            *([*service, "--format", kind, "--out", "W/service-env/" + kind] for kind in ("compose", "k8s")),
        ]

    def test_the_whole_run_and_the_run_after_it(self):
        code, output = self.run_command()
        self.assertEqual(0, code, output)
        self.assertEqual(self.expected(["GITHUB_GATEWAY_PUBLIC_URL=http://192.0.2.10:7100",
                                        "GITHUB_ADMIN_WEB_ORIGINS=http://192.0.2.10:7100",
                                        "GITHUB_FLEET_HTTP_ANONYMOUS_PROBES=true"]), self.commands)
        self.assertTrue((self.work / "middleware" / "bootstrap.py").is_file())
        for group in GROUPS:
            published = self.work / "published" / "github-ci" / group / "a.yaml"
            self.assertEqual((group + ": 1\n", 0o600), (published.read_text(), published.stat().st_mode & 0o777))
        self.commands.clear()
        # 环境参数文件已经在了：不再补缺省，免得盖掉人改过的值；发布时带上一次的快照。
        self.assertEqual(0, self.run_command()[0])
        self.assertEqual(self.expected(previous=True), self.commands)

    def test_what_the_operator_gives_wins_over_the_first_time_defaults(self):
        given = ["GITHUB_GATEWAY_PUBLIC_URL=https://gateway.example.test", "GITHUB_REDIS_DATABASE=3"]
        arguments = [part for item in given for part in ("--set", item)]
        self.assertEqual(0, self.run_command(*arguments)[0])
        self.assertEqual(self.expected(["GITHUB_ADMIN_WEB_ORIGINS=https://gateway.example.test",
                                        "GITHUB_FLEET_HTTP_ANONYMOUS_PROBES=true", *given]), self.commands)
        self.commands.clear()
        self.assertEqual(0, self.run_command(*arguments)[0])
        self.assertEqual(self.expected(given, previous=True), self.commands)

    def test_a_failure_stops_there_and_names_the_step(self):
        self.codes = {"up": 4}
        code, output = self.run_command()
        self.assertEqual(4, code)
        self.assertIn("起中间件：失败，停在这一步（bootstrap.py 退出码 4）", output)
        self.assertEqual(["init", "up"], [words[1] for words in self.commands])
        self.codes = {"up": -9}  # 被信号结束
        self.assertEqual(1, self.run_command()[0])

    def test_a_failed_publication_points_to_its_log_and_leaves_no_snapshot(self):
        self.codes = {SYNC: 1}
        code, output = self.run_command()
        self.assertEqual(1, code)
        self.assertIn(str(self.work / "env" / "last-nacos-sync.log"), output)
        self.assertEqual(SYNC, self.commands[-1][0])
        self.assertFalse((self.work / "published").exists())

    def test_cluster_arguments_come_together_and_reach_only_openbao(self):
        cluster = ["--kubernetes-host", "https://192.0.2.10:6443", "--kubernetes-ca-file", str(self.root / "ca.crt"),
                   "--token-reviewer-jwt-file", str(self.root / "reviewer.jwt"), "--kubernetes-namespace", "fleet"]
        self.assertEqual(2, self.run_command("--kubernetes-auth")[0])
        self.assertEqual(2, self.run_command(*cluster)[0])
        self.assertEqual([], self.commands)
        relative = [os.path.relpath(word) if word.startswith("/") else word for word in cluster]
        self.assertEqual(0, self.run_command("--kubernetes-auth", *relative)[0])
        carried, = [words for words in self.commands if "--kubernetes-auth" in words]
        self.assertEqual("R/ops/openbao/apply_env.py", carried[0])
        self.assertEqual(["--kubernetes-auth", *cluster], carried[-9:])

    def test_problems_that_show_beforehand_stop_it_before_the_first_step(self):
        (self.root / ".git").mkdir()
        code, output = self.run_command()
        self.assertEqual((2, []), (code, self.commands))
        self.assertIn("Git", output)
        (self.root / ".git").rmdir()
        self.assertEqual(2, self.run_command("--env", "Github_CI")[0])
        with mock.patch.dict(os.environ, {"FLEET_TERRAFORM": "/opt/terraform"}), \
                mock.patch.object(fresh_environment.shutil, "which", lambda tool: None if tool.startswith("/opt") else tool):
            code, output = self.run_command()
        self.assertEqual((3, []), (code, self.commands))
        self.assertIn("/opt/terraform", output)
        self.assertFalse(self.work.exists())


class CopyTests(unittest.TestCase):
    def test_the_copy_has_everything_but_what_a_deployment_generates(self):
        with tempfile.TemporaryDirectory() as temporary:
            source, destination = Path(temporary) / "source", Path(temporary) / "work" / "middleware"
            kept = ["bootstrap.py", "compose.yaml", "init/nacos/init.sh", "init/images/note.txt"]
            for name in kept + [".env", "env/x.env", "images/a.tar", "compose.images.yaml", "last-up-failure.log",
                                "__pycache__/a.pyc", "init/__pycache__/b.pyc"]:
                (source / name).parent.mkdir(parents=True, exist_ok=True)
                (source / name).write_text("来自检出")
            destination.mkdir(parents=True)
            (destination / ".env").write_text("这台机器自己的")
            with mock.patch.object(fresh_environment, "MIDDLEWARE", source):
                fresh_environment.copy_middleware(destination)
                fresh_environment.copy_middleware(destination)
            self.assertEqual(sorted(kept + [".env"]), sorted(
                file.relative_to(destination).as_posix() for file in destination.rglob("*") if file.is_file()))
            self.assertEqual("这台机器自己的", (destination / ".env").read_text())

    def test_containers_can_read_the_scripts_even_under_a_strict_umask(self):
        with tempfile.TemporaryDirectory() as temporary:
            source, destination = Path(temporary) / "source", Path(temporary) / "work" / "middleware"
            (source / "init" / "nacos").mkdir(parents=True)
            for name, mode in (("init/nacos/init.sh", 0o600), ("init/nacos/run.sh", 0o700), ("bootstrap.py", 0o600),
                               ("init/nacos", 0o700), ("init", 0o700)):
                if not (source / name).is_dir():
                    (source / name).write_text("来自检出")
                (source / name).chmod(mode)
            with mock.patch.object(fresh_environment, "MIDDLEWARE", source):
                fresh_environment.copy_middleware(destination)
                fresh_environment.copy_middleware(destination)
            self.assertEqual({"init": 0o755, "init/nacos": 0o755, "init/nacos/init.sh": 0o644, "init/nacos/run.sh": 0o755,
                              "bootstrap.py": 0o600},
                             {path.relative_to(destination).as_posix(): path.stat().st_mode & 0o777
                              for path in destination.rglob("*")})

    def test_generated_files_are_ignored_by_git_too(self):
        ignored = {line.rstrip("/") for line in (OPS / "compose" / "middleware" / ".gitignore").read_text().split()}
        self.assertLessEqual(set(fresh_environment.GENERATED), ignored)


if __name__ == "__main__":
    unittest.main()
