"""中间件主机的命令行：参数文件、起停与健康判断、置备、离线镜像。docker 换成假的命令，不需要真的 Docker。"""
import base64
import contextlib
import hashlib
import io
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
import warnings
from pathlib import Path
from unittest import mock

MIDDLEWARE = Path(__file__).resolve().parents[1] / "compose" / "middleware"
sys.path.insert(0, str(MIDDLEWARE))
import bootstrap
import fleet_provision as provision
from lock_images import PLACEHOLDER, compose_images

EXAMPLE = """\
# 服务器参数样例。

# 只作记录。
MW_HOST_TYPE=linux
MW_PROJECT=fleet-test
MW_DOCKER=docker
# 数据根目录。
MW_DATA_ROOT=/srv/fleet
# 服务访问这台机器用的地址。
MW_ADVERTISE_HOST=
MW_HOME_ENV=
MW_PROFILES=
MW_START_TIMEOUT_SECONDS=600

MW_POSTGRES_PORT=5432
MW_REDIS_PORT=6379
MW_NACOS_PORT=8848
MW_NACOS_GRPC_PORT=9848
MW_ROCKETMQ_NAMESRV_PORT=9876
MW_SEATA_PORT=7091
MW_KEYCLOAK_PORT=8443
MW_OPENBAO_PORT=8200
MW_QDRANT_PORT=6333

# PostgreSQL 超级用户口令。
MW_POSTGRES_SUPERUSER_PASSWORD=  # generate:password
MW_REDIS_PASSWORD=  # Redis 口令 generate:password
# Nacos 令牌密钥。
# generate:base64-32
MW_NACOS_AUTH_TOKEN=
MW_NACOS_IDENTITY_KEY= # generate:hex-32
MW_NACOS_ADMIN_PASSWORD= # generate:password
# 换成自己构建的镜像时填。
MW_KEYCLOAK_IMAGE=
"""
GENERATED = ("MW_POSTGRES_SUPERUSER_PASSWORD", "MW_REDIS_PASSWORD", "MW_NACOS_AUTH_TOKEN", "MW_NACOS_IDENTITY_KEY",
             "MW_NACOS_ADMIN_PASSWORD")
SECRET = re.compile(r"(?:PASSWORD|SECRET|TOKEN|SECRET_KEY|SIGNING_KEY|IDENTITY_KEY|IDENTITY_VALUE)$")


def digest(text):
    return "sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest()


POSTGRES, KEYCLOAK = "postgres:18.7", "quay.io/keycloak/keycloak:26.8.2"
INDEX = {name: digest("index of " + name) for name in (POSTGRES, KEYCLOAK)}
CONFIG = {name: digest("config of " + name) for name in (POSTGRES, KEYCLOAK)}
LOCK = {name: {"index": INDEX[name],
               "platforms": {"linux/amd64": {"manifest": digest("manifest of " + name), "config": CONFIG[name]}}}
        for name in (POSTGRES, KEYCLOAK)}
COMPOSE = f"""\
services:
  tls-init:
    image: {POSTGRES}@{INDEX[POSTGRES]}
    restart: "no"
  postgres:
    image: {POSTGRES}@{INDEX[POSTGRES]}
  keycloak:
    image: ${{MW_KEYCLOAK_IMAGE:-{KEYCLOAK}@{INDEX[KEYCLOAK]}}}
"""

# 按 state.json 应答，每次调用记一行到 calls.jsonl。rounds 是一轮轮的容器状态，每次 ps 往前走一轮，停在最后一轮。
FAKE_DOCKER = r'''
import datetime
import hashlib
import io
import json
import os
from pathlib import Path
import sys
import tarfile
import time

HERE = Path(__file__).resolve().parent
STATE = json.loads((HERE / "state.json").read_text(encoding="utf-8"))
WORDS = sys.argv[1:]
RECORD = HERE / "calls.jsonl"
with RECORD.open("a", encoding="utf-8") as stream:
    text = sys.stdin.buffer.read().decode("utf-8") if "exec" in WORDS else ""
    stream.write(json.dumps({"words": WORDS, "environment": dict(os.environ), "stdin": text}) + "\n")
CALLS = [json.loads(line)["words"] for line in RECORD.read_text(encoding="utf-8").splitlines()]


def has(words, *expected):
    return any(words[index:index + len(expected)] == list(expected) for index in range(len(words)))


def count(*expected):
    return sum(has(words, *expected) for words in CALLS)


def answer(out="", error="", code=0):
    sys.stdout.buffer.write(out.encode("utf-8"))
    sys.stderr.buffer.write(error.encode("utf-8"))
    sys.exit(code)


if has(WORDS, "compose", "version"):
    if not STATE["compose"]:
        answer(error="docker: 'compose' is not a docker command.\n", code=1)
    answer(STATE["compose"] + "\n")
if has(WORDS, "info"):
    if not STATE["daemon"]:
        answer(error="Cannot connect to the Docker daemon.\n", code=1)
    now = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=STATE["skew"])
    answer(json.dumps({"SystemTime": now.strftime("%Y-%m-%dT%H:%M:%S.%f000Z"), "OSType": "linux", "Architecture": "x86_64"}))
if has(WORDS, "config", "--services"):
    if STATE["config"]:
        answer(error="invalid interpolation near " + STATE["secret"] + "\n", code=STATE["config"])
    answer("".join(name + "\n" for name in STATE["rounds"][0] if "#" not in name))
if has(WORDS, "up", "--no-start"):
    answer(error="creating with " + STATE["secret"] + "\n", code=STATE["create"])
if has(WORDS, "up", "-d"):
    time.sleep(STATE["hang"])
    answer(error="starting with " + STATE["secret"] + "\n", code=STATE["up"][min(count("up", "-d"), len(STATE["up"])) - 1])
if has(WORDS, "ps", "--all", "--quiet") or has(WORDS, "inspect", "--type", "container"):
    found = STATE["rounds"][min(count("ps", "--all"), len(STATE["rounds"])) - 1]
    if "ps" in WORDS:
        answer("".join("id-" + name + "\n" for name, row in found.items() if row))
    names = [word[3:] for word in WORDS if word.startswith("id-")]
    answer("".join(json.dumps(dict(found[name], service=name.partition("#")[0])) + "\n" for name in names))
if "logs" in WORDS:
    answer(STATE["secret"] + " in the log of " + WORDS[-1] + "\n")
if "exec" in WORDS:
    service = WORDS[WORDS.index("-T") + 1]
    answer("applied to " + service + " with " + STATE["secret"] + "\n", "complained about " + STATE["secret"] + "\n",
           STATE["exec"].get(service, 0))
if "save" in WORDS:
    if "--platform" in WORDS and not STATE["save_platform"]:
        answer(error="unknown flag: --platform\n", code=125)
    config = ("config of " + WORDS[-1]).encode("utf-8")
    path = "blobs/sha256/" + hashlib.sha256(config).hexdigest()
    manifest = json.dumps([{"Config": path, "RepoTags": [WORDS[-1]], "Layers": []}]).encode("utf-8")
    with tarfile.open(fileobj=sys.stdout.buffer, mode="w|") as archive:
        for name, data in ((path, config), ("manifest.json", manifest)):
            member = tarfile.TarInfo(name)
            member.size = len(data)
            archive.addfile(member, io.BytesIO(data))
if has(WORDS, "image", "inspect"):
    answer("sha256:" + "9" * 64 + "\n")
answer()
'''


def container(image=POSTGRES, state="running", health="healthy", code=0, restart="unless-stopped", oneoff="False"):
    return {"image": CONFIG[image], "state": state, "health": health, "exit": code, "restart": restart, "oneoff": oneoff}


def task(state="exited", code=0):
    return container(state=state, health="", code=code, restart="no")


HEALTHY = {"tls-init": task(), "postgres": container(), "keycloak": container(KEYCLOAK)}


def has(words, *expected):
    """这几个词依次挨着出现。"""
    return any(words[index:index + len(expected)] == list(expected) for index in range(len(words)))


class HostCase(unittest.TestCase):
    """一台中间件主机的目录。"""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.directory = self.root / "middleware"
        (self.directory / "hosts").mkdir(parents=True)
        self.example = self.directory / "hosts" / "linux.env.example"
        self.example.write_text(EXAMPLE, encoding="utf-8")

    def run_command(self, *arguments):
        """跑一条命令，返回 (退出码, 两路输出)。不管跑的是哪一条，输出里都不许有两种参数文件的私有值。"""
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = bootstrap.main([str(argument) for argument in arguments], directory=self.directory)
        output = out.getvalue() + error.getvalue()
        for value in self.private_values():
            self.assertNotIn(value, output)
        return code, output

    def private_values(self):
        found = set()
        for path in [self.directory / ".env", *self.directory.glob("env/*.env")]:
            for line in path.read_text(encoding="utf-8").splitlines() if path.is_file() else ():
                key, _, value = line.partition("=")
                if SECRET.search(key) and value:
                    found.add(value)
        return found

    def init(self, host="192.0.2.10"):
        return self.run_command("init", "--host-type", "linux", "--advertise-host", host, "--env", "github-test",
                                "--data-root", self.root / "data")

    def server(self):
        return bootstrap.parse_server_env((self.directory / ".env").read_text(encoding="utf-8"))

    def edit(self, **changes):
        """像操作者那样改 .env 的几行，写法原样。"""
        path = self.directory / ".env"
        lines = path.read_text(encoding="utf-8").splitlines()
        for key, raw in changes.items():
            index, = [number for number, line in enumerate(lines) if line.partition("=")[0] == key]
            lines[index] = key + "=" + raw
        path.write_text("\n".join(lines) + "\n", encoding="utf-8")


class InitTests(HostCase):
    def test_a_new_file_fills_every_marked_key_and_keeps_the_notes(self):
        code, output = self.init()
        self.assertEqual(0, code, output)
        path = self.directory / ".env"
        text, values = path.read_text(encoding="utf-8"), self.server()
        self.assertEqual(0o600, path.stat().st_mode & 0o777)
        self.assertEqual(["linux", "192.0.2.10", "github-test", str(self.root / "data")],
                         [values[key] for key in ("MW_HOST_TYPE", "MW_ADVERTISE_HOST", "MW_HOME_ENV", "MW_DATA_ROOT")])
        self.assertEqual(len(GENERATED), len({values[key] for key in GENERATED}))
        for key in GENERATED:
            self.assertIn(key, output)
        # 三种标注各自的写法，与样例开头的说明相同。
        self.assertRegex(values["MW_REDIS_PASSWORD"], r"\A[A-Za-z0-9]{32}\Z")
        self.assertEqual(32, len(base64.b64decode(values["MW_NACOS_AUTH_TOKEN"], validate=True)))
        self.assertRegex(values["MW_NACOS_IDENTITY_KEY"], r"\A[0-9a-f]{64}\Z")
        for note in ("# PostgreSQL 超级用户口令。", "# Redis 口令", "# Nacos 令牌密钥。"):
            self.assertIn(note + "\n", text)
        self.assertNotIn("generate:", text)

    def test_running_again_changes_nothing(self):
        self.init()
        before = (self.directory / ".env").read_bytes()
        code, output = self.init()
        self.assertEqual(0, code)
        self.assertIn("没有变化", output)
        self.assertEqual(before, (self.directory / ".env").read_bytes())

    def test_only_new_keys_of_the_example_are_added(self):
        self.init()
        self.edit(MW_POSTGRES_PORT="15432")
        path = self.directory / ".env"
        path.write_text(path.read_text(encoding="utf-8") + "# 自己写的备注\n", encoding="utf-8")
        before = path.read_text(encoding="utf-8")
        self.example.write_text(EXAMPLE + "\n# 新加的组件。\nMW_NEW_PASSWORD=  # generate:password\nMW_NEW_PORT=1234\n",
                                encoding="utf-8")
        code, output = self.init()
        self.assertEqual(0, code)
        after = path.read_text(encoding="utf-8")
        self.assertTrue(after.startswith(before))
        self.assertEqual({"MW_NEW_PASSWORD", "MW_NEW_PORT"}, set(re.findall(r"(?m)^(MW_\w+)=", after[len(before):])))
        self.assertIn("新增的键：MW_NEW_PASSWORD、MW_NEW_PORT", output)
        self.assertEqual(32, len(self.server()["MW_NEW_PASSWORD"]))

    def test_a_cleared_value_is_generated_again_and_the_others_stay(self):
        self.init()
        before = self.server()
        self.edit(MW_REDIS_PASSWORD="")
        self.assertEqual(0, self.init()[0])
        after = self.server()
        self.assertEqual({"MW_REDIS_PASSWORD"}, {key for key in after if after[key] != before[key]})
        self.assertEqual(32, len(after["MW_REDIS_PASSWORD"]))

    def test_existing_values_are_never_replaced_by_arguments(self):
        self.init()
        before = (self.directory / ".env").read_bytes()
        code, output = self.init(host="192.0.2.11")
        self.assertEqual(2, code)
        self.assertIn("MW_ADVERTISE_HOST", output)
        self.assertNotIn("192.0.2.1", output)
        self.assertEqual(before, (self.directory / ".env").read_bytes())

    def test_the_address_must_be_one_that_others_can_use(self):
        for host in ("localhost", "127.0.0.1", "0.0.0.0", "::1", "http://mw.example.test", "mw.example.test:80", "192.0.2.300", ""):
            with self.subTest(host=host):
                self.assertEqual(2, self.init(host)[0])
                self.assertFalse((self.directory / ".env").exists())
        self.assertEqual(0, self.init("mw-1.example.test")[0])

    def test_an_unknown_kind_of_value_is_an_error_not_an_empty_secret(self):
        self.example.write_text(EXAMPLE + "MW_OTHER_PASSWORD= # generate:uuid\n", encoding="utf-8")
        code, output = self.init()
        self.assertEqual(2, code)
        self.assertIn("MW_OTHER_PASSWORD", output)
        self.assertFalse((self.directory / ".env").exists())

    def test_the_directory_works_without_the_repository(self):
        for name in ("bootstrap.py", "fleet_provision.py", "lock_images.py"):
            shutil.copy(str(MIDDLEWARE / name), str(self.directory))
        result = subprocess.run([sys.executable, str(self.directory / "bootstrap.py"), "init", "--host-type", "linux",
                                 "--advertise-host", "192.0.2.10", "--env", "github-test"],
                                cwd=str(self.root), env={"PATH": os.environ["PATH"]}, capture_output=True, encoding="utf-8")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("/srv/fleet", self.server()["MW_DATA_ROOT"])


class ServerFileTests(HostCase):
    def setUp(self):
        super().setUp()
        self.init()

    def test_ports_must_not_collide_and_the_grpc_port_follows_the_main_port(self):
        self.edit(MW_REDIS_PORT="5432")
        code, output = self.run_command("status")
        self.assertEqual(3, code)
        self.assertIn("MW_POSTGRES_PORT、MW_REDIS_PORT", output)
        self.edit(MW_REDIS_PORT="6379", MW_NACOS_PORT="18848")
        code, output = self.run_command("status")
        self.assertEqual(3, code)
        self.assertIn("MW_NACOS_GRPC_PORT", output)
        self.assertEqual(0, self.init()[0])
        self.assertEqual("19848", self.server()["MW_NACOS_GRPC_PORT"])

    def test_spellings_that_compose_reads_differently_are_refused(self):
        for raw in ("a$b", '"a$b"', "a\\b", "'a\\b'", "  # 只有注释"):
            self.edit(MW_PROJECT=raw)
            with self.subTest(raw=raw):
                code, output = self.run_command("status")
                self.assertEqual(2, code)
                self.assertIn("MW_PROJECT", output)

    def test_a_single_quoted_value_may_hold_a_dollar_sign(self):
        self.assertEqual({"MW_A": "a$b #c", "MW_B": "x", "MW_C": ""},
                         dict(bootstrap.parse_server_env("MW_A='a$b #c'\n# 说明\nMW_B=x  # 注释\nMW_C=\n")))

    def test_only_server_keys_are_accepted(self):
        path = self.directory / ".env"
        path.write_text(path.read_text(encoding="utf-8") + "COMPOSE_PROJECT_NAME=other\n", encoding="utf-8")
        self.assertEqual(2, self.run_command("status")[0])

    def test_the_file_must_be_private(self):
        path = self.directory / ".env"
        path.chmod(0o644)
        self.assertEqual(2, self.run_command("status")[0])
        path.chmod(0o600)
        moved = path.rename(self.root / "moved")
        self.assertEqual(2, self.run_command("status")[0])
        path.symlink_to(moved)
        self.assertEqual(2, self.run_command("status")[0])


class DockerCase(HostCase):
    """在 HostCase 上加一个假的 docker，经 .env 的 MW_DOCKER 换进去。"""

    def setUp(self):
        super().setUp()
        self.init()
        (self.directory / "compose.yaml").write_text(COMPOSE, encoding="utf-8")
        self.write_lock(LOCK)
        script = self.root / "docker.py"
        script.write_text(FAKE_DOCKER, encoding="utf-8")
        self.edit(MW_DOCKER='"' + shlex.join([sys.executable, str(script)]) + '"')
        self.docker()
        waiting = mock.patch.object(bootstrap, "POLL_SECONDS", 0.01)
        waiting.start()
        self.addCleanup(waiting.stop)

    def write_lock(self, images):
        (self.directory / "images.lock").write_text(json.dumps({"version": 1, "images": images}), encoding="utf-8")

    def docker(self, *rounds, **state):
        """定下假 docker 的应答，并把调用记录清空。"""
        defaults = {"compose": "2.39.1", "daemon": True, "skew": 0, "config": 0, "create": 0, "up": [0], "hang": 0, "exec": {},
                    "save_platform": True, "secret": self.server()["MW_REDIS_PASSWORD"], "rounds": list(rounds) or [HEALTHY]}
        (self.root / "state.json").write_text(json.dumps(dict(defaults, **state)), encoding="utf-8")
        (self.root / "calls.jsonl").write_text("", encoding="utf-8")

    def calls(self, *expected):
        lines = (self.root / "calls.jsonl").read_text(encoding="utf-8").splitlines()
        return [call for call in map(json.loads, lines) if has(call["words"], *expected)]


class UpTests(DockerCase):
    def test_it_waits_until_services_are_healthy_and_tasks_have_finished(self):
        self.docker({"tls-init": task("running"), "postgres": None, "keycloak": None},
                    {"tls-init": task(), "postgres": container(health="starting"), "keycloak": None},
                    dict(HEALTHY, keycloak=container(KEYCLOAK, health="unhealthy")),
                    HEALTHY)
        code, output = self.run_command("up")
        self.assertEqual(0, code, output)
        self.assertIn("全部就绪", output)
        self.assertEqual(4, len(self.calls("ps", "--all")))
        started = [call["words"][call["words"].index("up"):] for call in self.calls("up")]
        self.assertEqual([["up", "--no-start", "--quiet-pull"], ["up", "-d", "--quiet-pull"]], started)
        self.assertTrue((self.root / "data").is_dir())

    def test_a_failed_task_stops_the_wait_and_leaves_a_masked_log(self):
        self.docker({"tls-init": task(code=3), "postgres": container(health="starting"), "keycloak": None})
        code, output = self.run_command("up")
        self.assertEqual(4, code)
        self.assertIn("tls-init：失败，退出码 3", output)
        log = self.directory / "last-up-failure.log"
        self.assertEqual(0o600, log.stat().st_mode & 0o777)
        text = log.read_text(encoding="utf-8")
        self.assertIn("*** in the log of tls-init", text)
        self.assertNotIn(self.server()["MW_REDIS_PASSWORD"], text)

    def test_a_service_without_a_health_check_is_never_ready(self):
        self.docker(dict(HEALTHY, postgres=container(health="")))
        code, output = self.run_command("up")
        self.assertEqual(4, code)
        self.assertIn("postgres：没有健康检查", output)

    def test_it_gives_up_when_the_time_is_over(self):
        self.docker(dict(HEALTHY, keycloak=container(KEYCLOAK, health="starting")))
        code, output = self.run_command("up", "--timeout", "1")
        self.assertEqual(4, code)
        self.assertIn("1 秒内没有全部就绪", output)
        self.assertIn("keycloak：running，starting", output)

    def test_a_client_that_cannot_be_stopped_does_not_hide_the_result(self):
        # MW_DOCKER 带 sudo 时进程归 root，普通用户停不掉；到了时限照样要报出哪些服务没起来。
        self.docker(dict(HEALTHY, keycloak=container(KEYCLOAK, health="starting")), hang=3)
        with mock.patch.object(subprocess.Popen, "kill", side_effect=PermissionError), warnings.catch_warnings():
            warnings.simplefilter("ignore", ResourceWarning)
            code, output = self.run_command("up", "--timeout", "1")
        self.assertEqual(4, code, output)
        self.assertIn("keycloak：running，starting", output)

    def test_compose_is_asked_again_when_it_gave_up_on_a_slow_dependency(self):
        waiting = {"tls-init": task(), "postgres": container(health="starting"), "keycloak": None}
        self.docker(waiting, HEALTHY, up=[1, 0])
        self.assertEqual(0, self.run_command("up")[0])
        self.assertEqual(2, len(self.calls("up", "-d")))
        self.docker(waiting, up=[1])
        code, output = self.run_command("up")
        self.assertEqual(4, code)
        self.assertIn("连续 3 次", output)
        self.assertEqual(3, len(self.calls("up", "-d")))

    def test_an_image_that_cannot_be_pulled_stops_before_starting(self):
        self.docker(create=1)
        self.assertEqual(4, self.run_command("up")[0])
        self.assertEqual([], self.calls("up", "-d"))

    def test_a_host_that_is_not_ready_is_left_alone(self):
        for state, message in (({"compose": "2.2.3"}, "2.3.0 以上"), ({"compose": ""}, "Compose v2"),
                               ({"daemon": False}, "连不上 Docker"), ({"skew": 45}, "时钟差了"), ({"skew": -45}, "时钟差了")):
            with self.subTest(state=state):
                self.docker(**state)
                code, output = self.run_command("up")
                self.assertEqual(3, code, output)
                self.assertIn(message, output)
                self.assertEqual([], self.calls("up"))
        self.edit(MW_DOCKER="/does/not/exist/docker")
        self.assertEqual(3, self.run_command("up")[0])

    def test_a_compose_file_that_does_not_resolve_is_a_parameter_problem(self):
        self.docker(config=15)
        code, output = self.run_command("up")
        self.assertEqual(2, code)
        self.assertIn("invalid interpolation near ***", output)
        self.assertEqual([], self.calls("up"))

    def test_the_grpc_port_is_written_back_before_starting(self):
        self.edit(MW_NACOS_PORT="18848")
        self.assertEqual(0, self.run_command("up")[0])
        self.assertEqual("19848", self.server()["MW_NACOS_GRPC_PORT"])


class DockerCommandTests(DockerCase):
    def test_docker_gets_only_the_listed_variables_of_the_shell(self):
        shell = {"MW_REDIS_PASSWORD": "from-the-shell", "COMPOSE_PROFILES": "vector", "POSTGRES_PASSWORD": "from-the-shell",
                 "DOCKER_HOST": "unix:///run/test.sock"}
        with mock.patch.dict(os.environ, shell):
            inherited = set(os.environ)
            self.assertEqual(0, self.run_command("up")[0])
        # 这两个是解释器与 macOS 给每个进程自己加的。
        allowed = set(bootstrap.INHERITED) | {"LC_CTYPE", "__CF_USER_TEXT_ENCODING"}
        self.assertGreater(len(self.calls()), 5)
        for call in self.calls():
            self.assertEqual(set(), set(call["environment"]) & inherited - allowed)
            self.assertEqual("unix:///run/test.sock", call["environment"]["DOCKER_HOST"])

    def test_every_compose_call_names_the_project_the_files_and_the_groups(self):
        self.edit(MW_PROFILES="vector, console")
        self.assertEqual(0, self.run_command("status")[0])
        calls = self.calls("--project-name")
        self.assertEqual(2, len(calls))
        for call in calls:
            self.assertEqual(["compose", "--project-name", "fleet-test", "--project-directory", str(self.directory), "--env-file",
                              str(self.directory / ".env"), "-f", str(self.directory / "compose.yaml"), "--profile", "vector",
                              "--profile", "console"], call["words"][:13])

    def test_down_keeps_the_data(self):
        self.assertEqual(0, self.run_command("down")[0])
        call, = self.calls("down")
        self.assertEqual("down", call["words"][-1])

    def test_the_daemon_clock_is_read_with_nanoseconds_and_offsets(self):
        self.assertAlmostEqual(bootstrap._timestamp("2026-12-25T00:00:00.123456789Z"),
                               bootstrap._timestamp("2026-12-25T08:00:00.123456789+08:00"), places=3)


class StatusTests(DockerCase):
    def status(self, *rounds, **state):
        self.docker(*rounds, **state)
        code, output = self.run_command("status", "--json")
        document = json.loads(output)
        self.assertEqual(code == 0, document["ok"])
        return code, {service["name"]: service for service in document["services"]}, document["problems"]

    def test_everything_running_from_the_locked_images_is_fine(self):
        code, services, problems = self.status()
        self.assertEqual((0, []), (code, problems))
        self.assertEqual({"tls-init": "once", "postgres": "service", "keycloak": "service"},
                         {name: service["kind"] for name, service in services.items()})
        self.assertEqual({True}, {service["image_locked"] for service in services.values()})
        self.assertIn("正常", self.run_command("status")[1])

    def test_another_image_is_reported_with_its_own_exit_code(self):
        other = dict(container(), image="sha256:" + "1" * 64)
        code, services, problems = self.status(dict(HEALTHY, postgres=other))
        self.assertEqual(5, code)
        self.assertEqual([False, True], [services[name]["image_locked"] for name in ("postgres", "keycloak")])
        self.assertIn("postgres", problems[0])
        self.write_lock({name: dict(LOCK[name], platforms={}) for name in LOCK})
        self.assertEqual(5, self.status()[0])

    def test_an_unhealthy_service_outranks_a_different_image(self):
        broken = dict(container(health="unhealthy"), image="sha256:" + "1" * 64)
        self.assertEqual(4, self.status(dict(HEALTHY, postgres=broken))[0])
        self.assertEqual(4, self.status(dict(HEALTHY, postgres=None))[0])
        self.assertEqual(3, self.status(skew=45)[0])

    def test_an_image_the_operator_chose_is_not_compared(self):
        self.edit(MW_KEYCLOAK_IMAGE="registry.example.test/keycloak:own")
        code, services, _ = self.status(dict(HEALTHY, keycloak=dict(container(), image="sha256:" + "1" * 64)))
        self.assertEqual((0, None), (code, services["keycloak"]["image_locked"]))

    def test_containers_started_by_hand_do_not_count(self):
        by_hand = container(state="exited", code=1, oneoff="True")
        self.assertEqual(0, self.status(dict(HEALTHY, **{"postgres#run": by_hand}))[0])


class EnvironmentFileTests(DockerCase):
    def environment(self, name="github-test"):
        return provision.read_environment(self.directory / "env" / (name + ".env"), name)

    def test_the_home_environment_needs_no_input_and_no_docker(self):
        self.edit(MW_DOCKER="/does/not/exist/docker")
        code, output = self.run_command("env-file", "--env", "github-test")
        self.assertEqual(0, code, output)
        values = self.environment()
        self.assertEqual(("192.0.2.10:8848", "0"), (values["GITHUB_NACOS_SERVER_ADDR"], values["GITHUB_REDIS_DATABASE"]))
        self.assertIn("GITHUB_GATEWAY_PUBLIC_URL", output)
        before = (self.directory / "env" / "github-test.env").read_bytes()
        self.assertIn("没有变化", self.run_command("env-file", "--env", "github-test")[1])
        self.assertEqual(before, (self.directory / "env" / "github-test.env").read_bytes())

    def test_a_new_port_reaches_the_file_and_the_secrets_stay(self):
        self.run_command("env-file", "--env", "github-test", "--set", "GITHUB_QWEN_CHAT_MODEL=own-model")
        before = self.environment()
        self.edit(MW_POSTGRES_PORT="15432")
        code, output = self.run_command("env-file", "--env", "github-test")
        self.assertEqual(0, code)
        self.assertIn("GITHUB_POSTGRESQL_PORT", output)
        after = self.environment()
        self.assertEqual({"GITHUB_POSTGRESQL_PORT"}, {key for key in after if after[key] != before[key]})
        self.assertEqual(("15432", "own-model"), (after["GITHUB_POSTGRESQL_PORT"], after["GITHUB_QWEN_CHAT_MODEL"]))

    def test_a_second_environment_needs_a_redis_database_of_its_own(self):
        self.run_command("env-file", "--env", "github-test")
        for arguments, message in (((), "--set GITHUB_REDIS_DATABASE"), (("--set", "GITHUB_REDIS_DATABASE=0"), "github-test.env")):
            with self.subTest(arguments=arguments):
                code, output = self.run_command("env-file", "--env", "github-dev", *arguments)
                self.assertEqual(2, code)
                self.assertIn(message, output)
                self.assertFalse((self.directory / "env" / "github-dev.env").exists())
        self.assertEqual(0, self.run_command("env-file", "--env", "github-dev", "--set", "GITHUB_REDIS_DATABASE=1")[0])
        self.assertEqual(0, self.run_command("env-file", "--env", "github-dev")[0])

    def test_derived_keys_come_from_the_server_file_only(self):
        code, output = self.run_command("env-file", "--env", "github-test", "--set", "GITHUB_REDIS_HOST=192.0.2.99")
        self.assertEqual(2, code)
        self.assertIn("GITHUB_REDIS_HOST", output)
        self.assertNotIn("192.0.2.99", output)

    def test_the_file_can_be_written_somewhere_else(self):
        target = self.root / "elsewhere" / "x.env"
        self.assertEqual(0, self.run_command("env-file", "--env", "github-test", "--out", target)[0])
        self.assertEqual(0o600, target.stat().st_mode & 0o777)
        self.assertFalse((self.directory / "env").exists())


class ProvisionTests(DockerCase):
    def setUp(self):
        super().setUp()
        self.run_command("env-file", "--env", "github-test")
        self.path = self.directory / "env" / "github-test.env"
        self.values = provision.read_environment(self.path, "github-test")

    def provision(self, *arguments):
        with mock.patch.object(bootstrap, "provision_nacos", return_value=3) as nacos:
            code, output = self.run_command("provision", "--env", "github-test", *arguments)
        return code, output, nacos

    def test_sql_and_accounts_go_through_standard_input(self):
        code, output, nacos = self.provision()
        self.assertEqual(0, code, output)
        postgres, rocketmq = self.calls("exec")
        # broker 镜像的缺省用户不是 root，读不到权限收得紧的脚本，所以要写明以 root 执行。
        self.assertEqual(["exec", "--user", "0:0", "-T", "postgres", "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                          "-d", "postgres"], postgres["words"][postgres["words"].index("exec"):])
        self.assertEqual(provision.postgres_sql("github-test", self.values), postgres["stdin"])
        self.assertEqual(["exec", "--user", "0:0", "-T", "rocketmq-broker", "sh", "/fleet-init/rocketmq/apply.sh"],
                         rocketmq["words"][rocketmq["words"].index("exec"):])
        self.assertEqual(provision.rocketmq_lines("github-test", self.values), rocketmq["stdin"])
        self.assertEqual(("github-test", self.values), nacos.call_args[0])
        self.assertFalse(nacos.call_args[1]["dry_run"])
        for call in self.calls():
            for value in self.private_values():
                self.assertNotIn(value, " ".join(call["words"]))
        self.assertIn("PostgreSQL：applied to postgres with ***", output)

    def test_a_failure_stops_there_and_keeps_the_details_private(self):
        self.docker(exec={"postgres": 3})
        code, output, nacos = self.provision()
        self.assertEqual(1, code)
        self.assertIn("PostgreSQL 没有成功（退出码 3）", output)
        self.assertEqual(1, len(self.calls("exec")))
        nacos.assert_not_called()
        log = self.directory / "last-provision-failure.log"
        self.assertEqual(0o600, log.stat().st_mode & 0o777)
        self.assertIn("complained about ***", log.read_text(encoding="utf-8"))

    def test_a_dry_run_lists_names_and_touches_nothing(self):
        code, output, nacos = self.provision("--dry-run")
        self.assertEqual(0, code)
        self.assertEqual([], self.calls())
        self.assertTrue(nacos.call_args[1]["dry_run"])
        for name in ("github_test_ai_memory", "topic github-test-user-account-created", "user github-test-message"):
            self.assertIn(name, output)

    def test_an_environment_file_of_another_server_is_refused(self):
        self.edit(MW_ADVERTISE_HOST="192.0.2.11")
        code, output, nacos = self.provision()
        self.assertEqual(2, code)
        self.assertIn("GITHUB_NACOS_SERVER_ADDR", output)
        self.assertIn("env-file --env github-test", output)
        self.assertEqual([], self.calls())
        nacos.assert_not_called()

    def test_an_environment_file_of_another_environment_is_refused(self):
        code, output = self.run_command("provision", "--env", "github-dev", "--env-file", self.path)
        self.assertEqual(2, code)
        self.assertIn("github-dev", output)
        self.assertEqual([], self.calls())


class OfflineImageTests(DockerCase):
    def save(self):
        out = self.root / "archive"
        return self.run_command("images", "save", "--out", out) + (out,)

    def test_the_list_needs_no_docker(self):
        code, output = self.run_command("images", "list")
        self.assertEqual(0, code)
        self.assertIn(f"{POSTGRES}@{INDEX[POSTGRES]}（tls-init、postgres）", output)
        self.assertEqual([], self.calls())

    def test_images_are_saved_by_digest_and_used_after_loading(self):
        for supported in (True, False):  # 28 以前的 docker save 没有 --platform
            self.docker(save_platform=supported)
            code, output, out = self.save()
            self.assertEqual(0, code, output)
        self.assertEqual(["images.lock", "postgres_18.7.tar", "quay.io_keycloak_keycloak_26.8.2.tar"], sorted(os.listdir(out)))
        self.assertEqual(1, len(self.calls("pull", "--quiet", "--platform", "linux/amd64", "postgres@" + INDEX[POSTGRES])))

        self.assertEqual(0, self.run_command("images", "load", "--from", out)[0])
        self.assertEqual(2, len(self.calls("load")))
        override = compose_images((self.directory / "compose.images.yaml").read_text(encoding="utf-8"))
        self.assertEqual({"tls-init": POSTGRES, "postgres": POSTGRES, "keycloak": KEYCLOAK},
                         {service: image.name for service, image in override.items()})
        # containerd 存储导入后的镜像 ID 在 images.lock 里查不到，靠导入时记下的对上。
        loaded = {name: dict(row, image="sha256:" + "9" * 64) for name, row in HEALTHY.items()}
        self.docker(loaded)
        self.assertEqual(0, self.run_command("status")[0])
        for call in self.calls("--project-name"):
            self.assertTrue(has(call["words"], "-f", str(self.directory / "compose.yaml"),
                                "-f", str(self.directory / "compose.images.yaml")))
        self.docker(dict(loaded, postgres=dict(container(), image="sha256:" + "1" * 64)))
        self.assertEqual(5, self.run_command("status")[0])

    def test_an_archive_that_is_not_the_locked_image_is_not_loaded(self):
        out = self.save()[2]
        changed = json.loads(json.dumps(LOCK))
        changed[POSTGRES]["platforms"]["linux/amd64"]["config"] = digest("something else")
        self.write_lock(changed)
        self.docker()
        code, output = self.run_command("images", "load", "--from", out)
        self.assertEqual(1, code)
        self.assertIn("没有导入", output)
        self.assertEqual([], self.calls("load"))
        self.assertFalse((self.directory / "compose.images.yaml").exists())
        self.assertEqual(1, self.save()[0])

    def test_an_archive_carrying_a_second_image_under_the_tag_is_not_loaded(self):
        """包里除了锁定的镜像还带着别的镜像、标签指着那一个：核对只看“锁定的在不在包里”就会放行。"""
        import io
        import tarfile
        out = self.save()[2]
        for archive in sorted(Path(out).iterdir()):
            if not tarfile.is_tarfile(str(archive)):
                continue
            with tarfile.open(str(archive)) as source:
                members = {member.name: source.extractfile(member).read() for member in source.getmembers() if member.isfile()}
            entries = json.loads(members["manifest.json"].decode("utf-8"))
            if any(POSTGRES in tag for tag in entries[0].get("RepoTags") or ()):
                break
        else:
            self.fail("没有找到 postgres 的镜像包")
        members["other.json"] = b'{"architecture": "amd64", "os": "linux", "note": "not the locked image"}'
        members["manifest.json"] = json.dumps([dict(entries[0], RepoTags=[]), {"Config": "other.json", "RepoTags": entries[0]["RepoTags"], "Layers": []}]).encode("utf-8")
        with tarfile.open(str(archive), "w") as target:
            for name, data in members.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                target.addfile(info, io.BytesIO(data))
        self.docker()
        code, output = self.run_command("images", "load", "--from", out)
        self.assertEqual(1, code)
        self.assertEqual([], self.calls("load"))
        self.assertFalse((self.directory / "compose.images.yaml").exists())

    def test_a_missing_archive_is_named(self):
        out = self.save()[2]
        (out / "postgres_18.7.tar").unlink()
        code, output = self.run_command("images", "load", "--from", out)
        self.assertEqual(2, code)
        self.assertIn("postgres_18.7.tar", output)

    def test_unlocked_images_are_not_saved(self):
        (self.directory / "compose.yaml").write_text(COMPOSE.replace(INDEX[POSTGRES], PLACEHOLDER), encoding="utf-8")
        code, output, _ = self.save()
        self.assertEqual(2, code)
        self.assertIn("lock_images.py", output)

    def test_loaded_images_of_an_older_version_stop_the_start(self):
        self.run_command("images", "load", "--from", self.save()[2])
        renamed = COMPOSE.replace("  tls-init:", "  certificates:")
        for text, stale in ((COMPOSE.replace("postgres:18.7", "postgres:18.8"), "tls-init、postgres"), (renamed, "tls-init")):
            (self.directory / "compose.yaml").write_text(text, encoding="utf-8")
            self.docker()
            for command in ("up", "status"):
                with self.subTest(stale=stale, command=command):
                    code, output = self.run_command(command)
                    self.assertEqual(3, code)
                    self.assertIn("里 " + stale + " 的镜像版本", output)
                    self.assertIn("images load", output)
            self.assertEqual([], self.calls())


class DeliveredFileTests(HostCase):
    """仓库里那几份真正要用的文件与 bootstrap.py 对得上。"""

    def test_both_host_examples_give_a_complete_file(self):
        for kind in bootstrap.HOST_TYPES:
            with self.subTest(kind=kind):
                shutil.copy(str(MIDDLEWARE / "hosts" / (kind + ".env.example")), str(self.directory / "hosts"))
                path = self.directory / ".env"
                if path.exists():
                    path.unlink()
                code, output = self.run_command("init", "--host-type", kind, "--advertise-host", "192.0.2.10", "--env",
                                                "github-test", "--data-root", "/srv/fleet")
                self.assertEqual(0, code, output)
                self.assertNotIn("generate:", path.read_text(encoding="utf-8"))
                values = self.server()
                self.assertEqual([], [key for key, value in values.items() if SECRET.search(key) and not value])
                self.assertEqual("192.0.2.10:" + values["MW_NACOS_PORT"],
                                 provision.derived_values("github-test", values)["GITHUB_NACOS_SERVER_ADDR"])

    def test_the_compose_file_needs_nothing_newer_than_the_minimum_version(self):
        text = (MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8")
        # 顶层多一个不认识的键，旧版 Compose 就整份拒绝；name 要 2.3.0，MINIMUM_COMPOSE 就是照它定的。
        top = {key for key in re.findall(r"(?m)^([A-Za-z][\w-]*):", text) if not key.startswith("x-")}
        self.assertLessEqual(top, {"name", "services", "networks", "volumes"})
        self.assertNotRegex(text, r"(?m)^\s+(?:start_interval|required|develop|provider|post_start):")
        self.assertLessEqual({"postgres", "rocketmq-broker"}, set(compose_images(text)))


if __name__ == "__main__":
    unittest.main()
