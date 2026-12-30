"""sync_nacos.py 的两个子进程：类路径从自己的检出里解析，私有值只给真正连 Nacos 的那一个。

真的用子进程跑脚本的副本，只把 gradlew 与 java 换成假的；不需要 Java、网络和 Nacos，旁边也没有别的仓库。"""
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest

REPOSITORY = Path(__file__).resolve().parents[2]
PASSWORD = "only-for-this-test"
# 记下自己收到的参数、所在目录与口令，再照准备好的内容应答。
FAKE = """\
import json, os, sys
root, name = sys.argv[1:3]
with open(root + "/calls", "a") as calls:
    calls.write(json.dumps([name, sys.argv[3:], os.getcwd(), os.environ.get("GITHUB_NACOS_ADMIN_PASSWORD", "")]) + "\\n")
with open(root + "/" + name + ".json") as file:
    out, error, code = json.load(file)
sys.stdout.write(out)
sys.stderr.write(error)
raise SystemExit(code)
"""


class SyncNacosTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.utils = self.root / "utils"
        shutil.copytree(REPOSITORY / "ops" / "scripts", self.utils / "ops" / "scripts",
                        ignore=shutil.ignore_patterns("__pycache__"))
        (self.root / "fake.py").write_text(FAKE)
        # gradlew 不给可执行位：有的检出方式会丢掉它，脚本不该依赖。
        for name, path, mode in (("gradlew", self.utils / "gradlew", 0o644), ("java", self.root / "bin" / "java", 0o755)):
            path.parent.mkdir(exist_ok=True)
            words = (sys.executable, str(self.root / "fake.py"), str(self.root), name)
            path.write_text("#!/bin/sh\nexec " + " ".join(map(shlex.quote, words)) + ' "$@"\n')
            path.chmod(mode)
        self.answer("gradlew", "NACOS_CLASSPATH=/sdk/a.jar:/sdk/b.jar\n")
        self.answer("java", "verified a.yaml\n")
        self.private = self.root / "env" / "github-ci.env"
        self.private.parent.mkdir(mode=0o700)
        self.private.write_text(f"GITHUB_NACOS_NAMESPACE=github-ci\nGITHUB_NACOS_ADMIN_PASSWORD={PASSWORD}\n")
        self.private.chmod(0o600)
        self.rendered = self.root / "rendered" / "DEFAULT_GROUP"
        self.rendered.mkdir(parents=True)
        (self.rendered / "a.yaml").write_text("# dataId：a.yaml | group：DEFAULT_GROUP | namespace：github-ci\nkey: 1\n")

    def answer(self, name, out="", error="", code=0):
        (self.root / (name + ".json")).write_text(json.dumps([out, error, code]))

    def sync(self, *arguments, **variables):
        """跑一遍，返回退出码、输出与依次被调起的假命令；口令在哪种情况下都不该出现在输出里。"""
        calls = self.root / "calls"
        calls.write_text("")
        environment = {key: value for key, value in os.environ.items() if not key.startswith(("GITHUB_", "FLEET_"))}
        environment.update(variables, PATH=str(self.root / "bin") + os.pathsep + environment.get("PATH", os.defpath))
        result = subprocess.run(
            [sys.executable, str(self.utils / "ops" / "scripts" / "sync_nacos.py"), "--env", "github-ci",
             "--env-file", str(self.private), "--directory", str(self.rendered), *arguments],
            env=environment, capture_output=True, text=True)
        output = result.stdout + result.stderr
        self.assertNotIn(PASSWORD, output)
        return result.returncode, output, [json.loads(line) for line in calls.read_text().splitlines()]

    def log(self):
        file = self.private.parent / "last-nacos-sync.log"
        self.assertEqual(0o600, file.stat().st_mode & 0o777)
        return file.read_text()

    def test_only_the_process_that_talks_to_nacos_gets_the_private_values(self):
        code, output, calls = self.sync("--publish", "--previous", str(self.root / "published"))
        self.assertEqual(0, code, output)
        self.assertEqual([
            ["gradlew", ["-q", "-p", "ops/tools/nacos-sync", "printNacosClasspath", "--no-daemon"], str(self.utils), ""],
            ["java", ["--class-path", "/sdk/a.jar:/sdk/b.jar", str(self.utils / "ops/scripts/GithubNacosConfigSync.java"),
                      str(self.rendered), "--namespace", "github-ci", "--publish", "--previous", str(self.root / "published")],
             os.getcwd(), PASSWORD],
        ], calls)
        self.assertIn("github-ci/DEFAULT_GROUP: 1 个 dataId 已逐一读回核对", output)
        self.assertEqual("verified a.yaml\n", self.log())

    def test_nothing_connects_to_nacos_without_a_class_path(self):
        for out, error, status in (("", "Could not resolve nacos-client\n", 1), ("BUILD SUCCESSFUL\n", "", 0)):
            with self.subTest(status=status):
                self.answer("gradlew", out, error, status)
                code, output, calls = self.sync("--publish")
                self.assertEqual((1, ["gradlew"]), (code, [call[0] for call in calls]))
                self.assertIn("没有连接 Nacos", output)
                # Gradle 说了什么只留在私有日志里。
                self.assertNotIn((out + error).strip(), output)
                self.assertEqual(out + error, self.log())

    def test_a_prepared_class_path_makes_gradle_unnecessary(self):
        """安装镜像里已经放好 SDK：断网也能发布。目录后面跟 /* 是 java 自己认的写法，原样交给它。"""
        sdk = self.root / "sdk"
        sdk.mkdir()
        (sdk / "a.jar").write_bytes(b"")
        for prepared in (f"{sdk}/*", f"{sdk}/a.jar", f"{self.root}/conf{os.pathsep}{sdk}/a.jar"):
            with self.subTest(prepared=prepared.replace(str(self.root), "")):
                code, output, calls = self.sync("--publish", FLEET_NACOS_CLASSPATH=prepared)
                self.assertEqual(0, code, output)
                self.assertEqual([["java", ["--class-path", prepared]]], [[name, words[:2]] for name, words, _, _ in calls])

    def test_a_prepared_class_path_without_a_jar_is_not_taken(self):
        """指错了地方不能退回去联网解析：断网的机器上只会等到超时，看不出是这个变量写错。"""
        (self.root / "empty").mkdir()
        for prepared in (f"{self.root}/empty/*", f"{self.root}/missing/a.jar", f"{self.root}/empty"):
            with self.subTest(prepared=prepared.replace(str(self.root), "")):
                code, output, calls = self.sync("--publish", FLEET_NACOS_CLASSPATH=prepared)
                self.assertEqual((1, []), (code, calls))
                self.assertIn("FLEET_NACOS_CLASSPATH", output)
                self.assertIn("没有连接 Nacos", output)

    def test_the_exit_code_of_the_sdk_process_is_passed_on(self):
        self.answer("java", "verified a.yaml\n", "conflict b.yaml\n", 3)
        code, output, _ = self.sync("--publish")
        self.assertEqual(3, code)
        self.assertIn("未完成", output)
        self.assertNotIn("conflict", output)
        self.assertEqual("verified a.yaml\nconflict b.yaml\n", self.log())


class SdkVersionTests(unittest.TestCase):
    def test_the_tool_uses_the_client_version_of_the_services(self):
        tool = (REPOSITORY / "ops" / "tools" / "nacos-sync" / "build.gradle").read_text()
        library = (REPOSITORY / "build.gradle").read_text()
        self.assertEqual(re.findall(r"nacosClientVersion = '([^']+)'", library),
                         re.findall(r"'com\.alibaba\.nacos:nacos-client:([^']+)'", tool))


if __name__ == "__main__":
    unittest.main()
