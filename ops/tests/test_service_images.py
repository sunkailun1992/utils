"""镜像清单 images.env：取最新的版本、补缺的、升级、用自己给的清单。镜像仓库换成假的，不联网。"""
import contextlib
import hashlib
import io
import json
import os
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / "scripts"))
import service_images
from provision_env import ProvisionError

PREFIX = "registry.example.test/fleet"
JAVA = ("gateway", "user", "message", "report", "ai", "ai-agent", "ai-memory", "rag", "mcp")


def key(name):
    return "FLEET_" + name.upper().replace("-", "_") + "_IMAGE"


class FakeRegistry:
    """每个镜像有哪些版本。列标签时混着按提交打的、开发中的；republished 里的，同一个标签换过内容；withdrawn 里的，标签还列着，内容已经撤了。"""

    def __init__(self):
        self.versions = {name: ["1.2.0"] for name in (*JAVA, "rag-engine", "rag-ocr", "admin-web")}
        self.republished, self.withdrawn, self.asked, self.failure = set(), set(), [], None

    def tags(self, repository):
        self.asked.append(repository)
        if self.failure:
            raise self.failure
        return ["latest", "sha-0123456789ab", "9.9.9-rc1", *self.versions[repository.removeprefix(PREFIX + "/")]]

    def tag_digest(self, repository, tag):
        if repository in self.withdrawn:
            return ""
        return "sha256:" + hashlib.sha256(f"{repository}:{tag} {repository in self.republished}".encode()).hexdigest()

    def reference(self, name, version):
        return f"{PREFIX}/{name}:{version}@{self.tag_digest(PREFIX + '/' + name, version)}"


class ServiceImagesTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name).resolve()
        self.out, self.registry = self.work / "images.env", FakeRegistry()
        environment = mock.patch.dict(os.environ, {"FLEET_IMAGE_REGISTRY": PREFIX})
        environment.start()
        self.addCleanup(environment.stop)
        self.groups("")

    def groups(self, profiles):
        """这台服务器开着哪些可选分组。"""
        path = self.work / "middleware" / ".env"
        path.parent.mkdir(exist_ok=True)
        path.write_text(f"MW_PROFILES={profiles}\n")
        path.chmod(0o600)

    def run_command(self, *arguments):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = service_images.main(["--middleware-dir", str(self.work / "middleware"), "--out", str(self.out),
                                        *map(str, arguments)], registry=self.registry)
        return code, out.getvalue() + error.getvalue()

    def manifest(self):
        return service_images.read_manifest(self.out)

    def write(self, path, manifest):
        path.write_text("# 自己写的\n\n" + "".join(f"{name}={image}\n" for name, image in manifest.items()))
        return path

    def test_the_first_time_it_records_the_newest_version_of_what_this_server_needs(self):
        """版本按数字比，1.10.0 比 1.9.0 新。记的是版本加摘要：看得出是哪一版，标签被挪走了也还是这一份。"""
        self.registry.versions["user"] = ["1.9.0", "1.10.0", "1.2.0"]
        code, output = self.run_command("--images", "latest")
        self.assertEqual(0, code, output)
        self.assertEqual({key(name): self.registry.reference(name, "1.10.0" if name == "user" else "1.2.0") for name in JAVA}, self.manifest())
        self.assertEqual(0o600, self.out.stat().st_mode & 0o777)
        self.assertIn("user：1.10.0\n", output)
        for groups, more in (("vector,graph,ai,engine", ("rag-engine", "rag-ocr")), ("web", ("admin-web",))):
            with self.subTest(groups=groups):
                self.out.unlink()
                self.groups(groups)
                self.assertEqual(0, self.run_command("--images", "latest")[0])
                self.assertEqual({key(name) for name in (*JAVA, *more)}, set(self.manifest()))

    def test_what_is_recorded_stays_and_a_group_opened_later_only_adds_its_own(self):
        """换个端口重跑，服务不该跟着悄悄升级。"""
        self.run_command("--images", "latest")
        before = self.manifest()
        for versions in self.registry.versions.values():
            versions.append("1.3.0")
        self.registry.asked.clear()
        for arguments in ((), ("--images", "latest")):
            with self.subTest(arguments=arguments):
                code, output = self.run_command(*arguments)
                self.assertEqual((0, before, []), (code, self.manifest(), self.registry.asked), output)
                self.assertIn("没有变化", output)
        self.groups("web")
        self.assertEqual(0, self.run_command()[0])
        after = {**before, "FLEET_ADMIN_WEB_IMAGE": self.registry.reference("admin-web", "1.3.0")}
        self.assertEqual(([PREFIX + "/admin-web"], after), (self.registry.asked, self.manifest()))
        self.groups("")  # 关掉以后记着的还在，再开还是同一版
        self.assertEqual((0, after), (self.run_command()[0], self.manifest()))

    def test_an_upgrade_says_what_it_replaced_and_leaves_what_did_not_come_from_there(self):
        self.run_command("--images", "latest")
        self.registry.versions["user"].append("1.3.0")
        self.registry.republished.add(PREFIX + "/report")
        kept = {"FLEET_MESSAGE_IMAGE": "registry.example.test/own/message:9", "FLEET_RAG_IMAGE": PREFIX + "/rag:1.4.0"}
        self.write(self.out, {**self.manifest(), **kept, "FLEET_MCP_IMAGE": PREFIX + "/mcp:1.2.0"})
        code, output = self.run_command("--upgrade")
        self.assertEqual(0, code, output)
        self.assertEqual({**{key(name): self.registry.reference(name, "1.3.0" if name == "user" else "1.2.0") for name in JAVA}, **kept}, self.manifest())
        for line in ("user：1.2.0 → 1.3.0", r"report：1\.2\.0，同一个版本号重新发布过", r"message：.*own/message:9.*不动", r"rag：.*1\.4\.0.*不动",
                     r"mcp：1\.2\.0，记下了摘要"):
            self.assertRegex(output, "(?m)^" + line)
        self.assertNotIn("gateway", output)

    def test_there_has_to_be_something_to_upgrade(self):
        code, output = self.run_command("--upgrade")
        self.assertEqual((2, False), (code, self.out.exists()))
        self.assertIn("--images latest", output)
        self.run_command("--images", "latest")
        self.assertEqual(2, self.run_command("--upgrade", "--images", self.out)[0])

    def test_a_list_of_ones_own_is_taken_as_it_is(self):
        """标签、摘要、两样都写，都行；镜像仓库可以带端口。"""
        own = {key(name): f"registry.example.test/own/{name}:7" for name in JAVA}
        own.update(FLEET_USER_IMAGE="localhost:5000/user@sha256:" + "a" * 64, FLEET_MCP_IMAGE="mcp:19", FLEET_AI_IMAGE="own/ai:1.0@sha256:" + "b" * 64)
        code, output = self.run_command("--images", self.write(self.work / "own.env", own))
        self.assertEqual((0, own, []), (code, self.manifest(), self.registry.asked), output)

    def test_a_list_that_cannot_be_used_changes_nothing(self):
        self.run_command("--images", "latest")
        before, complete, path = self.out.read_bytes(), self.manifest(), self.work / "own.env"
        for name, changes, named in (("少一个", {"FLEET_USER_IMAGE": None}, "FLEET_USER_IMAGE"), ("键不认识", {"FLEET_USERS_IMAGE": "a:1"}, "FLEET_USERS_IMAGE"),
                                     ("没有版本", {"FLEET_USER_IMAGE": "own/user"}, "FLEET_USER_IMAGE"),
                                     ("只有端口，没有版本", {"FLEET_USER_IMAGE": "localhost:5000/user"}, "FLEET_USER_IMAGE"),
                                     ("摘要不全", {"FLEET_USER_IMAGE": "own/user@sha256:abc"}, "FLEET_USER_IMAGE"), ("空着", {"FLEET_USER_IMAGE": ""}, "FLEET_USER_IMAGE")):
            with self.subTest(name=name):
                manifest = {**complete, **changes}
                code, output = self.run_command("--images", self.write(path, {key: image for key, image in manifest.items() if image is not None}))
                self.assertEqual((2, before), (code, self.out.read_bytes()), output)
                self.assertIn(named, output)
        path.write_text(self.write(path, complete).read_text() + "FLEET_USER_IMAGE=own/user:2\n")
        code, output = self.run_command("--images", path)
        self.assertEqual((2, before), (code, self.out.read_bytes()))
        self.assertIn("FLEET_USER_IMAGE", output)
        # 给错了文件：里面可能是口令，只说第几行，不把那一行打出来。
        path.write_text("correct-horse-battery-staple\n")
        code, output = self.run_command("--images", path)
        self.assertEqual(2, code)
        self.assertNotIn("horse", output)
        # 没挂进容器的路径，从里面看就是不存在。
        code, output = self.run_command("--images", self.work / "nowhere")
        self.assertEqual((2, before), (code, self.out.read_bytes()))
        self.assertIn(f"-v {self.work / 'nowhere'}:", output)
        (self.work / "half").mkdir()  # images save 最后才写清单
        code, output = self.run_command("--images", self.work / "half")
        self.assertEqual((2, before), (code, self.out.read_bytes()))
        self.assertIn("没有存完", output)

    def test_a_directory_saved_for_offline_use_is_read_without_the_network(self):
        """按摘要引用的镜像导入以后认不出来，所以那份清单只写标签，起 RAG 引擎要用的两个别家的镜像也在里面。"""
        self.groups("vector,graph,ai,engine")
        saved = {key(name): f"{PREFIX}/{name}:1.1.0" for name in (*JAVA, "rag-engine", "rag-ocr")}
        saved.update({name: reference.partition("@")[0] for name, reference in service_images.third_party().items()})
        (self.work / "saved").mkdir()
        self.write(self.work / "saved" / "images.env", saved)
        code, output = self.run_command("--images", self.work / "saved")
        self.assertEqual((0, saved, []), (code, self.manifest(), self.registry.asked), output)
        self.assertEqual((0, saved, []), (self.run_command()[0], self.manifest(), self.registry.asked))  # 重跑照旧，还是不联网
        # 以后能上网了，升级：别家的那两个退回编排里锁定的。
        code, output = self.run_command("--upgrade")
        self.assertEqual(0, code, output)
        self.assertEqual({key(name): self.registry.reference(name, "1.2.0") for name in (*JAVA, "rag-engine", "rag-ocr")}, self.manifest())

    def test_a_registry_that_gives_nothing_changes_nothing(self):
        self.run_command("--images", "latest")
        before = self.out.read_bytes()
        self.registry.failure = ProvisionError("连不上镜像仓库 registry.example.test", 1)
        self.groups("web")
        for arguments in ((), ("--upgrade",)):
            with self.subTest(arguments=arguments):
                code, output = self.run_command(*arguments)
                self.assertEqual((1, before), (code, self.out.read_bytes()))
                for word in ("连不上镜像仓库", "images save", "docker login"):
                    self.assertIn(word, output)
                self.assertEqual("--upgrade" in arguments, "再带上 --upgrade" in output)  # 没记下来：不会在以后哪一次重跑时忽然升级
        self.registry.failure = None
        for versions in ([], ["1.2", "v1.2.0"]):  # 一个 x.y.z 的都没有
            self.registry.versions["admin-web"] = versions
            code, output = self.run_command()
            self.assertEqual((1, before), (code, self.out.read_bytes()))
            self.assertIn(PREFIX + "/admin-web", output)
        self.registry.versions["admin-web"] = ["1.2.0"]
        self.registry.withdrawn.add(PREFIX + "/admin-web")
        code, output = self.run_command()
        self.assertEqual((1, before), (code, self.out.read_bytes()))
        self.assertIn("取不到摘要", output)

    def test_where_the_images_are_has_to_be_known_only_when_something_is_looked_up(self):
        self.run_command("--images", "latest")
        with mock.patch.dict(os.environ, {"FLEET_IMAGE_REGISTRY": ""}):
            self.assertEqual(0, self.run_command()[0])
            code, output = self.run_command("--upgrade")
            self.assertEqual(2, code)
            self.assertIn("FLEET_IMAGE_REGISTRY", output)

    def test_the_logins_of_docker_are_found(self):
        """docker login 记下的是主机与口令的 Base64；Docker Hub 的那一条是个老网址。交给凭据助手的这里取不到。"""
        folder = self.work / "docker"
        folder.mkdir()
        (folder / "config.json").write_text(json.dumps({"auths": {"ghcr.io": {"auth": "YTpi"}, "https://index.docker.io/v1/": {"auth": "Yzpk"}, "quay.io": {}}}))
        for path, expected in ((folder, {"ghcr.io": "YTpi", "registry-1.docker.io": "Yzpk"}), (self.work / "nowhere", {})):
            with self.subTest(path=path), mock.patch.dict(os.environ, {"DOCKER_CONFIG": str(path)}):
                self.assertEqual(expected, service_images.docker_logins())


class DeliveredFileTests(unittest.TestCase):
    def test_every_image_the_compose_files_use_is_in_the_list(self):
        used = set()
        for file in (OPS / "compose" / "services").glob("compose*.yaml"):
            used |= set(re.findall(r"\$\{(FLEET_\w+_IMAGE):-", file.read_text(encoding="utf-8")))
        self.assertEqual({name for name in used if not name.endswith("_CANARY_IMAGE")}, {*service_images.IMAGES, *service_images.THIRD_PARTY})

    def test_the_images_of_others_are_locked_in_the_compose_file(self):
        self.assertEqual(set(service_images.THIRD_PARTY), set(service_images.third_party()))
        for name, reference in service_images.third_party().items():
            with self.subTest(name=name):
                self.assertTrue(all(service_images.split_reference(reference)), "版本与摘要都要写")


if __name__ == "__main__":
    unittest.main()
