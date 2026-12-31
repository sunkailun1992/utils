"""不能上网的服务器要用的整套镜像：存成一个目录，再从它导入。docker 与镜像仓库都换成假的，不需要真的 Docker。"""
import contextlib
import io
import json
import os
import shutil
import sys
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
import offline_images
import service_images
from test_bootstrap import KEYCLOAK, LOCK, POSTGRES, DockerCase, config_text, digest

PREFIX = "registry.example.test/fleet"
RUNNING = "sha256:" + "5" * 64
VERSION = (OPS / "installer" / "VERSION").read_text(encoding="utf-8").strip()
OWN = f"{PREFIX}/fleet-installer:{VERSION}"
NAMES = {key: f"{PREFIX}/{name}:1.2.0" for key, (name, _) in service_images.IMAGES.items()}
OTHERS = {key: reference.partition("@")[0] for key, reference in service_images.third_party().items()}


def archive(name):
    return f"registry.example.test_fleet_{name}_1.2.0.tar"


class FakeRegistry:
    """每个镜像只有一个版本，两个平台都有。"""

    def tags(self, repository):
        return ["1.2.0"]

    def tag_digest(self, repository, tag):
        return digest(f"index of {repository}:{tag}")

    def resolve(self, name, reference):
        found = {"manifest": digest("manifest of " + name), "config": digest(config_text(name))}
        return {"index": digest("index of " + name), "platforms": {"linux/amd64": found, "linux/arm64": found}}


class OfflineImagesTests(DockerCase):
    def setUp(self):
        super().setUp()
        self.out, self.services = self.root / "offline", self.root / "offline" / "services"
        for patcher in (mock.patch.dict(os.environ, {"FLEET_DOCKER": self.server()["MW_DOCKER"], "FLEET_IMAGE_REGISTRY": PREFIX}),
                        mock.patch.object(offline_images, "MIDDLEWARE", self.directory)):
            patcher.start()
            self.addCleanup(patcher.stop)
        self.ready()

    def ready(self, more=(), **state):
        """假的 docker 认得这些镜像；more 是另外的。"""
        self.docker(configs={name: config_text(name) for name in (POSTGRES, KEYCLOAK, OWN, *NAMES.values(), *OTHERS.values(), *more)}, **state)

    def run_script(self, *arguments):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = offline_images.main([str(argument) for argument in arguments], registry=FakeRegistry())
        output = out.getvalue() + error.getvalue()
        for value in self.private_values():
            self.assertNotIn(value, output)
        return code, output

    def save(self, *more):
        return self.run_script("save", "--out", self.out, "--installer", RUNNING, *more)

    def load(self, groups=""):
        self.edit(MW_PROFILES=groups)
        return self.run_script("load", "--from", self.out, "--work-dir", self.root)

    def loaded(self):
        return [Path(call["words"][-1]).name for call in self.calls("load", "--input")]

    def manifest(self):
        return service_images.read_manifest(self.out / "images.env")

    def test_what_one_machine_saved_is_loaded_on_another(self):
        code, output = self.save()
        self.assertEqual(0, code, output)
        self.assertEqual(["VERSION", "fleet-installer.tar", "images.env", "middleware", "services"], sorted(os.listdir(self.out)))
        self.assertEqual({**NAMES, **OTHERS}, self.manifest())  # 导入以后按摘要认不出来，只写标签
        # 按摘要拉，标签被挪走了也还是这一份；安装镜像就是正在跑的，不去拉。
        user = digest(f"index of {PREFIX}/user:1.2.0")
        self.assertEqual(1, len(self.calls("pull", "--quiet", "--platform", "linux/amd64", f"{PREFIX}/user@{user}")))
        self.assertEqual([[RUNNING, OWN]], [call["words"][-2:] for call in self.calls("tag") if call["words"][-1] == OWN])
        self.assertFalse([call for call in self.calls("pull") if "fleet-installer" in call["words"][-1]])
        for groups, count in (("", 9), ("web", 10), ("vector,graph,ai,engine", 13)):
            with self.subTest(groups=groups):
                self.ready()
                code, output = self.load(groups)
                self.assertEqual((0, count), (code, len(self.loaded())), output)
        self.edit(MW_PROFILES="")
        code, output = self.run_command("images", "load", "--from", self.out / "middleware")
        self.assertEqual(0, code, output)

    def test_every_missing_archive_is_named_before_anything_is_loaded(self):
        self.save()
        for name in ("user", "rag", "admin-web"):
            (self.services / archive(name)).unlink()
        self.ready()
        code, output = self.load()
        self.assertEqual((2, []), (code, self.loaded()))
        self.assertIn(archive("user"), output)
        self.assertIn(archive("rag"), output)
        self.assertNotIn("admin-web", output)  # 这台没开它

    def test_an_archive_with_something_else_inside_keeps_everything_out(self):
        self.save()
        shutil.copy(self.services / archive("user"), self.services / archive("rag"))
        self.ready()
        code, output = self.load()
        self.assertEqual((1, []), (code, self.loaded()))
        self.assertIn(archive("rag"), output)

    def test_the_image_under_the_tag_has_to_be_the_one_that_was_checked(self):
        self.save()
        self.ready(inspect={"Architecture": "arm64"})
        code, output = self.load()
        self.assertEqual((1, 1), (code, len(self.loaded())))
        self.assertIn("docker image rm " + PREFIX, output)

    def test_only_a_complete_set_of_the_same_version_is_used(self):
        """两个版本的安装镜像，锁定的中间件可以不一样：混着用要到一半才看得出来。"""
        self.save()
        (self.out / "VERSION").write_text("1.0.0\n")
        code, output = self.load()
        self.assertEqual(2, code)
        for word in ("1.0.0", VERSION, "fleet-installer.tar"):
            self.assertIn(word, output)
        (self.out / "VERSION").write_text(VERSION + "\n")
        (self.out / "images.env").unlink()
        code, output = self.load()
        self.assertEqual(2, code)
        self.assertIn("没有存完", output)

    def test_a_save_that_broke_off_does_not_look_complete(self):
        """上一次存全了也一样：换了一半，新旧混在一起。再存一次，用不上的旧包一起拿掉。"""
        self.save()
        self.docker(configs={name: config_text(name) for name in (POSTGRES, KEYCLOAK, OWN, NAMES["FLEET_GATEWAY_IMAGE"])})
        code, output = self.save()
        self.assertEqual((1, False), (code, (self.out / "images.env").exists()), output)
        stale = self.services / "registry.example.test_fleet_user_1.1.0.tar"
        stale.write_text("上一版的")
        self.ready()
        self.assertEqual(0, self.save()[0])
        self.assertFalse(stale.exists())
        self.docker(daemon=False)
        self.assertEqual(3, self.save()[0])

    def test_a_set_for_another_platform(self):
        """在 ARM 的笔记本上给 x86_64 的服务器存。安装镜像要取它给那个平台的，本机的标签最后还指着正在跑的那一份。"""
        both = json.loads(json.dumps(LOCK))
        for entry in both.values():
            entry["platforms"]["linux/arm64"] = entry["platforms"]["linux/amd64"]
        self.write_lock(both)
        code, output = self.save("--platform", "linux/arm64")
        self.assertEqual((2, []), (code, self.calls("save")))
        self.assertIn("linux/arm64", output)

        published = f"{PREFIX}/fleet-installer@sha256:" + "6" * 64
        self.ready(published=["elsewhere.example.test/fleet-installer@sha256:" + "7" * 64, published], broken=[[["linux/arm64", published], 1]])
        code, output = self.save("--platform", "linux/arm64")
        self.assertEqual(0, code, output)
        self.assertEqual([[published, OWN], [RUNNING, OWN]], [call["words"][-2:] for call in self.calls("tag") if call["words"][-1] == OWN])
        # 头一次断了，又拉了一次
        self.assertEqual(["linux/arm64"] * 2 + ["linux/amd64"], [call["words"][-2] for call in self.calls("pull") if call["words"][-1] == published])
        # RAG 引擎只有 x86_64 的镜像。清单是从 x86_64 的服务器抄来的，里面写着它，也一样不存。
        without = {key: name for key, name in NAMES.items() if "rag-" not in name}
        self.assertEqual(without, self.manifest())
        path = self.root / "own.env"
        path.write_text("".join(f"{key}={reference}\n" for key, reference in {**NAMES, **OTHERS}.items()))
        self.ready(published=[published])
        code, output = self.save("--platform", "linux/arm64", "--images", path)
        self.assertEqual((0, without), (code, self.manifest()), output)

    def test_images_of_ones_own_come_out_under_a_tag(self):
        name = "own/user:" + "a" * 12
        path = self.root / "own.env"
        path.write_text("".join(f"{key}={reference}\n" for key, reference in {**NAMES, "FLEET_USER_IMAGE": "docker.io/own/user@sha256:" + "a" * 64}.items()))
        self.ready(more=(name,))
        code, output = self.save("--images", path)
        self.assertEqual(0, code, output)
        self.assertEqual({**NAMES, **OTHERS, "FLEET_USER_IMAGE": name}, self.manifest())


if __name__ == "__main__":
    unittest.main()
