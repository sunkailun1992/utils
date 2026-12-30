"""openbao 服务的入口 serve.sh：真跑它，后面接一个会记下 SIGHUP 的替身，核对证书换过才通知、写到一半与没有变化都不通知。

看守循环里的 sleep 也换成替身，由用例一轮一轮放行，结论不看时间快慢。镜像里的 dumb-init 与真 OpenBao 以中间件演练工作流为准。
"""
import os
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SERVE = Path(__file__).resolve().parents[1] / "compose/middleware/init/openbao/serve.sh"

# 官方入口的替身：报出自己的进程号与参数，之后每收到一次 SIGHUP 报一行：第几次、这时两个文件是什么。
ENTRYPOINT = """
import os
from pathlib import Path
import signal
import sys

listener, received = Path(os.environ["FLEET_LISTENER_DIR"]), 0


def reload(*_):
    global received
    received += 1
    print("reload", received, *((listener / name).read_text() for name in ("server.pem", "server.key")), flush=True)


signal.signal(signal.SIGHUP, reload)
print("start", os.getpid(), *sys.argv[1:], flush=True)
while True:
    signal.pause()
"""
# 第几次睡下写进 asleep，等 go 里的数追上来才醒。
SLEEP = """#!/bin/sh
turn=$(($(cat "$STEPS/asleep") + 1))
echo "$turn" >"$STEPS/asleep.part" && mv "$STEPS/asleep.part" "$STEPS/asleep"
until [ "$(cat "$STEPS/go")" -ge "$turn" ]; do /bin/sleep 0.02; done
"""


class OpenBaoServeTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        for name, text in (("docker-entrypoint.sh", f"#!{sys.executable}\n{ENTRYPOINT}"), ("sleep", SLEEP)):
            (self.work / name).write_text(text, encoding="utf-8")
            (self.work / name).chmod(0o755)
        self.put("asleep", "0")
        self.put("go", "0")
        self.put("server.pem", "certificate-1")
        self.put("server.key", "key-1")
        with open(self.work / "output", "w") as output:
            self.process = subprocess.Popen(
                ["sh", str(SERVE), "server"], stdout=output, stderr=subprocess.DEVNULL, start_new_session=True,
                env={"PATH": f"{self.work}:/usr/bin:/bin", "FLEET_LISTENER_DIR": str(self.work), "STEPS": str(self.work)})
        self.addCleanup(self.stop)
        self.turns = self.heard = 0
        self.wait_until(lambda: self.asleep() == 1, "看守循环没有起来")

    def stop(self):
        """看守和它的 sleep 都在这个会话里，一起结束。"""
        os.killpg(self.process.pid, signal.SIGKILL)
        self.process.wait()

    def put(self, name, text):
        """改名换上去，对方读不到半份。"""
        (self.work / f"{name}.new").write_text(text, encoding="utf-8")
        os.replace(self.work / f"{name}.new", self.work / name)

    def wait_until(self, condition, otherwise):
        deadline = time.monotonic() + 20
        while not condition():
            self.assertLess(time.monotonic(), deadline, otherwise)
            time.sleep(0.01)

    def asleep(self):
        return int((self.work / "asleep").read_text())

    def turn(self, times=1):
        """让看守走完几轮，返回时它又睡下了，该发的信号都已经发出。"""
        for _ in range(times):
            self.turns += 1
            self.put("go", str(self.turns))
            self.wait_until(lambda: self.asleep() > self.turns, "看守循环没有走到下一轮")

    def reports(self):
        """替身报过的行；看守自己说的话不算，写到一半的行也不算。"""
        lines = (self.work / "output").read_text(encoding="utf-8").split("\n")[:-1]
        return [line.split() for line in lines if line.startswith(("start ", "reload "))]

    def said(self):
        """替身报的下一行。"""
        self.wait_until(lambda: len(self.reports()) > self.heard, "一直没有收到通知")
        self.heard += 1
        return self.reports()[self.heard - 1]

    def test_the_official_entrypoint_takes_over_the_process(self):
        """容器的停止信号发给 1 号进程，入口要接替它，不能留一层 sh 在外面。"""
        self.assertEqual(self.said(), ["start", str(self.process.pid), "server"])

    def test_openbao_is_told_once_and_only_after_both_files_are_written(self):
        """次数是累计的：前面哪一轮多发了一次，后面报出来的数就对不上。"""
        self.said()
        self.turn(3)
        self.put("server.pem", "certificate-2")
        self.turn()
        self.put("server.key", "key-2")
        self.turn(2)
        self.assertEqual(self.said(), ["reload", "1", "certificate-2", "key-2"])
        self.turn(3)
        self.put("server.key", "key-3")
        self.put("server.pem", "certificate-3")
        self.turn(2)
        self.assertEqual(self.said(), ["reload", "2", "certificate-3", "key-3"])

    def test_a_file_that_is_missing_for_a_moment_does_not_end_the_watch(self):
        self.said()
        (self.work / "server.key").unlink()
        self.turn(3)
        self.put("server.key", "key-2")
        self.turn(2)
        self.assertEqual(self.said(), ["reload", "1", "certificate-1", "key-2"])


if __name__ == "__main__":
    unittest.main()
