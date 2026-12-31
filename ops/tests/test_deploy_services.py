"""起 9 个服务、RAG 引擎与管理后台：服务目录的 .env 怎么写、配置变了才重启、没起来怎么报。docker 换成假的命令。"""
import contextlib
import io
import json
import os
import shutil
import subprocess
import sys
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
import deploy_services
import service_images
from test_bootstrap import DockerCase, container, task
from test_services_compose import compose_available

JAVA = ("gateway", "user", "message", "report", "ai", "ai-agent", "ai-memory", "rag", "mcp")
EVERY = "vector,graph,ai,engine,monitoring,web"
IMAGES = {key: f"registry.example.test/fleet/{name}:1.2.0" for key, (name, _) in service_images.IMAGES.items()}


class DeployCase(DockerCase):
    """一个装到“登记身份”为止的工作目录：中间件在 middleware/，服务在 services/。"""

    def setUp(self):
        super().setUp()
        self.services, self.path = self.root / "services", self.root / "services" / ".env"
        self.published, self.public = self.root / "published" / "github-test", self.root / "data" / "public"
        for file in (self.services / "compose.yaml", self.published / "DEFAULT_GROUP" / "a.yaml", self.published / "DEFAULT_GROUP" / "canary.yaml",
                     self.published / "FLEET_SECURITY" / "b.yaml", self.public / "bootstrap-ca.pem", self.public / "trust-bundle.pem"):
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(file.name + "\n")
        self.environment = self.root / "env" / "github-test.env"
        self.assertEqual(0, self.run_command("env-file", "--env", "github-test", "--out", self.environment)[0])
        self.record(IMAGES)
        self.running()

    def record(self, manifest):
        (self.root / "images.env").write_text("".join(f"{key}={image}\n" for key, image in manifest.items()))

    def running(self, *rounds, **state):
        """9 个服务都起来了；rounds 是一轮轮的样子。"""
        self.healthy = {name: container() for name in JAVA}
        self.docker(*(rounds or [self.healthy]), **state)

    def deploy(self):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = deploy_services.main(["--env", "github-test", "--env-file", str(self.environment), "--work-dir", str(self.root)])
        output = out.getvalue() + error.getvalue()
        for value in self.private_values():
            self.assertNotIn(value, output)
        return code, output

    def settings(self):
        """安装程序写的那一段 {键: 值}。"""
        lines = self.path.read_text().splitlines()
        start, = [number for number, line in enumerate(lines) if line.startswith(deploy_services.BEGIN)]
        end, = [number for number, line in enumerate(lines) if line.startswith(deploy_services.END)]
        return dict(line.split("=", 1) for line in lines[start + 1:end])


class SettingsTests(DeployCase):
    def test_every_group_brings_its_own_settings(self):
        self.edit(MW_PROFILES=EVERY, MW_PUBLIC_HOST="fleet.example.test")
        with (self.directory / ".env").open("a") as stream:
            stream.write("MW_TZ=Europe/Berlin\n")
        code, output = self.deploy()
        self.assertEqual(0, code, output)
        data, settings = self.root / "data", self.settings()
        self.assertRegex(settings.pop("FLEET_CONFIG_REVISION"), r"\A[0-9a-f]{16}\Z")
        self.assertEqual({**IMAGES, **{key: str(value) for key, value in {
            "COMPOSE_FILE": "compose.yaml:compose.engine.yaml:compose.web.yaml:compose.monitoring.yaml",
            "FLEET_SERVICE_ENV_DIR": self.root / "service-env" / "compose", "FLEET_IDENTITY_ROOT": self.root / "identity",
            "FLEET_EXTRA_CA_FILE": self.public / "bootstrap-ca.pem", "FLEET_EXTRA_HOST": "fleet.example.test:host-gateway",
            "FLEET_GATEWAY_PUBLISH": "127.0.0.1:7100", "FLEET_WEB_PUBLISH": "10443", "FLEET_WEB_TLS_DIR": data / "tls" / "web",
            "FLEET_RAG_ENGINE_PUBLISH": "18091", "FLEET_RAG_ENGINE_AGENT_DIR": data / "agents" / "rag-engine",
            "FLEET_TRUST_BUNDLE_FILE": self.public / "trust-bundle.pem", "FLEET_LOG_DIR": data / "service-logs",
            "FLEET_MIDDLEWARE_NETWORK": "fleet-test_default", "FLEET_TZ": "Europe/Berlin"}.items()}}, settings)
        self.assertEqual(0o600, self.path.stat().st_mode & 0o777)

    def test_a_server_without_groups_opens_the_gateway_itself(self):
        self.assertEqual(0, self.deploy()[0])
        settings = self.settings()
        self.assertEqual(("compose.yaml", "7100"), (settings["COMPOSE_FILE"], settings["FLEET_GATEWAY_PUBLISH"]))
        self.assertEqual(set(IMAGES) | {"COMPOSE_FILE", "FLEET_SERVICE_ENV_DIR", "FLEET_IDENTITY_ROOT", "FLEET_EXTRA_CA_FILE", "FLEET_GATEWAY_PUBLISH",
                                        "FLEET_CONFIG_REVISION"}, set(settings))

    def test_ports_open_on_the_address_the_middleware_uses(self):
        self.edit(MW_PROFILES=EVERY, MW_BIND_ADDRESS="192.0.2.10", MW_PUBLIC_HOST="fleet.example.test", MW_PUBLIC_HOST_ADDRESS="192.0.2.10")
        self.assertEqual(0, self.deploy()[0])
        settings = self.settings()
        self.assertEqual(("127.0.0.1:7100", "192.0.2.10:10443", "192.0.2.10:18091", "fleet.example.test:192.0.2.10"), tuple(
            settings[key] for key in ("FLEET_GATEWAY_PUBLISH", "FLEET_WEB_PUBLISH", "FLEET_RAG_ENGINE_PUBLISH", "FLEET_EXTRA_HOST")))
        self.edit(MW_PROFILES="")
        self.assertEqual(0, self.deploy()[0])
        self.assertEqual("192.0.2.10:7100", self.settings()["FLEET_GATEWAY_PUBLISH"])

    def test_what_people_wrote_stays_and_wins(self):
        """以前手写过整份 .env 的，一重跑不能把人家的端口、内存换掉。"""
        own = "# 我的\nFLEET_RAG_MEMORY=3g\nexport FLEET_GATEWAY_PUBLISH='127.0.0.1:17100'  # 前面有代理\n"
        self.path.write_text(own)
        code, output = self.deploy()
        self.assertEqual(0, code, output)
        text = self.path.read_text()
        self.assertTrue(text.startswith(own))
        self.assertNotIn("FLEET_GATEWAY_PUBLISH", self.settings())
        named, = [line for line in output.splitlines() if "自己写的" in line]
        self.assertIn("FLEET_GATEWAY_PUBLISH", named)
        self.assertNotIn("FLEET_RAG_MEMORY", named)
        self.assertEqual((0, text), (self.deploy()[0], self.path.read_text()))
        # 写在后面的也一样；换了镜像只动安装程序那一段。
        self.path.write_text(text + "FLEET_USER_IMAGE=own/user:9\n")
        self.record({**IMAGES, "FLEET_MCP_IMAGE": "registry.example.test/fleet/mcp:1.3.0"})
        self.assertEqual(0, self.deploy()[0])
        self.assertEqual((own, "FLEET_USER_IMAGE=own/user:9\n"), (self.path.read_text()[:len(own)], self.path.read_text()[-28:]))
        self.assertEqual(("registry.example.test/fleet/mcp:1.3.0", False), (self.settings()["FLEET_MCP_IMAGE"], "FLEET_USER_IMAGE" in self.settings()))

    def test_a_compose_file_of_ones_own_has_to_carry_the_open_groups(self):
        """缺了那一份，引擎、后台就没有起，网关却已经照“前面有后台”配好了。"""
        self.edit(MW_PROFILES=EVERY)
        for own, missing in (("compose.yaml:compose.monitoring.yaml", ["compose.engine.yaml", "compose.web.yaml"]),
                             ("compose.yaml:compose.web.yaml:/srv/own/compose.engine.yaml:compose.monitoring.yaml:compose.mine.yaml", [])):
            with self.subTest(own=own):
                self.path.write_text(f"COMPOSE_FILE={own}\n")
                self.running()
                code, output = self.deploy()
                self.assertEqual(2 if missing else 0, code, output)
                self.assertEqual(bool(missing), not self.calls())
                for name in missing:
                    self.assertIn(name, output)
                    self.assertEqual(f"COMPOSE_FILE={own}\n", self.path.read_text())

    def test_a_whole_set_of_ones_own_is_not_replaced_without_a_word(self):
        """一个前缀加一个标签写了整套镜像的：清单里逐个写的会盖过它，版本就悄悄换了。两样都说得通，停下来让人选。"""
        own = "FLEET_IMAGE_REGISTRY=registry.example.test/own\nFLEET_IMAGE_TAG=7\n"
        self.path.write_text(own)
        code, output = self.deploy()
        self.assertEqual((2, [], own), (code, self.calls(), self.path.read_text()))
        for word in ("FLEET_IMAGE_REGISTRY、FLEET_IMAGE_TAG", "images.env", "--images"):
            self.assertIn(word, output)
        # 每个镜像都逐个写了的，那两行用不上，照常起。
        self.path.write_text(own + "".join(f"{key}={image}\n" for key, image in IMAGES.items()))
        self.assertEqual(0, self.deploy()[0])

    def test_an_override_still_comes_last(self):
        """写了 COMPOSE_FILE，Compose 就不再自动叠上它。"""
        (self.services / "compose.override.yaml").write_text("services: {}\n")
        self.edit(MW_PROFILES="web")
        self.assertEqual(0, self.deploy()[0])
        self.assertEqual("compose.yaml:compose.web.yaml:compose.override.yaml", self.settings()["COMPOSE_FILE"])

    def test_a_damaged_block_is_not_guessed_at(self):
        self.deploy()
        whole = self.path.read_text()
        end = whole[whole.index(deploy_services.END):]
        for name, text in (("没有结尾", whole.replace(end, "")), ("没有开头", end), ("有两段", whole + whole), ("倒过来", end + whole.replace(end, ""))):
            with self.subTest(name=name):
                self.path.write_text(text)
                code, output = self.deploy()
                self.assertEqual((2, text), (code, self.path.read_text()))
                self.assertIn(str(self.path), output)

    def test_there_have_to_be_images(self):
        (self.root / "images.env").unlink()
        self.running()
        code, output = self.deploy()
        self.assertEqual((2, [], False), (code, self.calls(), self.path.exists()))
        self.assertIn("--images", output)


class StartTests(DeployCase):
    def test_compose_reads_everything_from_the_directory(self):
        """人以后在这个目录里直接敲 docker compose，用的也是同一份设置。"""
        code, output = self.deploy()
        self.assertEqual(0, code, output)
        self.assertIn("全部就绪", output)
        command = ["compose", "--project-directory", str(self.services)]
        calls = [call["words"] for call in self.calls("compose")]
        self.assertEqual([command + words for words in (["config", "--services"], ["up", "--no-start", "--quiet-pull"], ["up", "-d", "--quiet-pull"],
                                                        ["ps", "--all", "--quiet"])], calls)

    def test_services_restart_only_when_what_they_read_has_changed(self):
        """它们启动时才读 Nacos 的配置与信任的 CA。指纹是容器的标签，变了 Compose 就重建；灰度规则发布以后立刻生效，不用重启。"""
        def revision():
            self.assertEqual(0, self.deploy()[0])
            return self.settings()["FLEET_CONFIG_REVISION"]
        before = revision()
        self.assertEqual(before, revision())
        for path, restart in ((self.published / "DEFAULT_GROUP" / "canary.yaml", False), (self.published / "DEFAULT_GROUP" / "a.yaml", True),
                              (self.published / "FLEET_SECURITY" / "b.yaml", True), (self.public / "bootstrap-ca.pem", True),
                              (self.public / "trust-bundle.pem", True)):
            with self.subTest(path=path.name):
                path.write_text("changed\n")
                after = revision()
                self.assertEqual(restart, after != before)
                before = after
        (self.published / "DEFAULT_GROUP" / "a.yaml").rename(self.published / "DEFAULT_GROUP" / "c.yaml")
        self.assertNotEqual(before, revision())

    def test_nothing_starts_before_there_is_a_configuration(self):
        shutil.rmtree(self.published)
        code, output = self.deploy()
        self.assertEqual((2, []), (code, self.calls()))
        self.assertIn("发布", output)

    def test_a_service_that_does_not_come_up_is_reported_with_its_log(self):
        self.edit(MW_START_TIMEOUT_SECONDS="1")
        self.running({**{name: container() for name in JAVA}, "user": container(health="unhealthy"), "gateway": None})
        code, output = self.deploy()
        self.assertEqual(4, code)
        self.assertIn("2 秒内没有全部就绪", output)  # 9 个服务要一层层起，时限是中间件的两倍
        self.assertIn("user：running，unhealthy", output)
        log = self.services / "last-up-failure.log"
        self.assertEqual(0o600, log.stat().st_mode & 0o777)
        self.assertIn("*** in the log of user", log.read_text())

    def test_secrets_of_the_environment_are_masked_too(self):
        secret = next(line.partition("=")[2] for line in self.environment.read_text().splitlines() if line.startswith("GITHUB_POSTGRESQL_USER_PASSWORD="))
        self.running(create=1, secret=secret)
        code, output = self.deploy()
        self.assertEqual(4, code)
        self.assertNotIn(secret, output + (self.services / "last-up-failure.log").read_text())

    def test_the_entrance_of_the_engine_is_asked_through_the_engine(self):
        """入口的镜像没有外壳，做不了健康检查。"""
        self.edit(MW_PROFILES=EVERY)
        rows = {**{name: container() for name in JAVA}, "rag-engine-config": task(), "rag-engine": container(), "rag-engine-envoy": container(health="")}
        self.running(rows)
        code, output = self.deploy()
        self.assertEqual(0, code, output)
        words, = [call["words"][call["words"].index("exec"):] for call in self.calls("exec")]
        self.assertEqual(["exec", "-T", "rag-engine", "python", "-c"], words[:5])
        compile(words[5], "probe", "exec")
        self.assertIn("('rag-engine-envoy', 8443)", words[5])
        self.edit(MW_START_TIMEOUT_SECONDS="1")
        self.running(rows, exec={"rag-engine": 1})
        code, output = self.deploy()
        self.assertEqual(4, code)
        self.assertIn("rag-engine-envoy：running，没有应答", output)

    def test_what_it_leaves_alone_is_named(self):
        """灰度实例由人起、由人换；去掉一个分组，它的容器还会接着跑。"""
        self.deploy()
        revision = self.settings()["FLEET_CONFIG_REVISION"]
        self.running(others="".join(line + "\n" for line in (
            f"fleet-services-user-1 user {revision}", "fleet-services-rag-canary-1 rag-canary 0123456789abcdef",
            f"fleet-services-message-canary-1 message-canary {revision}", "fleet-services-admin-web-1 admin-web ")))
        code, output = self.deploy()
        self.assertEqual(0, code, output)
        canary, = [line for line in output.splitlines() if "灰度" in line]
        self.assertIn("rag-canary", canary)
        self.assertNotIn("message-canary", canary)
        left, = [line for line in output.splitlines() if "docker rm" in line]
        self.assertIn("fleet-services-admin-web-1", left)
        self.assertNotIn("fleet-services-user-1", left)
        asked, = self.calls("ps", "--filter")
        self.assertIn("label=com.docker.compose.project=fleet-services", asked["words"])
        self.running()
        self.assertNotRegex(self.deploy()[1], "灰度|docker rm")


@unittest.skipUnless(compose_available(), "这台机器没有 docker compose")
class ComposeTests(DeployCase):
    def test_compose_finds_the_files_the_images_and_the_label(self):
        """真的 Compose 读一遍：COMPOSE_FILE 写在 .env 里，--project-directory 之后要按那个目录找。"""
        self.edit(MW_PROFILES=EVERY)
        for file in (OPS / "compose" / "services").glob("compose*.yaml"):
            shutil.copy(str(file), str(self.services))
        folder = self.root / "service-env" / "compose"
        folder.mkdir(parents=True)
        for name in ("common", "monitoring", "rag-engine", "rag-ocr", "rag-engine-agent", *JAVA):
            (folder / (name + ".env")).write_text("GITHUB_EXAMPLE=1\n")
        self.assertEqual(0, self.deploy()[0])
        environment = {"PATH": os.environ["PATH"], "HOME": os.environ.get("HOME", str(self.root))}
        result = subprocess.run(["docker", "compose", "--project-directory", str(self.services), "config", "--format", "json"],
                                cwd=str(self.services), env=environment, capture_output=True, encoding="utf-8")
        self.assertEqual(0, result.returncode, result.stderr)
        document, revision = json.loads(result.stdout), self.settings()["FLEET_CONFIG_REVISION"]
        self.assertEqual("fleet-services", document["name"])
        self.assertEqual({name: IMAGES[key] for key, (name, _) in service_images.IMAGES.items()},
                         {name: document["services"][name]["image"] for name, _ in service_images.IMAGES.values()})
        labelled = {name for name, service in document["services"].items() if (service.get("labels") or {}).get("fleet.config-revision") == revision}
        self.assertEqual({*JAVA, "rag-engine", "rag-engine-agent"}, labelled)
        for name in ("rag-ocr", "admin-web", "rag-engine-envoy"):  # 启动时不读这些，换证书也不用重启
            self.assertNotIn("fleet.config-revision", document["services"][name].get("labels") or {})


if __name__ == "__main__":
    unittest.main()
