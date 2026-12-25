"""离线镜像真机演练脚本里不用 Docker 就能定下来的部分。脚本本身只在 GitHub Actions 的一次性执行器上跑。"""
import contextlib
import io
import json
import os
import unittest
from unittest import mock

import offline_images_rehearsal as rehearsal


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
