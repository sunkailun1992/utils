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
import tarfile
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
MW_BIND_ADDRESS=0.0.0.0
# 浏览器用的域名。
MW_PUBLIC_HOST=
MW_PUBLIC_HOST_ADDRESS=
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
MW_LITELLM_PORT=4000
MW_OTLP_PORT=4318
MW_RAG_ENGINE_PORT=18091
MW_WEB_PORT=10443

# 上游模型的密钥，由人填。
MW_QWEN_API_KEY=
MW_DEEPSEEK_API_KEY=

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
# 可选分组的私有值。
MW_NEO4J_PASSWORD= # generate:password
MW_RUSTFS_ROOT_PASSWORD= # generate:password
MW_RUSTFS_APP_PASSWORD= # generate:password
MW_ELASTICSEARCH_PASSWORD= # generate:password
MW_ELASTICSEARCH_WRITER_PASSWORD= # generate:password
MW_ELASTICSEARCH_READER_PASSWORD= # generate:password
MW_KIBANA_PASSWORD= # generate:password
MW_KIBANA_ENCRYPTION_SECRET= # generate:hex-32
MW_LITELLM_DB_PASSWORD= # generate:password
MW_LITELLM_MASTER_SECRET= # generate:password
MW_LITELLM_SALT_SECRET= # generate:password
MW_LITELLM_UI_PASSWORD= # generate:password
MW_LITELLM_AGENT_SECRET= # generate:password
MW_LITELLM_RAG_VECTOR_SECRET= # generate:password
MW_LITELLM_RAG_ENGINE_SECRET= # generate:password
MW_LITELLM_CATALOG_SECRET= # generate:password
MW_LITELLM_METRICS_SECRET= # generate:password
MW_GRAFANA_PASSWORD= # generate:password
MW_OTLP_TOKEN= # generate:password
MW_ACTUATOR_TOKEN= # generate:password
MW_KEYCLOAK_PROMETHEUS_SECRET= # generate:password
"""
GENERATED = ("MW_POSTGRES_SUPERUSER_PASSWORD", "MW_REDIS_PASSWORD", "MW_NACOS_AUTH_TOKEN", "MW_NACOS_IDENTITY_KEY",
             "MW_NACOS_ADMIN_PASSWORD", "MW_NEO4J_PASSWORD", "MW_RUSTFS_ROOT_PASSWORD", "MW_RUSTFS_APP_PASSWORD",
             "MW_ELASTICSEARCH_PASSWORD", "MW_ELASTICSEARCH_WRITER_PASSWORD", "MW_ELASTICSEARCH_READER_PASSWORD",
             "MW_KIBANA_PASSWORD", "MW_KIBANA_ENCRYPTION_SECRET", "MW_LITELLM_DB_PASSWORD", "MW_LITELLM_MASTER_SECRET", "MW_LITELLM_SALT_SECRET", "MW_LITELLM_UI_PASSWORD",
             "MW_LITELLM_AGENT_SECRET", "MW_LITELLM_RAG_VECTOR_SECRET", "MW_LITELLM_RAG_ENGINE_SECRET",
             "MW_LITELLM_CATALOG_SECRET", "MW_LITELLM_METRICS_SECRET", "MW_GRAFANA_PASSWORD", "MW_OTLP_TOKEN", "MW_ACTUATOR_TOKEN",
             "MW_KEYCLOAK_PROMETHEUS_SECRET")
SECRET = re.compile(r"(?:PASSWORD|SECRET|TOKEN|SECRET_KEY|SIGNING_KEY|IDENTITY_KEY|IDENTITY_VALUE)$")


def digest(text):
    return "sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest()


def config_text(name):
    """一份镜像配置的原文：层的摘要定下文件系统，入口、命令、环境变量、用户与工作目录定下跑什么。"""
    return json.dumps({"architecture": "amd64", "os": "linux", "note": "config of " + name,
                       "config": {"Entrypoint": ["/entry"], "Cmd": ["serve"], "Env": ["PATH=/bin"], "User": "", "WorkingDir": "/"},
                       "rootfs": {"type": "layers", "diff_ids": [digest("layer of " + name)]}}, sort_keys=True)


def stored(members, document):
    """把一份内容按摘要放进镜像包，返回指向它的条目（摘要与长度）。"""
    data = document if isinstance(document, bytes) else json.dumps(document).encode("utf-8")
    value = hashlib.sha256(data).hexdigest()
    members["blobs/sha256/" + value] = data
    return {"digest": "sha256:" + value, "size": len(data)}


def another_image(members, platform=None):
    """往镜像包里多放一个没锁定的镜像，返回指向它清单的条目。"""
    config = stored(members, config_text("another image").encode("utf-8"))
    found = dict(stored(members, {"schemaVersion": 2, "config": config, "layers": []}),
                 mediaType="application/vnd.oci.image.manifest.v1+json")
    return dict(found, platform=platform) if platform else found


POSTGRES, KEYCLOAK = "postgres:18.7", "quay.io/keycloak/keycloak:26.8.2"
INDEX = {name: digest("index of " + name) for name in (POSTGRES, KEYCLOAK)}
CONFIG = {name: digest(config_text(name)) for name in (POSTGRES, KEYCLOAK)}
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


for words, times in STATE["broken"]:  # 要拉镜像的那几条，头几次连接断掉
    if has(WORDS, *words) and count(*words) <= times:
        answer(error="failed to copy: EOF\n", code=1)
if has(WORDS, "compose", "version"):
    if not STATE["compose"]:
        answer(error="docker: 'compose' is not a docker command.\n", code=1)
    answer(STATE["compose"] + "\n")
if has(WORDS, "info"):
    if not STATE["daemon"]:
        answer(error="Cannot connect to the Docker daemon.\n", code=1)
    now = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=STATE["skew"])
    answer(json.dumps({"SystemTime": now.strftime("%Y-%m-%dT%H:%M:%S.%f000Z"), "OSType": "linux", "Architecture": STATE["architecture"]}))
if has(WORDS, "config", "--services"):
    if STATE["config"]:
        answer(error="invalid interpolation near " + STATE["secret"] + "\n", code=STATE["config"])
    answer("".join(name + "\n" for name in STATE["rounds"][0] if "#" not in name))
if has(WORDS, "up", "--no-start"):
    answer(error="creating with " + STATE["secret"] + "\n", code=STATE["create"])
if has(WORDS, "up", "-d"):
    time.sleep(STATE["hang"])
    answer(error="starting with " + STATE["secret"] + "\n" + STATE["refused"], code=STATE["up"][min(count("up", "-d"), len(STATE["up"])) - 1])
if has(WORDS, "ps", "--quiet"):
    answer("id-running\n" if STATE["started"] else "")
if "{{.State.StartedAt}}" in WORDS:
    answer(STATE["started"] + "\n")
if has(WORDS, "ps", "--filter"):
    answer(STATE["others"])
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
if has(WORDS, "run", "--rm"):
    service = WORDS[WORDS.index("--no-deps") + (3 if "--entrypoint" in WORDS else 1)]
    answer("checked " + service + " with " + STATE["secret"] + "\n", STATE["said"].get(service, "") + "complained about " + STATE["secret"] + "\n",
           STATE["exec"].get(service, 0))
if "save" in WORDS:
    if "--platform" in WORDS and not STATE["save_platform"]:
        answer(error="unknown flag: --platform\n", code=125)
    # 四种包。legacy：Docker 25 以前的，只有 manifest.json。classic：25 起经典存储的，多一份 index.json，指着一份清单。
    # containerd：containerd 镜像存储不指定平台存出来的，index.json 指着多架构索引，里面别的平台不在包里，还带一份构建证明。
    # platform：28 起 containerd 镜像存储带 --platform 存出来的（29.4.2 实测），index.json 直接指着这个平台的清单，
    # 后面跟着它的构建证明：不带名字、不写平台，用 io.containerd.manifest.subject 指着那份清单。
    members, name = {}, WORDS[-1]

    def blob(document):
        data = document if isinstance(document, bytes) else json.dumps(document).encode("utf-8")
        value = hashlib.sha256(data).hexdigest()
        members["blobs/sha256/" + value] = data
        return {"digest": "sha256:" + value, "size": len(data)}

    def manifest(text, platform=None):
        found = dict(blob({"schemaVersion": 2, "config": blob(text.encode("utf-8")), "layers": []}),
                     mediaType="application/vnd.oci.image.manifest.v1+json")
        return dict(found, platform=platform) if platform else found

    layout, text = STATE["layout"], STATE["configs"][name]
    path = "blobs/sha256/" + hashlib.sha256(text.encode("utf-8")).hexdigest()
    if layout == "legacy":
        path = path.rpartition("/")[2] + ".json"
        members[path] = text.encode("utf-8")
    else:
        named = {"io.containerd.image.name": ("" if "/" in name else "docker.io/library/") + name,
                 "org.opencontainers.image.ref.name": name.rpartition(":")[2]}
        if layout == "classic":
            tops = [dict(manifest(text), annotations=named)]
        elif layout == "platform":
            image = manifest(text, {"architecture": "amd64", "os": "linux"})
            evidence = manifest('{"architecture": "unknown", "os": "unknown", "rootfs": {"type": "layers", "diff_ids": []}}')
            tops = [dict(image, annotations=named), dict(evidence, annotations={"io.containerd.manifest.subject": image["digest"]})]
        else:
            entries = [manifest(text, {"architecture": "amd64", "os": "linux"}),
                       {"mediaType": "application/vnd.oci.image.manifest.v1+json", "digest": "sha256:" + "a" * 64, "size": 1,
                        "platform": {"architecture": "riscv64", "os": "linux"}},
                       manifest('{"attestation": "of the build"}', {"architecture": "unknown", "os": "unknown"})]
            entries += [manifest(extra, {"architecture": "arm64", "os": "linux"}) for extra in STATE["extra"]]
            tops = [dict(blob({"schemaVersion": 2, "manifests": entries}), mediaType="application/vnd.oci.image.index.v1+json",
                         annotations=named)]
        members["index.json"] = json.dumps({"schemaVersion": 2, "manifests": tops}).encode("utf-8")
        members["oci-layout"] = b'{"imageLayoutVersion": "1.0.0"}'
    members["manifest.json"] = json.dumps([{"Config": path, "RepoTags": [name], "Layers": []}]).encode("utf-8")
    with tarfile.open(fileobj=sys.stdout.buffer, mode="w|") as archive:
        for path, data in members.items():
            member = tarfile.TarInfo(path)
            member.size = len(data)
            archive.addfile(member, io.BytesIO(data))
if has(WORDS, "image", "inspect", "--format", "{{json .RepoDigests}}"):
    answer(json.dumps(STATE["published"]) + "\n")
if has(WORDS, "image", "inspect"):
    # 读回导入的镜像：内容照镜像配置给，inspect 里写的项盖过去。
    document = json.loads(STATE["configs"].get(WORDS[-1]) or "{}")
    shown = {"Id": "sha256:" + "9" * 64, "Os": document.get("os"), "Architecture": document.get("architecture"),
             "Config": document.get("config"),
             "RootFS": {"Type": "layers", "Layers": (document.get("rootfs") or {}).get("diff_ids")}}
    answer(json.dumps(dict(shown, **STATE["inspect"])) + "\n")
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
                if (SECRET.search(key) or key.endswith(("_API_KEY", "_MODEL_KEY", "_OCR_KEY"))) and value:
                    found.add(value)
        return found

    def init(self, host="192.0.2.10", *more):
        return self.run_command("init", "--host-type", "linux", "--advertise-host", host, "--env", "github-test",
                                "--data-root", self.root / "data", *more)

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
        self.assertIn("README.adjust.md", output)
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

    def test_the_public_name_must_be_a_name_in_lower_case(self):
        """IP 就是对外地址，不用另写。浏览器把主机名一律变成小写，Keycloak 逐字比对回调地址。"""
        for name in ("192.0.2.20", "localhost", "::1", "https://fleet.example.test", "fleet.example.test:443", "Fleet.example.test"):
            with self.subTest(name=name):
                code, output = self.init("192.0.2.10", "--public-host", name)
                self.assertEqual(2, code)
                self.assertIn("MW_PUBLIC_HOST", output)
                self.assertFalse((self.directory / ".env").exists())
        self.assertEqual(0, self.init("192.0.2.10", "--public-host", "fleet.example.test")[0])
        self.assertEqual("fleet.example.test", self.server()["MW_PUBLIC_HOST"])

    def test_the_public_name_can_be_added_later_but_not_replaced(self):
        self.init()
        before = self.server()
        for name, expected in (("fleet.example.test", 0), ("fleet.example.test", 0), ("other.example.test", 2)):
            with self.subTest(name=name, expected=expected):
                self.assertEqual(expected, self.run_command("init", "--public-host", name)[0])
                self.assertEqual({**before, "MW_PUBLIC_HOST": "fleet.example.test"}, dict(self.server()))

    def test_an_unknown_kind_of_value_is_an_error_not_an_empty_secret(self):
        self.example.write_text(EXAMPLE + "MW_OTHER_PASSWORD= # generate:uuid\n", encoding="utf-8")
        code, output = self.init()
        self.assertEqual(2, code)
        self.assertIn("MW_OTHER_PASSWORD", output)
        self.assertFalse((self.directory / ".env").exists())

    def test_the_first_run_names_every_argument_it_misses(self):
        for arguments, missing in (((), "--host-type、--advertise-host、--env"), (("--host-type", "linux", "--env", "github-test"), "--advertise-host")):
            with self.subTest(missing=missing):
                code, output = self.run_command("init", *arguments)
                self.assertEqual(2, code)
                self.assertRegex(output, re.escape(missing) + r"$")
                self.assertFalse((self.directory / ".env").exists())

    def test_a_later_run_needs_no_arguments(self):
        self.init()
        before = (self.directory / ".env").read_bytes()
        for arguments in ((), ("--env", "github-test"), ("--advertise-host", "192.0.2.10", "--data-root", self.root / "data")):
            with self.subTest(arguments=arguments):
                code, output = self.run_command("init", *arguments)
                self.assertEqual(0, code, output)
                self.assertIn("没有变化", output)
                self.assertEqual(before, (self.directory / ".env").read_bytes())
        self.edit(MW_REDIS_PASSWORD="")
        self.assertEqual(0, self.run_command("init")[0])
        self.assertEqual(32, len(self.server()["MW_REDIS_PASSWORD"]))

    def test_a_later_run_follows_the_example_of_the_recorded_host_type(self):
        (self.directory / "hosts" / "nas.env.example").write_text(EXAMPLE.replace("=linux", "=nas"), encoding="utf-8")
        self.assertEqual(0, self.run_command("init", "--host-type", "nas", "--advertise-host", "192.0.2.10", "--env", "github-test")[0])
        for kind in ("linux", "nas"):
            path = self.directory / "hosts" / (kind + ".env.example")
            path.write_text(path.read_text(encoding="utf-8") + "MW_NEW_PORT={}\n".format({"linux": 1111, "nas": 2222}[kind]), encoding="utf-8")
        self.assertEqual(0, self.run_command("init")[0])
        self.assertEqual(("nas", "2222"), (self.server()["MW_HOST_TYPE"], self.server()["MW_NEW_PORT"]))

    def test_a_file_that_does_not_say_its_host_type_asks_for_it(self):
        self.init()
        self.edit(MW_HOST_TYPE="")
        code, output = self.run_command("init")
        self.assertEqual(2, code)
        self.assertIn("--host-type", output)
        self.assertEqual(0, self.run_command("init", "--host-type", "linux")[0])
        self.assertEqual("linux", self.server()["MW_HOST_TYPE"])

    def test_groups_are_filled_in_once_and_compared_by_what_they_mean(self):
        self.init()
        self.assertEqual(0, self.run_command("init", "--profiles", "console,vector")[0])
        self.assertEqual("console,vector", self.server()["MW_PROFILES"])
        before = (self.directory / ".env").read_bytes()
        for same in ("vector, console", "vector,console,vector"):
            with self.subTest(same=same):
                code, output = self.run_command("init", "--profiles", same)
                self.assertEqual(0, code, output)
                self.assertEqual(before, (self.directory / ".env").read_bytes())
        for other in ("vector", "", "all"):
            with self.subTest(other=other):
                code, output = self.run_command("init", "--profiles", other)
                self.assertEqual(2, code)
                self.assertIn("MW_PROFILES", output)
                self.assertEqual(before, (self.directory / ".env").read_bytes())

    def test_an_unknown_group_is_refused_before_anything_is_written(self):
        code, output = self.run_command("init", "--host-type", "linux", "--advertise-host", "192.0.2.10", "--env", "github-test",
                                        "--profiles", "vector,vektor")
        self.assertEqual(2, code)
        for word in ("vektor", "vector、console", "all"):
            self.assertIn(word, output)
        self.assertFalse((self.directory / ".env").exists())

    def test_a_group_that_needs_another_one_names_it(self):
        """Kibana 只是日志库的界面：单开它，Compose 会说依赖的服务没有定义，看不出要改哪里。"""
        for given, named in (("kibana", "kibana 要和 monitoring 一起开"), ("engine", "engine 要和 vector、graph、ai 一起开"),
                             ("engine,ai,vector", "engine 要和 graph 一起开")):
            with self.subTest(given=given):
                code, output = self.run_command("init", "--host-type", "linux", "--advertise-host", "192.0.2.10", "--env", "github-test",
                                                "--profiles", given)
                self.assertEqual(2, code)
                self.assertIn(named, output)
                self.assertFalse((self.directory / ".env").exists())
        self.assertEqual(["monitoring", "kibana"], bootstrap.chosen_groups("kibana, monitoring"))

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

    def test_a_group_that_is_off_does_not_occupy_its_ports(self):
        """升级时补进旧 .env 的缺省端口，可能正好是别处改用了的那个：没开的分组不占端口，开了再报。"""
        self.edit(MW_QDRANT_PORT="5432")
        self.assertEqual(0, self.run_command("env-file", "--env", "github-test")[0])
        self.edit(MW_PROFILES="vector")
        code, output = self.run_command("env-file", "--env", "github-test")
        self.assertEqual(3, code)
        self.assertIn("MW_POSTGRES_PORT、MW_QDRANT_PORT", output)

    def test_ports_on_a_single_address_have_to_say_how_containers_reach_the_public_name(self):
        """容器缺省走 Docker 网关连公开域名，端口只开在一个地址上时那条路不通：OpenBao 取不到 Keycloak 的公钥，要到配置它时才失败。"""
        for name, bound, address, expected in (("fleet.example.test", "192.0.2.10", "", 2), ("fleet.example.test", "192.0.2.10", "192.0.2.10", 0),
                                               ("fleet.example.test", "0.0.0.0", "", 0), ("fleet.example.test", "", "", 0), ("", "192.0.2.10", "", 0)):
            self.edit(MW_PUBLIC_HOST=name, MW_BIND_ADDRESS=bound, MW_PUBLIC_HOST_ADDRESS=address)
            with self.subTest(name=name, bound=bound, address=address):
                code, output = self.run_command("env-file", "--env", "github-test")
                self.assertEqual(expected, code, output)
                self.assertEqual(bool(expected), "MW_PUBLIC_HOST_ADDRESS" in output)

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
        for name, value in (("POLL_SECONDS", 0.01), ("PULL_PAUSES", (0, 0))):
            waiting = mock.patch.object(bootstrap, name, value)
            waiting.start()
            self.addCleanup(waiting.stop)

    def write_lock(self, images):
        (self.directory / "images.lock").write_text(json.dumps({"version": 1, "images": images}), encoding="utf-8")

    def docker(self, *rounds, **state):
        """定下假 docker 的应答，并把调用记录清空。"""
        defaults = {"compose": "2.39.1", "daemon": True, "skew": 0, "config": 0, "create": 0, "up": [0], "hang": 0, "exec": {},
                    "save_platform": True, "secret": self.server()["MW_REDIS_PASSWORD"], "rounds": list(rounds) or [HEALTHY],
                    "layout": "classic", "configs": {name: config_text(name) for name in (POSTGRES, KEYCLOAK)}, "extra": [],
                    "inspect": {}, "said": {}, "started": "", "architecture": "x86_64", "others": "", "published": [], "broken": [], "refused": ""}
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

    def test_upstream_keys_still_missing_are_named_once_everything_is_up(self):
        """没有上游密钥，模型网关照样起得来，只是一个模型都没有；这里不说，要到第一次对话才发现。"""
        for groups, qwen, named in (("ai", "", ["MW_QWEN_API_KEY", "MW_DEEPSEEK_API_KEY"]),
                                    ("ai", "upstream-key-0123", ["MW_DEEPSEEK_API_KEY"]), ("vector", "", [])):
            with self.subTest(groups=groups, qwen=bool(qwen)):
                self.edit(MW_PROFILES=groups, MW_QWEN_API_KEY=qwen)
                self.docker()
                code, output = self.run_command("up")
                self.assertEqual(0, code, output)
                self.assertEqual(named, re.findall(r"MW_[A-Z]+_API_KEY", output))

    def test_a_failed_task_stops_the_wait_and_leaves_a_masked_log(self):
        self.docker({"tls-init": task(code=3), "postgres": container(health="starting"), "keycloak": None})
        code, output = self.run_command("up")
        self.assertEqual(4, code)
        # 一次性任务停下之前说的最后一句就是原因，不用去翻日志。
        self.assertIn("tls-init：失败，退出码 3：*** in the log of tls-init", output)
        self.assertIn("--no-log-prefix", self.calls("logs")[0]["words"])
        log = self.directory / "last-up-failure.log"
        self.assertEqual(0o600, log.stat().st_mode & 0o777)
        text = log.read_text(encoding="utf-8")
        self.assertIn("*** in the log of tls-init", text)
        self.assertNotIn(self.server()["MW_REDIS_PASSWORD"], text)

    def test_what_would_not_work_is_found_before_any_container_is_touched(self):
        """建容器那一步会先停掉配置变了的旧容器。到那时才发现证书用不了，登录页与 OpenBao 已经停了，新的又起不来。"""
        for task in ("prepare", "tls-init"):
            with self.subTest(task=task):
                self.docker(exec={task: 1}, said={task: task + "：用不了，原因在这里\n"})
                code, output = self.run_command("up")
                self.assertEqual(4, code)
                self.assertIn(task + "：用不了，原因在这里", output)
                self.assertNotIn("complained", output)
                self.assertEqual([], self.calls("up"))
                self.assertIn("complained about ***", (self.directory / "last-up-failure.log").read_text(encoding="utf-8"))
        # 镜像拉不下来这类，任务自己来不及说：给最后一行。
        self.docker(exec={"prepare": 1})
        self.assertIn("prepare：complained about ***", self.run_command("up")[1])

    def test_both_tasks_run_on_their_own_first_and_what_they_warn_about_is_shown(self):
        self.docker(said={"tls-init": "tls-init：正在用的正式证书过期了\n"})
        code, output = self.run_command("up")
        self.assertEqual(0, code, output)
        self.assertIn("tls-init：正在用的正式证书过期了", output)
        self.assertNotIn("complained", output)
        self.assertEqual([["run", "--rm", "-T", "--no-deps", "prepare"], ["run", "--rm", "-T", "--no-deps", "tls-init"],
                          ["up", "--no-start", "--quiet-pull"], ["up", "-d", "--quiet-pull"]],
                         [call["words"][call["words"].index(word):] for call in self.calls("--project-name")
                          for word in ("run", "up") if word in call["words"]])

    def test_object_storage_starts_again_when_the_names_in_its_certificates_changed(self):
        """它自己重读时不收少了名字的证书，会一直用着旧的。tls-init 只在名字变了时重写那个文件，比容器新就是还没换上；续期、没开、没在跑的都不用停。"""
        names = self.root / "data/public/rustfs-names.txt"
        names.parent.mkdir(parents=True)
        names.write_text("rustfs_cert.pem\n", encoding="utf-8")
        os.utime(names, (1800000000, 1800000000))  # 2027-01-15 08:00:00 UTC
        storage = dict(HEALTHY, rustfs=container())
        for rounds, started, stopped in ((storage, "2027-01-15T07:59:59.500000000Z", 1), (storage, "2027-01-15T08:00:01.000000001Z", 0),
                                         (storage, "", 0), (HEALTHY, "2027-01-15T07:59:59.500000000Z", 0)):
            with self.subTest(started=started, storage="rustfs" in rounds):
                self.docker(rounds, started=started)
                code, output = self.run_command("up")
                self.assertEqual(0, code, output)
                self.assertEqual(stopped, output.count("对象存储的证书换了名字"))
                order = [word for call in self.calls("--project-name") for word in ("tls-init", "stop", "--no-start") if word in call["words"]]
                self.assertEqual(["tls-init", *["stop"] * stopped, "--no-start"], order)
                self.assertEqual(stopped, len(self.calls("stop", "rustfs")))
        names.unlink()  # 看不到它，就说清楚要自己来
        self.docker(storage, started="2027-01-15T07:59:59.500000000Z")
        code, output = self.run_command("up")
        self.assertEqual((0, []), (code, self.calls("stop")))
        self.assertIn("rustfs-names.txt", output)

    def test_a_service_without_a_health_check_is_never_ready(self):
        self.docker(dict(HEALTHY, postgres=container(health="")))
        code, output = self.run_command("up")
        self.assertEqual(4, code)
        self.assertIn("postgres：没有健康检查", output)

    def test_a_service_without_a_shell_is_asked_through_its_neighbour(self):
        """Collector 的镜像里没有外壳，做不了健康检查，借旁边的容器问它。没有应答是还没好，不是失败，要接着等。"""
        rows = dict(HEALTHY, jaeger=container(), collector=container(health=""))
        self.docker(rows, exec={"jaeger": 1})
        code, output = self.run_command("up", "--timeout", "1")
        self.assertEqual(4, code)
        self.assertIn("collector：running，没有应答", output)
        self.docker(rows)
        self.assertEqual(0, self.run_command("up")[0])
        words, = [call["words"][call["words"].index("exec"):] for call in self.calls("exec")]
        self.assertEqual(["exec", "-T", "jaeger", "wget", "-q", "-T", "5", "-O", "/dev/null", "http://collector:13133/"], words)
        # 没在跑的不用问，照它自己的状态报。
        self.docker(dict(rows, collector=container(state="restarting", health="")))
        self.assertIn("collector：restarting", self.run_command("up", "--timeout", "1")[1])
        self.assertEqual([], self.calls("exec"))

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

    def test_a_port_that_is_taken_is_named(self):
        """服务器上原来就有别的程序占着 443，很平常。只说没有起来，人要去翻日志才知道是哪个端口。"""
        waiting = {"tls-init": task(), "postgres": container(), "keycloak": container(KEYCLOAK, state="created", health="")}
        for refused in ("Error response from daemon: failed to bind host port 0.0.0.0:8443/tcp: address already in use\n",
                        "Error response from daemon: Bind for 0.0.0.0:8443 failed: port is already allocated\n"):
            with self.subTest(refused=refused):
                self.docker(waiting, up=[1], refused=refused)
                code, output = self.run_command("up")
                self.assertEqual(4, code)
                self.assertIn(refused.strip(), output)
                self.assertIn("README.adjust.md", output)
        self.docker(waiting, up=[1])  # 别的原因也说出来，但不往端口上猜
        output = self.run_command("up")[1]
        self.assertIn("连续 3 次没有成功：starting with ***", output)
        self.assertNotIn("端口", output)

    def test_an_image_that_cannot_be_pulled_stops_before_starting(self):
        self.docker(create=1)
        self.assertEqual(4, self.run_command("up")[0])
        self.assertEqual((3, []), (len(self.calls("up", "--no-start")), self.calls("up", "-d")))

    def test_a_download_that_broke_off_is_taken_up_again(self):
        """一个镜像就有几百 MB，中途断一次很平常，新的 Docker 断了不会自己再试。任务自己说得出原因的不是断了，不再跑一遍。"""
        for words in (["run", "--rm"], ["up", "--no-start"]):
            with self.subTest(words=words):
                self.docker(broken=[[words, 2]])
                code, output = self.run_command("up")
                self.assertEqual(0, code, output)
                self.assertEqual(2, output.count("秒后再试：failed to copy: EOF"))
        self.docker(exec={"prepare": 1}, said={"prepare": "prepare：用不了\n"})
        self.assertEqual(4, self.run_command("up")[0])
        self.assertEqual(1, len(self.calls("run", "--rm")))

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

    def test_a_group_without_an_image_for_this_machine_is_refused_before_anything_starts(self):
        """引擎与 OCR 只有 x86_64 的镜像。别的机器上不拦，要到起它们那一步才失败，报的又是 exec format error。"""
        for architecture, groups, expected in (("aarch64", "all", 3), ("aarch64", "vector,graph,ai,engine", 3),
                                               ("aarch64", "vector,graph,ai", 0), ("x86_64", "all", 0)):
            with self.subTest(architecture=architecture, groups=groups):
                self.edit(MW_PROFILES=groups)
                self.docker(architecture=architecture)
                code, output = self.run_command("up")
                self.assertEqual(expected, code, output)
                if expected:
                    for word in ("engine", "linux/amd64", "linux/arm64", "MW_PROFILES"):
                        self.assertIn(word, output)
                    self.assertEqual([], self.calls("up"))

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

    def groups(self, command="status"):
        """跑一条命令，返回它每次调 Compose 都带着的分组。"""
        self.docker()
        code, output = self.run_command(command)
        self.assertEqual(0, code, output)
        found = {tuple(call["words"][index + 1] for index, word in enumerate(call["words"]) if word == "--profile")
                 for call in self.calls("--project-name")}
        self.assertEqual(1, len(found))
        return found.pop()

    def test_all_stands_for_every_group(self):
        """engine 与 web 的容器在服务目录里，这份 compose.yaml 没有它们：不交给 Compose。"""
        self.assertEqual((), self.groups())
        self.edit(MW_PROFILES="all")
        self.assertEqual(tuple(group for group in bootstrap.GROUPS if group not in ("engine", "web")), self.groups())
        self.assertLessEqual({"engine", "web"}, set(bootstrap.GROUPS))
        self.edit(MW_PROFILES="console")
        self.assertEqual(("console",), self.groups())

    def test_a_misspelled_group_stops_every_command(self):
        """Compose 对不认识的分组一声不吭，只起核心服务。内部的分组也不许手写：没有凭据时它起不来。"""
        for raw, wrong in (("vector,vektor", "vektor"), ("identity", "identity")):
            self.edit(MW_PROFILES=raw)
            for command in (("up",), ("status",), ("down",), ("env-file", "--env", "github-test"), ("init",)):
                with self.subTest(raw=raw, command=command[0]):
                    code, output = self.run_command(*command)
                    self.assertEqual(2, code)
                    self.assertIn(wrong, output)
        self.assertEqual([], self.calls())

    def test_a_group_whose_private_values_are_missing_points_at_init(self):
        """.env 是旧版本生成的、又开了新分组：容器会拿着空口令起来，要先停下。init 补上以后就能起。"""
        original = (self.directory / ".env").read_bytes()
        for group, keys in bootstrap.GROUP_KEYS.items():
            with self.subTest(group=group):
                (self.directory / ".env").write_bytes(original)
                self.edit(MW_PROFILES=",".join((*provision.GROUP_NEEDS.get(group, ()), group)), **{keys[-1]: ""})
                self.docker()
                code, output = self.run_command("up")
                self.assertEqual((2, []), (code, self.calls()), output)
                self.assertIn(keys[-1], output)
                self.assertIn("bootstrap.py init", output)
                self.assertEqual(0, self.run_command("init")[0])
                self.assertEqual(0, self.run_command("up")[0])
        # 没开的分组缺什么都不管。
        (self.directory / ".env").write_bytes(original)
        self.edit(MW_NEO4J_PASSWORD="")
        self.assertEqual(0, self.run_command("up")[0])

    def test_the_certificate_agent_comes_along_once_it_is_enrolled(self):
        """登记时先在旁边写齐再改成这个目录名，所以只看目录；登记之前带上它，整套 up 会因为它起不来而失败。"""
        self.edit(MW_PROFILES="vector")
        (self.root / "data" / "agents" / ".openbao.part").mkdir(parents=True)
        self.assertEqual(("vector",), self.groups())
        (self.root / "data" / "agents" / "openbao").mkdir()
        for command in ("status", "up", "down"):
            with self.subTest(command=command):
                self.assertEqual(("vector", "identity"), self.groups(command))

    def test_prometheus_comes_along_with_an_agent_of_its_own(self):
        """它抓服务要带客户端证书，由自己的代理签。没登记不带它；没开监控，登记过也不带。"""
        (self.root / "data" / "agents" / "openbao").mkdir(parents=True)
        self.edit(MW_PROFILES="monitoring")
        self.assertEqual(("monitoring", "identity"), self.groups())
        (self.root / "data" / "agents" / "prometheus").mkdir()
        self.assertEqual(("monitoring", "identity", "monitoring-identity"), self.groups())
        self.edit(MW_PROFILES="vector")
        self.assertEqual(("vector", "identity"), self.groups())

    def test_agents_that_are_not_enrolled_are_named(self):
        """没登记的代理和要它的 Prometheus 都不在这一套里，别的容器又都健康：不说，就以为监控已经看着了。只提醒，不算没起来。"""
        agents = self.root / "data" / "agents"
        for groups, enrolled, missing in (("", None, ["openbao"]), ("monitoring", None, ["openbao", "prometheus"]),
                                          ("monitoring", "openbao", ["prometheus"]), ("vector", None, []),
                                          ("all", "prometheus", ["rag-engine"]), ("all", "rag-engine", [])):
            if enrolled:
                (agents / enrolled).mkdir(parents=True)
            self.edit(MW_PROFILES=groups)
            for command in ("up", "status"):
                self.docker()
                code, output = self.run_command(command)
                with self.subTest(groups=groups, enrolled=enrolled, command=command):
                    self.assertEqual(0, code, output)
                    self.assertEqual(missing, re.findall(r"证书代理 ([\w-]+) 还没有登记", output))
                    self.assertEqual(bool(missing), "README.identity.md" in output)
            self.docker()
            with self.subTest(groups=groups, enrolled=enrolled, command="up --skip-identity"):
                self.assertNotIn("还没有登记", self.run_command("up", "--skip-identity")[1])
            self.docker()
            document = json.loads(self.run_command("status", "--json")[1])
            with self.subTest(groups=groups, enrolled=enrolled, command="status --json"):
                self.assertEqual((True, [], len(missing)), (document["ok"], document["problems"], len(document.get("notes", ()))))
        self.assertEqual({agent for _, agent, _ in bootstrap.IDENTITY_GROUPS} | set(filter(None, provision.SERVICE_GROUPS.values())), set(bootstrap.WITHOUT_AGENT))

    def test_up_can_leave_the_certificate_agents_out(self):
        """登记之前的那次 up 不带它们：凭据失效时它们起不来，不能挡住后面重新登记的那一步。"""
        self.edit(MW_PROFILES="vector")
        (self.root / "data" / "agents" / "openbao").mkdir(parents=True)
        self.docker()
        self.assertEqual(0, self.run_command("up", "--skip-identity")[0])
        self.assertEqual([], self.calls("--profile", "identity"))
        self.assertTrue(self.calls("--profile", "vector"))

    @unittest.skipIf(os.geteuid() == 0, "root 不受目录权限限制")
    def test_an_agent_directory_that_cannot_be_looked_at_is_not_taken_for_missing(self):
        agents = self.root / "data" / "agents"
        (agents / "openbao").mkdir(parents=True)
        agents.chmod(0)
        self.addCleanup(agents.chmod, 0o755)
        code, output = self.run_command("up")
        self.assertEqual(2, code)
        self.assertIn(str(agents / "openbao"), output)
        self.assertEqual([], self.calls())

    def test_the_docker_command_can_be_set_from_outside(self):
        """安装镜像里没有 sudo，nas 样例的 MW_DOCKER 却带着它。"""
        command = self.server()["MW_DOCKER"]
        self.edit(MW_DOCKER="/does/not/exist/docker")
        with mock.patch.dict(os.environ, {"FLEET_DOCKER": command}):
            self.assertEqual(0, self.run_command("status")[0])
        with mock.patch.dict(os.environ, {"FLEET_DOCKER": ""}):
            self.assertEqual(3, self.run_command("status")[0])

    def test_down_keeps_the_data(self):
        self.assertEqual(0, self.run_command("down")[0])
        call, = self.calls("down")
        self.assertEqual("down", call["words"][-1])

    def test_the_daemon_clock_is_read_with_nanoseconds_and_offsets(self):
        self.assertAlmostEqual(bootstrap._timestamp("2026-12-25T00:00:00.123456789Z"),
                               bootstrap._timestamp("2026-12-25T08:00:00.123456789+08:00"), places=3)


class CheckTests(DockerCase):
    """容器健康不等于能用：核心服务与每个开了的分组各跑一次自己的核对脚本。"""

    # 没有挂 init/ 的那几个容器，脚本的内容是当参数带进去的。
    CORE = [["run", "--rm", "-T", "--no-deps", "--entrypoint", "sh", "postgres-init", "/fleet-init/postgres/check.sh"],
            ["exec", "-T", "redis", "sh", "-c", "echo 'redis: 能用'\n"],
            ["run", "--rm", "-T", "--no-deps", "--entrypoint", "sh", "rocketmq-init", "/fleet-init/rocketmq/check.sh"]]
    GROUPS = [["exec", "-T", "qdrant", "bash", "-c", "echo 'qdrant: 能用'\n"],
              ["exec", "-T", "rocketmq-dashboard", "bash", "-c", "echo 'console: 能用'\n"],
              ["exec", "--user", "0:0", "-T", "neo4j", "sh", "/fleet-init/neo4j/check.sh"],
              ["run", "--rm", "-T", "--no-deps", "rustfs-init", "check"],
              ["run", "--rm", "-T", "--no-deps", "elasticsearch-init", "check"],
              ["run", "--rm", "-T", "--no-deps", "--entrypoint", "sh", "elasticsearch-init", "/fleet-init/observability/check.sh"],
              ["run", "--rm", "-T", "--no-deps", "litellm-init", "check"]]

    def setUp(self):
        super().setUp()
        for name in ("redis", "qdrant", "console"):
            script = self.directory / "init" / name / "check.sh"
            script.parent.mkdir(parents=True)
            script.write_text(f"echo '{name}: 能用'\n", encoding="utf-8")

    def check(self, groups, **state):
        """返回 (退出码, 输出, 依次跑的核对命令)。"""
        self.edit(MW_PROFILES=groups)
        self.docker(**state)
        code, output = self.run_command("check")
        commands = [call["words"][call["words"].index(word):] for call in self.calls("--project-name")
                    for word in ("exec", "run") if word in call["words"]]
        return code, output, commands

    def test_the_core_and_every_group_that_is_on_are_checked(self):
        code, output, commands = self.check("all")
        self.assertEqual((0, self.CORE + self.GROUPS), (code, commands), output)
        self.assertIn("对象存储：checked rustfs-init with ***", output)
        self.assertEqual((0, self.CORE + self.GROUPS[3:4]), self.check("storage")[::2])
        self.assertEqual((0, self.CORE), self.check("")[::2])

    def test_one_failure_does_not_hide_the_others(self):
        code, output, commands = self.check("all", exec={"neo4j": 1, "elasticsearch-init": 1})
        self.assertEqual((1, self.CORE + self.GROUPS), (code, commands))
        for word in ("图库：没有通过，complained about ***", "对象存储：checked", "日志库：没有通过", "监控：没有通过"):
            self.assertIn(word, output)
        log = self.directory / "last-check-failure.log"
        self.assertEqual(0o600, log.stat().st_mode & 0o777)
        self.assertEqual(3, log.read_text(encoding="utf-8").count("complained about ***"))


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

    def test_the_model_gateway_gives_its_keys_and_takes_them_back(self):
        """开了分组 ai，模型的地址、密钥与名字都由网关给；关掉以后退回缺省，不让服务指着没在跑的网关。"""
        command = ("env-file", "--env", "github-test")
        self.run_command(*command, "--set", "GITHUB_GOOGLE_API_KEY=own-google-key")
        before = self.environment()
        self.edit(MW_PROFILES="ai")
        code, output = self.run_command(*command)
        self.assertEqual(0, code, output)
        opened, secret = self.environment(), self.server()["MW_LITELLM_AGENT_SECRET"]
        self.assertEqual(("http://192.0.2.10:4000/v1", "sk-" + secret, "deepseek-v4-flash"),
                         tuple(opened["GITHUB_DEEPSEEK_" + name] for name in ("BASE_URL", "API_KEY", "MODEL")))
        self.assertIn("没有变化", self.run_command(*command)[1])
        code, output = self.run_command(*command, "--set", "GITHUB_QWEN_BASE_URL=https://own.example/v1")
        self.assertEqual(2, code)
        self.assertIn("GITHUB_QWEN_BASE_URL", output)
        self.assertEqual(opened, self.environment())
        self.edit(MW_PROFILES="")
        self.assertEqual(0, self.run_command(*command)[0])
        self.assertEqual(before, self.environment())

    def test_a_key_typed_while_closing_the_model_gateway_is_kept_and_named(self):
        """新填的密钥留着，地址退回官方的：不然它会发到关掉的网关去。"""
        command = ("env-file", "--env", "github-test")
        self.edit(MW_PROFILES="ai")
        self.run_command(*command)
        path = self.directory / "env" / "github-test.env"
        text = re.sub(r"(?m)^GITHUB_QWEN_API_KEY=.*$", "GITHUB_QWEN_API_KEY=own-upstream-key", path.read_text(encoding="utf-8"))
        provision.write_private(path, text)
        self.edit(MW_PROFILES="")
        code, output = self.run_command(*command)
        self.assertEqual(0, code, output)
        values = self.environment()
        self.assertEqual(("own-upstream-key", "https://dashscope.aliyuncs.com/compatible-mode/v1", ""),
                         tuple(values["GITHUB_" + name] for name in ("QWEN_API_KEY", "QWEN_BASE_URL", "DEEPSEEK_API_KEY")))
        self.assertEqual([["GITHUB_QWEN_API_KEY"]], [re.findall(r"GITHUB_\w+", line) for line in output.splitlines() if "留着" in line])
        self.assertNotIn("own-upstream-key", output)
        self.assertNotIn("留着", self.run_command(*command)[1])

    def test_opening_the_model_gateway_never_drops_a_key_typed_by_hand(self):
        """MW_PROFILES 写成 all 的老环境，升级以后一重跑就会打开它。"""
        command = ("env-file", "--env", "github-test")
        self.run_command(*command, "--set", "GITHUB_QWEN_API_KEY=own-upstream-key")
        before = self.environment()
        self.edit(MW_PROFILES="ai")
        code, output = self.run_command(*command)
        self.assertEqual(2, code, output)
        self.assertIn("MW_QWEN_API_KEY", output)
        self.assertNotIn("own-upstream-key", output)
        self.assertEqual(before, self.environment())
        self.edit(MW_QWEN_API_KEY="own-upstream-key")
        code, output = self.run_command(*command)
        self.assertEqual(0, code, output)
        self.assertEqual("sk-" + self.server()["MW_LITELLM_AGENT_SECRET"], self.environment()["GITHUB_QWEN_API_KEY"])

    def test_opening_the_admin_web_takes_over_the_address_people_open(self):
        """手填过别的入口就先停下，一个字不改；清空以后再跑，就换成后台的地址。"""
        command, path = ("env-file", "--env", "github-test"), self.directory / "env" / "github-test.env"
        self.run_command(*command, "--set", "GITHUB_GATEWAY_PUBLIC_URL=https://app.example.test")
        before = self.environment()
        self.edit(MW_PROFILES="web")
        code, output = self.run_command(*command)
        self.assertEqual((2, before), (code, self.environment()), output)
        self.assertIn("GITHUB_GATEWAY_PUBLIC_URL", output)
        provision.write_private(path, path.read_text(encoding="utf-8").replace("=https://app.example.test\n", "=\n"))
        code, output = self.run_command(*command)
        self.assertEqual(0, code, output)
        self.assertEqual({"https://192.0.2.10:10443"}, {self.environment()[key] for key in (
            "GITHUB_ADMIN_WEB_URL", "GITHUB_GATEWAY_PUBLIC_URL", "GITHUB_ADMIN_WEB_ORIGINS")})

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

    def test_a_group_opened_since_the_file_was_written_is_noticed(self):
        """只改了 .env 没跑 env-file：服务还指着以前的模型地址。"""
        self.edit(MW_PROFILES="ai")
        code, output, _ = self.provision()
        self.assertEqual(2, code)
        self.assertIn("GITHUB_QWEN_BASE_URL", output)

    def test_a_file_written_before_a_derived_key_existed_is_not_another_servers_file(self):
        """派生键以后还会加。缺的那个键现在算出来也是空的，就不算对不上。"""
        lines = self.path.read_text(encoding="utf-8").splitlines()
        kept = [line for line in lines if not line.startswith("GITHUB_RUSTFS_URL=")]
        self.assertEqual(1, len(lines) - len(kept))
        provision.write_private(self.path, "\n".join(kept) + "\n")
        code, output, _ = self.provision()
        self.assertEqual(0, code, output)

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

    def test_saving_goes_on_after_a_download_that_broke_off(self):
        self.docker(broken=[[["pull"], 2]])
        code, output, _ = self.save()
        self.assertEqual(0, code, output)
        self.docker(broken=[[["pull"], 3]])
        code, output, _ = self.save()
        self.assertEqual((1, 3), (code, len(self.calls("pull"))))
        self.assertIn("拉取 postgres:18.7 没有成功：failed to copy: EOF", output)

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

    def test_one_archive_that_is_wrong_keeps_the_others_out_too(self):
        """核对完全部的包才开始导入：不对的排在后面时，前面的也不先换掉。"""
        out = self.save()[2]
        changed = json.loads(json.dumps(LOCK))
        changed[KEYCLOAK]["platforms"]["linux/amd64"]["config"] = digest("something else")
        self.write_lock(changed)
        self.docker()
        self.assertIn(KEYCLOAK, self.refused(out))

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

    def rewrite(self, archive, change):
        """把镜像包里的文件读出来交给 change 改，再写回去。"""
        with tarfile.open(str(archive)) as source:
            members = {member.name: source.extractfile(member).read() for member in source.getmembers() if member.isfile()}
        change(members)
        with tarfile.open(str(archive), "w") as target:
            for name, data in members.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                target.addfile(info, io.BytesIO(data))

    def refused(self, out):
        """这个目录里的包导入不了：没有调 docker load，也没有写出让 Compose 用导入镜像的文件。"""
        code, output = self.run_command("images", "load", "--from", out)
        self.assertEqual(1, code, output)
        self.assertEqual([], self.calls("load"))
        self.assertFalse((self.directory / "compose.images.yaml").exists())
        return output

    def test_every_layout_docker_save_writes_is_accepted(self):
        """Docker 25 以前的包只有 manifest.json；25 起多一份 index.json；containerd 镜像存储存出来的，index.json 指着
        多架构索引，里面别的平台不在包里，还带着构建证明；28 起带 --platform 存出来的，index.json 直接指着这个平台的清单，
        构建证明跟在它后面。"""
        for layout in ("legacy", "classic", "containerd", "platform"):
            with self.subTest(layout=layout):
                self.docker(layout=layout)
                code, output, out = self.save()
                self.assertEqual(0, code, output)
                with tarfile.open(str(out / "postgres_18.7.tar")) as archive:
                    self.assertEqual(layout != "legacy", "index.json" in archive.getnames())
                code, output = self.run_command("images", "load", "--from", out)
                self.assertEqual(0, code, output)
                self.assertEqual(2, len(self.calls("load")))

    def test_an_index_that_points_at_another_image_is_not_loaded(self):
        """经典存储的 docker load 看 manifest.json，containerd 镜像存储的看 index.json。只核对前一份，
        包就能让它指着锁定的镜像、让 index.json 指着别的。"""
        out = self.save()[2]

        def change(members):
            index = json.loads(members["index.json"].decode("utf-8"))
            index["manifests"][0].update(another_image(members))
            members["index.json"] = json.dumps(index).encode("utf-8")
        self.rewrite(out / "postgres_18.7.tar", change)
        self.docker()
        self.assertIn("没有导入", self.refused(out))

    def test_an_index_that_carries_one_more_image_for_this_machine_is_not_loaded(self):
        """多架构索引里除了锁定的那份，又放了一份同平台的清单：拿哪一份起容器，要看那台机器上的实现。"""
        self.docker(layout="containerd")
        out = self.save()[2]

        def change(members):
            index = json.loads(members["index.json"].decode("utf-8"))
            inner = json.loads(members["blobs/sha256/" + index["manifests"][0]["digest"].partition(":")[2]].decode("utf-8"))
            inner["manifests"].insert(0, another_image(members, {"architecture": "amd64", "os": "linux"}))
            index["manifests"][0].update(stored(members, inner))
            members["index.json"] = json.dumps(index).encode("utf-8")
        self.rewrite(out / "postgres_18.7.tar", change)
        self.docker(layout="containerd")
        self.refused(out)

    def test_a_manifest_without_a_platform_still_counts_at_the_top_of_the_index(self):
        """构建证明只出现在多架构索引里面；index.json 自己的条目就算写着 unknown 平台也照样核对。"""
        out = self.save()[2]

        def change(members):
            index = json.loads(members["index.json"].decode("utf-8"))
            index["manifests"].append(another_image(members, {"architecture": "unknown", "os": "unknown"}))
            members["index.json"] = json.dumps(index).encode("utf-8")
        self.rewrite(out / "postgres_18.7.tar", change)
        self.docker()
        self.refused(out)

    def test_content_that_does_not_match_its_digest_is_not_loaded(self):
        out = self.save()[2]

        def change(members):
            index = json.loads(members["index.json"].decode("utf-8"))
            members["blobs/sha256/" + index["manifests"][0]["digest"].partition(":")[2]] += b" "
        self.rewrite(out / "postgres_18.7.tar", change)
        self.docker()
        self.refused(out)

    def test_a_second_name_in_the_index_is_not_loaded(self):
        """index.json 里再挂一个名字，导入时会把别的镜像的标签一起改掉。"""
        out = self.save()[2]

        def change(members):
            index = json.loads(members["index.json"].decode("utf-8"))
            index["manifests"].append(dict(index["manifests"][0], annotations={"io.containerd.image.name": "docker.io/library/redis:8"}))
            members["index.json"] = json.dumps(index).encode("utf-8")
        self.rewrite(out / "postgres_18.7.tar", change)
        self.docker()
        self.refused(out)

    def test_a_name_written_another_way_is_still_a_name(self):
        """containerd 的导入不只认 io.containerd.image.name：没有它时拿 org.opencontainers.image.ref.name 当名字，
        以它加点开头的附加名字也算上。哪一种写法挂上的别的名字都不行。"""
        for case, annotations in (("只有 OCI 写法", {"org.opencontainers.image.ref.name": "docker.io/library/redis:8"}),
                                  ("附加名字", {"io.containerd.image.name": "docker.io/library/" + POSTGRES,
                                            "io.containerd.image.name.extra": "docker.io/library/redis:8"})):
            with self.subTest(case=case):
                self.docker()
                out = self.save()[2]

                def change(members, annotations=annotations):
                    index = json.loads(members["index.json"].decode("utf-8"))
                    index["manifests"].append(dict(index["manifests"][0], annotations=annotations))
                    members["index.json"] = json.dumps(index).encode("utf-8")
                self.rewrite(out / "postgres_18.7.tar", change)
                self.docker()
                self.refused(out)

    def evidence_changed(self, change):
        """存一份带构建证明的包（28 起 containerd 镜像存储带 --platform 存出来的写法），把 index.json 里那条构建证明换成
        change(包里的文件, 镜像的条目, 构建证明的条目) 给的。"""
        self.docker(layout="platform")
        code, output, out = self.save()
        self.assertEqual(0, code, output)

        def rewrite(members):
            index = json.loads(members["index.json"].decode("utf-8"))
            index["manifests"][1] = change(members, index["manifests"][0], index["manifests"][1])
            members["index.json"] = json.dumps(index).encode("utf-8")
        self.rewrite(out / "postgres_18.7.tar", rewrite)
        self.docker(layout="platform")
        return out

    def test_build_evidence_is_only_what_points_at_this_image_and_cannot_run(self):
        """构建证明跟在镜像后面、不算镜像。挂了名字的、指着别处的、其实能跑的，都照镜像核对：它们不是锁定的镜像，不导入。"""
        subject = "io.containerd.manifest.subject"
        cases = {
            "带着这个镜像的名字": lambda members, image, evidence: dict(evidence, annotations=dict(
                evidence["annotations"], **{"io.containerd.image.name": image["annotations"]["io.containerd.image.name"]})),
            "带着 OCI 写法的名字": lambda members, image, evidence: dict(evidence, annotations=dict(
                evidence["annotations"], **{"org.opencontainers.image.ref.name": "docker.io/library/" + POSTGRES})),
            "指着别的清单": lambda members, image, evidence: dict(evidence, annotations={subject: "sha256:" + "b" * 64}),
            "其实是能跑的镜像": lambda members, image, evidence: dict(another_image(members), annotations={subject: image["digest"]}),
            "条目写着真实的平台": lambda members, image, evidence: dict(evidence, platform={"architecture": "amd64", "os": "linux"}),
        }
        for case, change in cases.items():
            with self.subTest(case=case):
                self.refused(self.evidence_changed(change))

    def test_a_file_that_appears_twice_is_not_loaded(self):
        """同名的文件出现两次，取哪一份各家实现不一样。"""
        out = self.save()[2]
        archive = out / "postgres_18.7.tar"
        with tarfile.open(str(archive)) as source:
            index = source.extractfile("index.json").read()
        with tarfile.open(str(archive), "a") as target:
            info = tarfile.TarInfo("index.json")
            info.size = len(index)
            target.addfile(info, io.BytesIO(index))
        self.docker()
        self.refused(out)

    def test_another_platform_in_the_bundle_must_be_a_locked_one(self):
        """containerd 镜像存储的 docker save 在 28 以前不能指定平台，会把本机存着的平台都存进去：
        登记在 images.lock 里的可以带着，别的不行，存的时候就报出来。"""
        arm = config_text("the same image for arm64")
        self.docker(layout="containerd", extra=[arm])
        code, output, _ = self.save()
        self.assertEqual(1, code)
        self.assertIn("index.json", output)
        both = json.loads(json.dumps(LOCK))
        for name in (POSTGRES, KEYCLOAK):
            both[name]["platforms"]["linux/arm64"] = {"manifest": digest("arm64 manifest of " + name), "config": digest(arm)}
        self.write_lock(both)
        self.docker(layout="containerd", extra=[arm])
        code, output, out = self.save()
        self.assertEqual(0, code, output)
        self.assertEqual(0, self.run_command("images", "load", "--from", out)[0])

    def test_the_image_under_the_tag_after_loading_must_be_the_one_that_was_checked(self):
        """docker load 之后再读一次：标签下的镜像，层、平台和启动命令都要与包里核对过的那份镜像配置一样。"""
        out = self.save()[2]
        config = json.loads(config_text(POSTGRES))["config"]
        for field, shown in (("RootFS.Layers", {"RootFS": {"Type": "layers", "Layers": [digest("another layer")]}}),
                             ("Architecture", {"Architecture": "arm64"}),
                             ("Config.Entrypoint", {"Config": dict(config, Entrypoint=["/bin/sh"])}),
                             ("Config.Env", {"Config": dict(config, Env=["PATH=/bin", "LD_PRELOAD=/tmp/x.so"])}),
                             ("Config.Healthcheck", {"Config": dict(config, Healthcheck={"Test": ["CMD", "/tmp/x"]})})):
            with self.subTest(field=field):
                self.docker(inspect=shown)
                code, output = self.run_command("images", "load", "--from", out)
                self.assertEqual(1, code, output)
                self.assertIn(field, output)
                self.assertEqual(1, len(self.calls("load")))
                self.assertFalse((self.directory / "compose.images.yaml").exists())
                self.assertFalse((self.directory / "images" / "loaded.json").exists())

    def test_an_empty_value_and_a_missing_one_are_the_same_after_loading(self):
        """镜像配置里的空串与空列表，读回时可能是 null，也可能没有这一项。"""
        out = self.save()[2]
        config = json.loads(config_text(POSTGRES))["config"]
        self.docker(inspect={"Config": {key: value for key, value in config.items() if value}})
        code, output = self.run_command("images", "load", "--from", out)
        self.assertEqual(0, code, output)

    def test_a_link_where_a_checked_file_sits_is_not_loaded(self):
        """解包时，后来的链接会顶掉同一个位置上先前的文件或目录：核对的是一份，Docker 读到的可以是另一份。"""
        for position in ("manifest.json", "blobs"):
            with self.subTest(position=position):
                self.docker()
                out = self.save()[2]
                archive = out / "postgres_18.7.tar"
                with tarfile.open(str(archive)) as source:
                    copy = source.extractfile("manifest.json").read()
                with tarfile.open(str(archive), "a") as target:
                    info = tarfile.TarInfo("elsewhere")
                    info.size = len(copy)
                    target.addfile(info, io.BytesIO(copy))
                    link = tarfile.TarInfo(position)
                    link.type, link.linkname = tarfile.SYMTYPE, "elsewhere"
                    target.addfile(link)
                self.docker()
                self.refused(out)

    def test_a_mismatch_after_loading_turns_the_offline_switch_off(self):
        """导入过一次以后再导入，读回对不上：标签已经指着没核对过的镜像，up 不能再按标签用它。"""
        out = self.save()[2]
        self.assertEqual(0, self.run_command("images", "load", "--from", out)[0])
        self.assertTrue((self.directory / "compose.images.yaml").is_file())
        self.assertTrue((self.directory / "images" / "loaded.json").is_file())
        self.docker(inspect={"Architecture": "arm64"})
        code, output = self.run_command("images", "load", "--from", out)
        self.assertEqual(1, code, output)
        self.assertIn("docker image rm " + POSTGRES, output)
        self.assertFalse((self.directory / "compose.images.yaml").exists())
        self.assertFalse((self.directory / "images" / "loaded.json").exists())

    def test_every_missing_archive_is_named_before_anything_is_loaded(self):
        out, archives = self.save()[2], ("postgres_18.7.tar", "quay.io_keycloak_keycloak_26.8.2.tar")
        for name in archives:
            (out / name).unlink()
            code, output = self.run_command("images", "load", "--from", out)
            self.assertEqual((2, []), (code, self.calls("load")))
        for name in archives:
            self.assertIn(name, output)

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

    def test_a_service_that_came_with_a_newer_version_has_to_be_imported_too(self):
        """新版多了服务，导入的那一批里没有它的镜像：up 会悄悄去网上拉，断网的机器要等很久才报连不上。"""
        self.run_command("images", "load", "--from", self.save()[2])
        newer = COMPOSE + "  redis:\n    image: ${{MW_REDIS_IMAGE:-redis:8@{}}}\n".format(digest("index of redis"))
        (self.directory / "compose.yaml").write_text(newer, encoding="utf-8")
        for command in ("up", "status"):
            self.docker(dict(HEALTHY, redis=container()))
            with self.subTest(command=command):
                code, output = self.run_command(command)
                self.assertEqual(3, code, output)
                self.assertIn("compose.images.yaml 里没有 redis 的镜像", output)
                self.assertIn("images save", output)
                self.assertEqual([], self.calls("up"))
        self.docker()  # 它那个分组没有开
        self.assertEqual(0, self.run_command("up")[0])

    def test_an_image_the_operator_chose_does_not_have_to_be_imported(self):
        self.edit(MW_KEYCLOAK_IMAGE="registry.example.test/keycloak:own")
        self.run_command("images", "load", "--from", self.save()[2])
        self.assertNotIn("keycloak", (self.directory / "compose.images.yaml").read_text(encoding="utf-8"))
        self.docker()
        code, output = self.run_command("up")
        self.assertEqual(0, code, output)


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
                derived = provision.derived_values("github-test", dict(values, MW_PROFILES="all"))
                self.assertEqual("192.0.2.10:" + values["MW_NACOS_PORT"], derived["GITHUB_NACOS_SERVER_ADDR"])
                self.assertEqual([], [key for key, value in derived.items() if not value])

    def test_the_compose_file_needs_nothing_newer_than_the_minimum_version(self):
        text = (MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8")
        # 顶层多一个不认识的键，旧版 Compose 就整份拒绝；name 要 2.3.0，MINIMUM_COMPOSE 就是照它定的。
        top = {key for key in re.findall(r"(?m)^([A-Za-z][\w-]*):", text) if not key.startswith("x-")}
        self.assertLessEqual(top, {"name", "services", "networks", "volumes"})
        self.assertNotRegex(text, r"(?m)^\s+(?:start_interval|required|develop|provider|post_start):")
        self.assertLessEqual({"postgres", "rocketmq-broker"}, set(compose_images(text)))


if __name__ == "__main__":
    unittest.main()
