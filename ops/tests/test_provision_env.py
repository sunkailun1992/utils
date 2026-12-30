"""命令行 provision_env.py：参数文件、SQL 与 mqadmin 命令行、服务的环境变量。置备逻辑本身在 test_fleet_provision.py 里核对。"""
import contextlib
import io
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TESTS = Path(__file__).resolve().parent
sys.path[:0] = [str(TESTS), str(TESTS.parent / "scripts")]
import provision_env
import fleet_provision as provision
from test_fleet_provision import ENGINE, GATEWAY, MONITORING, SERVER, certificate, filled, generated


class Terminal(io.StringIO):
    def isatty(self):
        return True


class CommandCase(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()

    def run_command(self, *arguments, out=None):
        out, error = out or io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = provision_env.main([str(argument) for argument in arguments])
        return code, out.getvalue() + error.getvalue()

    def write(self, name="github-test", values=None):
        path = self.root / (name + ".env")
        provision.write_private(path, provision.environment_text(name, values or filled(name)))
        return path


class NameTests(CommandCase):
    def test_names_can_be_read_by_people_and_by_scripts(self):
        code, output = self.run_command("names", "--env", "github-ci", "--json")
        self.assertEqual((0, dict(provision.derived_names("github-ci"))), (code, json.loads(output)))
        self.assertIn("databases：github_ci_user、github_ci_message", self.run_command("names", "--env", "github-ci")[1])
        self.assertEqual(2, self.run_command("names", "--env", "Github_CI")[0])


class EnvironmentFileTests(CommandCase):
    def test_unknown_addresses_are_left_to_the_operator_and_then_kept(self):
        path = self.root / "private" / "github-test.env"
        code, output = self.run_command("init-env-file", "--env", "github-test", "--out", path,
                                        "--set", "GITHUB_NACOS_SERVER_ADDR=192.0.2.10:8848")
        self.assertEqual(0, code, output)
        values = provision.read_environment(path, "github-test")
        self.assertEqual(["192.0.2.10:8848", "", "5432"], [values[key] for key in (
            "GITHUB_NACOS_SERVER_ADDR", "GITHUB_POSTGRESQL_HOST", "GITHUB_POSTGRESQL_PORT")])
        self.assertIn("GITHUB_POSTGRESQL_HOST", output)
        for value in generated(values):
            self.assertNotIn(value, output)

        text = path.read_text(encoding="utf-8").replace("GITHUB_POSTGRESQL_HOST=\n", "GITHUB_POSTGRESQL_HOST=192.0.2.20\n")
        path.write_text(text, encoding="utf-8")
        code, output = self.run_command("init-env-file", "--env", "github-test", "--out", path)
        self.assertEqual((0, text), (code, path.read_text(encoding="utf-8")))
        self.assertIn("没有变化", output)

    def test_the_redis_database_is_always_written(self):
        path = self.root / "github-test.env"
        arguments = ("init-env-file", "--env", "github-test", "--out", path)
        code, output = self.run_command(*arguments)
        self.assertEqual((0, "0"), (code, provision.read_environment(path, "github-test")["GITHUB_REDIS_DATABASE"]))
        self.assertIn("GITHUB_REDIS_DATABASE", output)  # 写了 0 要说一声：这个实例可能还有别人在用
        text = path.read_text(encoding="utf-8")
        # 键在但没有值、连键都没有，都补上；填过的不动，也不再提
        for line, expected in (("GITHUB_REDIS_DATABASE=\n", "0"), ("", "0"), ("GITHUB_REDIS_DATABASE=7\n", "7")):
            with self.subTest(line=line):
                path.write_text(text.replace("GITHUB_REDIS_DATABASE=0\n", line), encoding="utf-8")
                code, output = self.run_command(*arguments)
                self.assertEqual((0, expected), (code, provision.read_environment(path, "github-test")["GITHUB_REDIS_DATABASE"]))
                self.assertEqual(expected == "0", "GITHUB_REDIS_DATABASE" in output)

    def test_an_application_password_decided_beforehand_is_kept(self):
        """应用账号的口令有时先定好（服务引导配置里的缺省值就是），建账号要用同一个值：第一次用 --set 给，或者已经在文件里。"""
        decided = "decided-beforehand"
        for given, extra in (("set", ("--set", f"GITHUB_NACOS_PASSWORD={decided}")), ("file", ())):
            with self.subTest(given=given):
                path = self.root / given / "github-test.env"
                if given == "file":
                    provision.write_private(path, f"GITHUB_NACOS_NAMESPACE=github-test\nGITHUB_NACOS_PASSWORD={decided}\n")
                code, output = self.run_command("init-env-file", "--env", "github-test", "--out", path, *extra)
                self.assertEqual(0, code, output)
                values = provision.read_environment(path, "github-test")
                self.assertEqual(("github-test-app", decided), (values["GITHUB_NACOS_USERNAME"], values["GITHUB_NACOS_PASSWORD"]))
                self.assertEqual(set(provision.KNOWN_KEYS), set(values))
                new = next(line for line in output.splitlines() if "新生成的私有值" in line)
                self.assertIn("GITHUB_POSTGRESQL_USER_PASSWORD", new)
                self.assertNotIn("GITHUB_NACOS_PASSWORD", new)
                self.assertNotIn(decided, output)
                self.assertIn("没有变化", self.run_command("init-env-file", "--env", "github-test", "--out", path)[1])

    def test_shared_middleware_gives_its_addresses_but_not_its_accounts(self):
        source, path = self.write("github-dev"), self.root / "github-test.env"
        arguments = ("init-env-file", "--env", "github-test", "--out", path, "--share-infra-from", source)
        for extra in ((), ("--set", "GITHUB_REDIS_DATABASE=0")):  # 没给，或者与 github-dev 相同
            with self.subTest(extra=extra):
                code, output = self.run_command(*arguments, *extra)
                self.assertEqual(2, code)
                self.assertIn("逻辑库号", output)
                self.assertFalse(path.exists())
        self.assertEqual(0, self.run_command(*arguments, "--set", "GITHUB_REDIS_DATABASE=13")[0])
        theirs, before = provision.read_environment(source), provision.read_environment(path, "github-test")
        for key in ("GITHUB_POSTGRESQL_HOST", "GITHUB_REDIS_PASSWORD", "GITHUB_NACOS_ADMIN_PASSWORD"):
            self.assertEqual(theirs[key], before[key])
        self.assertEqual(set(), set(generated(theirs)) & set(generated(before)))

        moved = provision.derived_values("github-dev", dict(SERVER, MW_ADVERTISE_HOST="mw.example.test"))
        provision.write_private(source, provision.environment_text("github-dev", dict(theirs, **moved)))
        self.assertEqual(0, self.run_command(*arguments)[0])
        after = provision.read_environment(path, "github-test")
        self.assertEqual("https://mw.example.test:8443/realms/github-test", after["GITHUB_KEYCLOAK_ISSUER_URI"])
        self.assertEqual((generated(before), "13"), (generated(after), after["GITHUB_REDIS_DATABASE"]))

    def test_nothing_private_is_written_into_a_checkout(self):
        (self.root / "checkout" / ".git").mkdir(parents=True)
        inside, environment, bundle = self.root / "checkout" / "deploy", self.write(), self.root / "bundle.pem"
        bundle.write_text(certificate(b"root"))
        for arguments in (("init-env-file", "--env", "github-test", "--out", inside / "x.env"),
                          ("service-env", "--env", "github-test", "--env-file", environment, "--format", "compose", "--out", inside,
                           "--trust-bundle", bundle)):
            with self.subTest(command=arguments[0]):
                code, output = self.run_command(*arguments)
                self.assertEqual(2, code)
                self.assertIn("Git", output)
                self.assertFalse(inside.exists())


class PipedOutputTests(CommandCase):
    def test_texts_with_passwords_go_to_a_pipe_and_never_to_a_terminal(self):
        values = filled()
        path = self.write(values=values)
        for command, text in (("postgres", provision.postgres_sql("github-test", values)),
                              ("rocketmq", provision.rocketmq_commands("github-test", values))):
            with self.subTest(command=command):
                self.assertEqual((0, text), self.run_command(command, "--env", "github-test", "--env-file", path))
                terminal = Terminal()
                self.assertEqual(2, self.run_command(command, "--env", "github-test", "--env-file", path, out=terminal)[0])
                self.assertEqual("", terminal.getvalue())
                code, output = self.run_command(command, "--env", "github-dev", "--env-file", path)
                self.assertEqual(2, code)
                self.assertIn("不是 github-dev", output)


class NacosTests(CommandCase):
    def run_nacos(self, behaviour, *arguments):
        path = self.write(values=self.values)
        with mock.patch.object(provision_env, "provision_nacos", side_effect=behaviour) as nacos:
            return self.run_command("nacos", "--env", "github-test", "--env-file", path, *arguments) + (nacos,)

    def setUp(self):
        super().setUp()
        self.values = filled()

    def test_progress_is_shown_without_the_password(self):
        def provisioned(name, values, dry_run, say):
            say("应用账号的口令是 " + values["GITHUB_NACOS_PASSWORD"])
            return 3
        code, output, nacos = self.run_nacos(provisioned, "--dry-run")
        self.assertEqual(0, code)
        self.assertIn("应用账号的口令是 ***\n", output)
        self.assertIn("会改动 3 处", output)
        self.assertEqual(("github-test", dict(self.values), True),
                         (nacos.call_args[0][0], dict(nacos.call_args[0][1]), nacos.call_args[1]["dry_run"]))

    def test_the_exit_code_tells_why_it_stopped(self):
        for expected in (1, 3):
            self.assertEqual(expected, self.run_nacos(provision.ProvisionError("没有成功", expected))[0])


class ServiceEnvironmentTests(CommandCase):
    def setUp(self):
        super().setUp()
        self.values = filled(GITHUB_FLEET_HTTP_ANONYMOUS_PROBES="true", GITHUB_GOOGLE_API_KEY="google-key",
                             GITHUB_DEEPSEEK_API_KEY="deepseek-key", GITHUB_QWEN_API_KEY="qwen-key", GITHUB_RAG_QWEN_API_KEY="rag-key",
                             GITHUB_MYBATIS_GRANT="someone", GITHUB_MYBATIS_LICENSE="licence-text")
        self.path = self.write(values=self.values)
        self.bundle, self.extra = self.root / "trust-bundle.pem", self.root / "bootstrap-ca.pem"
        self.bundle.write_text(certificate(b"root of the service identities"))
        self.extra.write_text(certificate(b"authority of the keycloak certificate"))

    def service_env(self, kind, *arguments):
        return self.run_command("service-env", "--env", "github-test", "--env-file", self.path, "--format", kind,
                                "--out", self.root / "out" / kind, "--trust-bundle", self.bundle, *arguments)

    def test_both_forms_are_private_complete_and_repeatable(self):
        admin = self.values["GITHUB_NACOS_ADMIN_PASSWORD"]
        for kind, build in (("compose", provision.compose_service_files), ("k8s", provision.k8s_service_files)):
            with self.subTest(kind=kind):
                code, output = self.service_env(kind, "--extra-ca", self.extra)
                self.assertEqual(0, code, output)
                out = self.root / "out" / kind
                written = {file.name: file.read_text(encoding="utf-8") for file in out.iterdir()}
                self.assertEqual(dict(build("github-test", self.values, self.bundle.read_text(), self.extra.read_text())), written)
                self.assertEqual({0o600}, {file.stat().st_mode & 0o777 for file in out.iterdir()})
                self.assertEqual(0o700, out.stat().st_mode & 0o777)
                self.assertNotIn(admin, "".join(written.values()))
                for value in generated(self.values) + [admin, "google-key"]:
                    self.assertNotIn(value, output)
                self.assertNotIn("注意", output)
                self.assertIn("没有变化", self.service_env(kind, "--extra-ca", self.extra)[1])

    def test_the_operator_is_told_what_will_not_work_yet(self):
        provision.write_private(self.path, provision.environment_text("github-test", filled()))
        code, output = self.service_env("compose")
        self.assertEqual(0, code)
        self.assertIn("GITHUB_FLEET_HTTP_ANONYMOUS_PROBES 不是 true", output)
        self.assertIn("GITHUB_RAG_QWEN_API_KEY", output)
        self.assertIn("没有给全 mybatis-mate 的授权", output)

    def test_a_closed_group_leaves_none_of_its_files_behind(self):
        """分组关了还留着它的文件，带着叠加文件的服务会照旧去连没在跑的组件；删掉以后它们当场报缺文件。"""
        folder = self.root / "out" / "compose"
        server = {**SERVER, **GATEWAY, **MONITORING, **ENGINE, "MW_PROFILES": "vector,graph,ai,engine,monitoring"}
        derived = provision.derived_values("github-test", server)
        opened = provision.build_environment("github-test", self.values, derived, {}, "0")[0]
        names = {name for files in provision.GROUP_FILES.values() for name in files}
        for values, expected in ((opened, names), (self.values, set()), (self.values, set())):
            provision.write_private(self.path, provision.environment_text("github-test", values))
            before = {name for name in names if (folder / name).exists()}
            code, output = self.service_env("compose")
            with self.subTest(before=len(before), expected=len(expected)):
                self.assertEqual((0, expected), (code, {name for name in names if (folder / name).exists()}), output)
                self.assertEqual(before - expected, set(re.findall(r"删掉了上次留下的 ([a-z.-]+)", output)))
                for secret in ("otlp-secret", "engine-secret", "neo4j-secret", opened["GITHUB_RAG_OCR_KEY"]):
                    self.assertNotIn(secret, output)

    def test_a_form_has_exactly_one_way_to_get_its_identity(self):
        for kind, own, other in (("compose", "approle", "kubernetes"), ("k8s", "kubernetes", "approle")):
            with self.subTest(kind=kind):
                self.assertEqual(2, self.service_env(kind, "--bootstrap", other)[0])
                self.assertFalse((self.root / "out" / kind).exists())
                self.assertEqual(0, self.service_env(kind, "--bootstrap", own)[0])

    def test_a_missing_bundle_is_refused(self):
        self.bundle.unlink()
        code, output = self.service_env("compose")
        self.assertEqual(2, code)
        self.assertIn("trust-bundle.pem", output)


if __name__ == "__main__":
    unittest.main()
