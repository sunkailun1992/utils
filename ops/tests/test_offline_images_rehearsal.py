"""离线镜像真机演练脚本里不用 Docker 就能定下来的部分。脚本本身只在 GitHub Actions 的一次性执行器上跑。"""
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest import mock

import offline_images_rehearsal as rehearsal


def digest(text):
    return "sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest()


def archive(directory, members, name="demo.tar"):
    path = Path(directory) / name
    with tarfile.open(str(path), "w") as bundle:
        for member, text in members.items():
            data = text.encode("utf-8")
            info = tarfile.TarInfo(member)
            info.size = len(data)
            bundle.addfile(info, io.BytesIO(data))
    return path


class DaemonSettingsTests(unittest.TestCase):
    def test_only_the_image_store_switch_is_changed(self):
        before = '{"exec-opts": ["native.cgroupdriver=cgroupfs"], "features": {"cdi": true}}'
        self.assertEqual(json.loads(rehearsal.daemon_settings(before, "containerd")),
                         {"exec-opts": ["native.cgroupdriver=cgroupfs"], "features": {"cdi": True, "containerd-snapshotter": True}})
        self.assertIs(json.loads(rehearsal.daemon_settings(before, "classic"))["features"]["containerd-snapshotter"], False)

    def test_a_missing_file_starts_from_nothing(self):
        self.assertEqual(json.loads(rehearsal.daemon_settings("", "classic")), {"features": {"containerd-snapshotter": False}})

    def test_a_file_that_is_not_what_docker_reads_is_refused(self):
        for text in ("[]", '{"features": 1}', "not json"):
            with self.subTest(text=text), self.assertRaises(rehearsal.Failed):
                rehearsal.daemon_settings(text, "classic")


class StoreTests(unittest.TestCase):
    def test_the_store_is_read_from_the_driver_status(self):
        self.assertEqual(rehearsal.store_of('[["driver-type","io.containerd.snapshotter.v1"]]'), "containerd")
        self.assertEqual(rehearsal.store_of('[["Backing Filesystem","extfs"],["Supports d_type","true"]]'), "classic")


class DescribeTests(unittest.TestCase):
    """存包没过核对时日志里打出的包结构：要看得出 index.json 一路指到了什么。"""

    MANIFEST = "application/vnd.oci.image.manifest.v1+json"
    INDEX = "application/vnd.oci.image.index.v1+json"

    def test_it_follows_the_index_down_to_each_image(self):
        manifest = json.dumps({"config": {"digest": "sha256:" + "c" * 64}})
        inner = json.dumps({"manifests": [
            {"mediaType": self.MANIFEST, "digest": digest(manifest), "platform": {"os": "linux", "architecture": "amd64"}},
            {"mediaType": self.MANIFEST, "digest": "sha256:" + "d" * 64, "platform": {"os": "linux", "architecture": "riscv64"}}]})
        index = json.dumps({"manifests": [{"mediaType": self.INDEX, "digest": digest(inner),
                                           "annotations": {"io.containerd.image.name": "docker.io/library/demo:1"}}]})
        with tempfile.TemporaryDirectory() as directory:
            lines = rehearsal.describe(archive(directory, {
                "index.json": index, "blobs/sha256/" + digest(inner)[7:]: inner, "blobs/sha256/" + digest(manifest)[7:]: manifest,
                "manifest.json": json.dumps([{"Config": "blobs/sha256/" + "c" * 64, "RepoTags": ["demo:1"]}])}))
        self.assertEqual(lines, [
            "demo.tar",
            "成员 4 个：不是普通文件也不是目录的 0 个，重名的 0 个",
            "  " + self.INDEX + ' 平台 None/None 在包里 配置  注解 {"io.containerd.image.name": "docker.io/library/demo:1"}',
            "    " + self.MANIFEST + " 平台 linux/amd64 在包里 配置 sha256:" + "c" * 12 + " 注解 {}",
            "    " + self.MANIFEST + " 平台 linux/riscv64 不在包里 配置  注解 {}",
            "manifest.json：Config blobs/sha256/" + "c" * 19 + " RepoTags ['demo:1']"])

    def test_a_file_it_cannot_read_is_said_so(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "broken.tar"
            path.write_text("not a tar", encoding="utf-8")
            self.assertEqual(rehearsal.describe(path), ["broken.tar", "读不了：ReadError"])

    def test_a_bundle_that_was_refused_is_described_and_the_failure_stays(self):
        """存到哪个包停下的就打哪个；打完照样算没通过。"""
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            (work / "bundle").mkdir()
            older = archive(work / "bundle", {"manifest.json": "[]"}, "older.tar")
            os.utime(str(older), (1, 1))
            archive(work / "bundle", {"manifest.json": json.dumps([{"Config": "a.json", "RepoTags": ["demo:2"]}])}, "newest.tar")
            with mock.patch.object(rehearsal, "copy_middleware"), contextlib.redirect_stdout(io.StringIO()) as said, \
                    mock.patch.object(rehearsal, "run", side_effect=rehearsal.Failed("images save 的退出码是 1")), \
                    self.assertRaisesRegex(rehearsal.Failed, "退出码是 1"):
                rehearsal.save(work)
        self.assertIn("newest.tar\n", said.getvalue())
        self.assertIn("RepoTags ['demo:2']", said.getvalue())
        self.assertNotIn("older.tar", said.getvalue())


class GuardTests(unittest.TestCase):
    def test_nothing_runs_outside_a_throwaway_runner(self):
        """store 会改 Docker 的配置并重启它，load 会删镜像：不在一次性执行器上，一条命令都不跑。"""
        commands = (["store", "classic"], ["save", "--work-dir", "/nonexistent"],
                    ["load", "--work-dir", "/nonexistent", "--advertise-host", "192.0.2.10", "--env", "github-ci"])
        with mock.patch.dict(os.environ, {"GITHUB_ACTIONS": ""}), mock.patch.object(rehearsal.subprocess, "run") as run, \
                mock.patch.object(rehearsal, "copy_middleware") as copy, contextlib.redirect_stderr(io.StringIO()) as said:
            for arguments in commands:
                with self.subTest(command=arguments[0]):
                    self.assertEqual(rehearsal.main(arguments), 2)
            run.assert_not_called()
            copy.assert_not_called()
        self.assertIn("GitHub Actions", said.getvalue())


if __name__ == "__main__":
    unittest.main()
