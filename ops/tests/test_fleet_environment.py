"""环境名与记号：三种写法、整篇替换、模板里不许写死环境名。"""
import argparse
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from fleet_environment import (DEFAULT_ENVIRONMENT, add_environment_argument, apply_environment_name,
                               check_private_environment, default_env_file, environment_names, read_template,
                               resolve_environment)
from render_nacos import render_directory, yaml_documents
import verify_configuration as configuration

NACOS = Path(__file__).resolve().parents[1] / "nacos"
TEMPLATES = sorted(file for file in NACOS.rglob("*") if file.suffix in (".yaml", ".yml", ".json"))


class EnvironmentNameTests(unittest.TestCase):
    def test_three_spellings_come_from_one_name(self):
        self.assertEqual(environment_names("github-test"), {
            "FLEET_ENV": "github-test", "FLEET_ENV_UNDERSCORE": "github_test", "FLEET_ENV_UPPER": "GITHUB_TEST"})

    def test_names_that_cannot_be_a_namespace_a_trust_domain_and_a_dns_label_are_rejected(self):
        for name in ("", "Github-dev", "1dev", "dev-", "dev_test", "dev.test", "a" * 33, None, 7):
            with self.subTest(name=name), self.assertRaises(ValueError):
                environment_names(name)

    def test_shortest_and_longest_names_are_accepted(self):
        self.assertEqual(environment_names("a")["FLEET_ENV_UPPER"], "A")
        self.assertEqual(environment_names("a" * 32)["FLEET_ENV"], "a" * 32)

    def test_private_env_file_drops_the_github_prefix(self):
        self.assertEqual(default_env_file("github-dev").name, "dev.env")
        self.assertEqual(default_env_file("github-test").name, "test.env")
        self.assertEqual(default_env_file("staging").name, "staging.env")


class TokenTests(unittest.TestCase):
    def test_tokens_are_replaced_in_values_keys_and_comments(self):
        text = ("# namespace：${FLEET_ENV}\nseata:\n  vgroup-mapping:\n    ${FLEET_ENV_UNDERSCORE}_tx_group: default\n"
                "group: ${FLEET_ENV_UPPER}_DUBBO\n")
        self.assertEqual(apply_environment_name(text, "github-test"),
                         "# namespace：github-test\nseata:\n  vgroup-mapping:\n    github_test_tx_group: default\n"
                         "group: GITHUB_TEST_DUBBO\n")

    def test_private_placeholders_are_left_for_the_renderer(self):
        self.assertEqual(apply_environment_name("url: ${GITHUB_X:${FLEET_ENV}}", "github-test"),
                         "url: ${GITHUB_X:github-test}")

    def test_a_misspelt_token_is_an_error_not_a_literal(self):
        for text in ("${FLEET_ENVIRONMENT}", "${FLEET_ENV_LOWER}", "${FLEET_ENV:dev}", "${FLEET_ENV"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                apply_environment_name(text, "github-test")


class TemplateTests(unittest.TestCase):
    def test_no_template_spells_an_environment_name_out(self):
        self.assertGreaterEqual(len(TEMPLATES), 23)
        configuration.check_environment_tokens(TEMPLATES)

    def test_a_literal_name_or_a_misspelt_token_fails_the_check(self):
        with tempfile.TemporaryDirectory() as temporary:
            for name, text in (("literal.yaml", "namespace: github-dev\n"), ("underscore.yaml", "db: github_dev_user\n"),
                               ("upper.yaml", "group: GITHUB_DEV_DUBBO\n"), ("misspelt.yaml", "a: ${FLEET_ENV_NAME}\n")):
                file = Path(temporary) / name
                file.write_text(text)
                with self.subTest(name=name), self.assertRaises(AssertionError):
                    configuration.check_environment_tokens([file])
            clean = Path(temporary) / "clean.yaml"
            clean.write_text("namespace: ${FLEET_ENV}\n")
            configuration.check_environment_tokens([clean])

    def test_another_environment_renders_to_valid_documents_without_the_default_name(self):
        for file in TEMPLATES:
            with self.subTest(file=file.name):
                text = read_template(file, "github-test")
                self.assertNotRegex(text.lower(), r"github[-_]dev")
                self.assertNotIn("${FLEET_ENV", text)
                if file.suffix == ".json":
                    json.loads(text)
                else:
                    yaml_documents(text)

    def test_reading_a_template_defaults_to_the_development_environment(self):
        self.assertEqual(json.loads(read_template(NACOS / "catalog.json"))["namespace"], DEFAULT_ENVIRONMENT)
        self.assertEqual(json.loads(read_template(NACOS / "catalog.json", "github-test"))["namespace"], "github-test")


class RenderDirectoryTests(unittest.TestCase):
    def render(self, **options):
        with tempfile.TemporaryDirectory() as temporary:
            source, output = Path(temporary) / "source", Path(temporary) / "output"
            source.mkdir()
            (source / "a.yaml").write_text("# ${FLEET_ENV}\ndb: ${GITHUB_DB_PREFIX:jdbc}/${FLEET_ENV_UNDERSCORE}_user\n"
                                           "${FLEET_ENV_UNDERSCORE}_group: ${GITHUB_SECRET}\n")
            render_directory(source, output, {"GITHUB_SECRET": "s3"}, **options)
            return (output / "a.yaml").read_text()

    def test_the_environment_name_is_applied_before_private_values(self):
        self.assertEqual(self.render(environment_name="github-test"),
                         '# github-test\ndb: "jdbc/github_test_user"\ngithub_test_group: "s3"\n')

    def test_rendering_without_a_name_gives_the_development_environment(self):
        self.assertEqual(self.render(), '# github-dev\ndb: "jdbc/github_dev_user"\ngithub_dev_group: "s3"\n')


class PrivateEnvironmentTests(unittest.TestCase):
    def test_the_file_must_name_the_environment_it_belongs_to(self):
        check_private_environment({"GITHUB_NACOS_NAMESPACE": "github-test"}, "github-test")
        for values in ({}, {"GITHUB_NACOS_NAMESPACE": "github-dev"}, {"GITHUB_NACOS_NAMESPACE": ""}):
            with self.subTest(values=values), self.assertRaises(ValueError):
                check_private_environment(values, "github-test")

    def test_old_development_only_keys_are_refused(self):
        for key in ("GITHUB_NACOS_DEV_SERVER_ADDR", "GITHUB_NACOS_DEV_NAMESPACE"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                check_private_environment({"GITHUB_NACOS_NAMESPACE": "github-dev", key: "x"}, "github-dev")


class CommandLineTests(unittest.TestCase):
    def parse(self, arguments, writing):
        parser = argparse.ArgumentParser()
        add_environment_argument(parser, writes=("publish",))
        with contextlib.redirect_stderr(io.StringIO()):
            return resolve_environment(parser.parse_args(arguments), parser, writing=writing)

    def test_reading_defaults_to_the_development_environment(self):
        self.assertEqual(self.parse([], writing=False), "github-dev")
        self.assertEqual(self.parse(["--env", "github-test"], writing=False), "github-test")

    def test_writing_needs_the_environment_spelt_out(self):
        with self.assertRaises(SystemExit):
            self.parse([], writing=True)
        self.assertEqual(self.parse(["--env", "github-dev"], writing=True), "github-dev")

    def test_an_invalid_name_is_refused(self):
        with self.assertRaises(SystemExit):
            self.parse(["--env", "Github_Dev"], writing=False)


class RenderedDirectoryTests(unittest.TestCase):
    def test_rendered_files_are_published_only_to_the_environment_they_were_rendered_for(self):
        import sync_nacos
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary) / "DEFAULT_GROUP"
            directory.mkdir()
            (directory / "a.yaml").write_text("# dataId：a.yaml | group：DEFAULT_GROUP | namespace：github-test\na: 1\n")
            sync_nacos.check_rendered_for(directory, "DEFAULT_GROUP", "github-test")
            with self.assertRaisesRegex(ValueError, "a.yaml"):
                sync_nacos.check_rendered_for(directory, "DEFAULT_GROUP", "github-dev")
            with self.assertRaisesRegex(ValueError, "a.yaml"):
                sync_nacos.check_rendered_for(directory, "DEFAULT_GROUP", "github-tes")
            with self.assertRaisesRegex(ValueError, "a.yaml"):
                sync_nacos.check_rendered_for(directory, "FLEET_SECURITY", "github-test")
            (directory / "a.yaml").write_text("# dataId：a.yaml | group：DEFAULT_GROUP | namespace：github-test\n"
                                              "a: ${FLEET_ENV}\n")
            with self.assertRaisesRegex(ValueError, "a.yaml"):
                sync_nacos.check_rendered_for(directory, "DEFAULT_GROUP", "github-test")


if __name__ == "__main__":
    unittest.main()
