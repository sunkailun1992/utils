"""汇总检查 scripts/check-integration-tests.py 的反例：容器测试没真跑（缺报告、回放的旧报告、跳过、零用例、放错源码集、
名字不以 IT 结尾）都要判失败。"""

import contextlib
import importlib.util
import io
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "check-integration-tests.py"
# 脚本自己的修改时间就是本次检出的时刻；报告的 timestamp 照 Gradle 的写法（UTC，毫秒）。
CHECKED_OUT_AT = datetime.fromtimestamp(SCRIPT.stat().st_mtime, timezone.utc)
THIS_RUN = CHECKED_OUT_AT + timedelta(minutes=5)
EARLIER_RUN = CHECKED_OUT_AT - timedelta(minutes=5)


def load_checker():
    spec = importlib.util.spec_from_file_location("check_integration_tests", SCRIPT)
    assert spec is not None and spec.loader is not None, SCRIPT
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def write(path: Path, text: str = "") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def report(tests: int, skipped: int = 0, failures: int = 0, errors: int = 0, time: str | None = None,
           started: datetime = THIS_RUN) -> str:
    timing = f' time="{time}"' if time is not None else ""
    timestamp = started.strftime("%Y-%m-%dT%H:%M:%S.") + f"{started.microsecond // 1000:03d}Z"
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<testsuite name="x" tests="{tests}" skipped="{skipped}" failures="{failures}" errors="{errors}"'
        f' timestamp="{timestamp}"{timing}/>\n'
    )


class CheckIntegrationTestsTest(unittest.TestCase):
    def setUp(self):
        self.checker = load_checker()
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def add_it(self, module: str, fqcn: str, source_set: str = "integrationTest") -> None:
        base = self.root / module if module else self.root
        write(base / "src" / source_set / "java" / (fqcn.replace(".", "/") + ".java"), "class X {}\n")

    def add_report(self, module: str, name: str, xml: str) -> None:
        base = self.root / module if module else self.root
        write(base / "build" / "test-results" / "integrationTest" / f"TEST-{name}.xml", xml)

    def run_checker(self):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = self.checker.main(self.root)
        return code, out.getvalue(), err.getvalue()

    def test_passing_report_prints_counts(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(3))

        code, out, err = self.run_checker()

        self.assertEqual(0, code, err)
        self.assertIn("FooIT: tests=3 skipped=0 failures=0 errors=0", out)

    def test_class_time_is_summed_in_seconds(self):
        # 容器启动算在第一个用到它的类上：每类打印报告里的总耗时，CI 日志里能看出各中间件的启动成本。
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(2, time="12.34"))
        self.add_report("", "com.kellen.FooIT$Inner", report(1, time="0.5"))
        self.add_it("", "com.kellen.BarIT")
        self.add_report("", "com.kellen.BarIT", report(1))

        code, out, err = self.run_checker()

        self.assertEqual(0, code, err)
        self.assertIn("FooIT: tests=3 skipped=0 failures=0 errors=0 time=12.8s", out)
        self.assertIn("BarIT: tests=1 skipped=0 failures=0 errors=0 time=0.0s", out)

    def test_missing_report_fails(self):
        self.add_it("", "com.kellen.FooIT")

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("com.kellen.FooIT", err)
        self.assertIn("缺少报告", err)

    def test_skipped_case_fails(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(3, skipped=3))

        code, out, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("FooIT: tests=3 skipped=3 failures=0 errors=0", out)
        self.assertIn("有跳过", err)

    def test_report_from_an_earlier_run_fails(self):
        # 构建缓存会把上次的报告原样放回来：计数全绿，但这次一个容器都没起。
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(3, started=EARLIER_RUN))

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("com.kellen.FooIT", err)
        self.assertIn("旧报告", err)

    def test_nested_report_from_an_earlier_run_fails(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(1))
        self.add_report("", "com.kellen.FooIT$Inner", report(2, started=EARLIER_RUN))

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("旧报告", err)

    def test_class_whose_name_does_not_end_with_it_fails(self):
        # 汇总按 *IT 的名字核对，别的名字整类跳过时这里看不出来，所以不许出现。
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(1))
        self.add_it("", "com.kellen.BarContainerTest")
        self.add_report("", "com.kellen.BarContainerTest", report(2, skipped=2))

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("com.kellen.BarContainerTest", err)
        self.assertIn("不以 IT 结尾", err)

    def test_support_class_without_tests_is_allowed(self):
        # 夹具与基类没有自己的报告，不要求以 IT 结尾。
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(1))
        self.add_it("", "com.kellen.FooTestSupport")

        code, _, err = self.run_checker()

        self.assertEqual(0, code, err)

    def test_zero_tests_fails(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(0))

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("用例数为 0", err)

    def test_failures_or_errors_fail(self):
        for counts in ({"failures": 1}, {"errors": 1}):
            with self.subTest(counts=counts):
                self.tmp.cleanup()
                self.tmp = tempfile.TemporaryDirectory()
                self.root = Path(self.tmp.name)
                self.add_it("", "com.kellen.FooIT")
                self.add_report("", "com.kellen.FooIT", report(2, **counts))

                code, _, err = self.run_checker()

                self.assertEqual(1, code)
                self.assertIn("有失败或错误", err)

    def test_nested_only_class_counts_inner_reports(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT$Inner", report(2))

        code, out, err = self.run_checker()

        self.assertEqual(0, code, err)
        self.assertIn("FooIT: tests=2 skipped=0 failures=0 errors=0", out)

    def test_outer_and_nested_reports_are_summed(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(1))
        self.add_report("", "com.kellen.FooIT$Inner", report(2))

        code, out, err = self.run_checker()

        self.assertEqual(0, code, err)
        self.assertIn("FooIT: tests=3 skipped=0 failures=0 errors=0", out)

    def test_parameterized_invocations_count(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(4))

        code, out, err = self.run_checker()

        self.assertEqual(0, code, err)
        self.assertIn("FooIT: tests=4 skipped=0 failures=0 errors=0", out)

    def test_it_class_left_in_test_source_set_fails(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(1))
        self.add_it("", "com.kellen.BarIT", source_set="test")

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("BarIT", err)
        self.assertIn("放错源码集", err)

    def test_ci_dependency_checkouts_are_ignored(self):
        self.add_it("", "com.kellen.FooIT")
        self.add_report("", "com.kellen.FooIT", report(1))
        write(self.root / ".ci-utils" / "src" / "integrationTest" / "java" / "x" / "OtherIT.java", "class X {}\n")
        write(self.root / "build" / "src" / "integrationTest" / "java" / "x" / "GeneratedIT.java", "class X {}\n")
        write(self.root / "node_modules" / "p" / "src" / "test" / "java" / "x" / "VendorIT.java", "class X {}\n")

        code, _, err = self.run_checker()

        self.assertEqual(0, code, err)

    def test_subproject_reports_are_found(self):
        self.add_it("fleet-identity", "com.kellen.identity.BazIT")
        self.add_report("fleet-identity", "com.kellen.identity.BazIT", report(8))

        code, out, err = self.run_checker()

        self.assertEqual(0, code, err)
        self.assertIn("BazIT: tests=8 skipped=0 failures=0 errors=0", out)

    def test_repository_without_it_classes_fails(self):
        write(self.root / "src" / "main" / "java" / "com" / "kellen" / "App.java", "class App {}\n")

        code, _, err = self.run_checker()

        self.assertEqual(1, code)
        self.assertIn("没有 IT", err)


if __name__ == "__main__":
    unittest.main()
