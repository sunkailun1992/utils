"""tls-init 的脚本：在临时目录里真用 openssl 跑，核对建了什么、归谁、第二次执行不动什么、换地址只重签什么、哪些情况停下不往下走。"""
import hashlib
import ssl
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import middleware_init_harness
from middleware_init_harness import Host, openssl, run_openssl

FILES = """
openbao/config/openbao.hcl
openbao/operator/identity-root.key
openbao/operator/identity-root.pem
openbao/run/agent.hcl
openbao/run/serve.sh
openbao/seal/prod-a-1.key
openbao/tls/ca.pem
openbao/tls/server.key
openbao/tls/server.pem
public/bootstrap-ca.pem
public/trust-bundle.pem
public/trust-bundle.sha256
tls/bootstrap-ca.key
tls/bootstrap-ca.pem
tls/identity/home-env
tls/identity/intermediate.key
tls/identity/intermediate.pem
tls/identity/root.pem
tls/keycloak/san.txt
tls/keycloak/server.key
tls/keycloak/server.pem
tls/openbao/san.txt
tls/openbao/server.key
tls/openbao/server.pem
tls/rustfs/rustfs_cert.pem
tls/rustfs/rustfs_key.pem
tls/rustfs/san.txt
""".split()


class HarnessTests(unittest.TestCase):
    def test_a_missing_openssl_is_named_and_never_reaches_a_command_line(self):
        with mock.patch.object(middleware_init_harness, "openssl", return_value=None), \
                tempfile.TemporaryDirectory() as work:
            with self.assertRaisesRegex(FileNotFoundError, "没有 openssl"):
                run_openssl("version")
            with self.assertRaisesRegex(FileNotFoundError, "没有 openssl"):
                Host(work)


@unittest.skipIf(openssl() is None, "没有 openssl")
class TlsInitTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.host = Host(work.name)
        self.data = self.host.data

    def start(self, home="prod-a", host="mw.example.test"):
        return self.host.run("tls/init.sh", home=home, MW_ADVERTISE_HOST=host)

    def succeed(self, **options):
        result = self.start(**options)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return result.stdout

    def refuse(self, reason, **options):
        """停下并说明原因，已有的文件一个都没动。"""
        before = self.host.snapshot()
        result = self.start(**options)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(reason, result.stderr)
        self.assertEqual(self.host.snapshot(), before)

    def test_first_run_creates_everything_and_shows_no_key(self):
        output = self.succeed()
        files = self.host.snapshot()
        self.assertEqual(sorted(files), FILES)
        for name, (_, _, mode) in files.items():
            if name.endswith((".key", "_key.pem")):
                self.assertEqual(mode, 0o600, name)
        for name in ("openbao/audit", "openbao/plugins", "openbao/state"):
            self.assertTrue((self.data / name).is_dir(), name)
        self.assertNotIn("PRIVATE KEY", output)

    def test_server_certificates_cover_every_name_they_are_reached_by(self):
        self.succeed()
        for certificate, names in (("tls/keycloak/server.pem", ("keycloak", "localhost", "mw.example.test")),
                                   ("tls/openbao/server.pem", ("openbao", "openbao.prod-a.internal", "mw.example.test")),
                                   ("tls/rustfs/rustfs_cert.pem", ("rustfs", "localhost", "mw.example.test"))):
            for name in names:
                self.assertTrue(self.host.verifies(certificate, "public/bootstrap-ca.pem", "-verify_hostname", name), name)
            self.assertFalse(self.host.verifies(certificate, "public/bootstrap-ca.pem", "-verify_hostname", "other.test"))

    def test_an_ipv4_address_is_written_as_an_ip_name(self):
        self.succeed(host="192.0.2.10")
        self.assertTrue(self.host.verifies("tls/keycloak/server.pem", "public/bootstrap-ca.pem", "-verify_ip", "192.0.2.10"))

    def test_the_intermediate_can_only_issue_names_of_the_home_environment(self):
        self.succeed()
        self.assertTrue(self.host.verifies("tls/identity/intermediate.pem", "public/trust-bundle.pem"))
        for names, allowed in (("DNS:user.prod-a.internal,URI:spiffe://prod-a/user", True),
                               ("DNS:user.prod-b.internal,URI:spiffe://prod-a/user", False),
                               ("DNS:user.prod-a.internal,URI:spiffe://prod-b/user", False)):
            self.host.sign("tls/leaf.pem", "tls/openbao/server.key", "tls/identity/intermediate.pem",
                           "tls/identity/intermediate.key", names, 1)
            self.assertEqual(self.host.verifies("tls/leaf.pem", "public/trust-bundle.pem", "-untrusted",
                                                self.data / "tls/identity/intermediate.pem"), allowed, names)

    def test_public_material_is_one_root_and_its_der_fingerprint(self):
        """fleet-identity 只收一张根，并按它 DER 编码的 SHA-256 核对。"""
        self.succeed()
        bundle = (self.data / "public/trust-bundle.pem").read_text()
        self.assertEqual(bundle.count("BEGIN CERTIFICATE"), 1)
        self.assertEqual(bundle, (self.data / "openbao/operator/identity-root.pem").read_text())
        self.assertEqual((self.data / "public/trust-bundle.sha256").read_text(),
                         hashlib.sha256(ssl.PEM_cert_to_DER_cert(bundle)).hexdigest() + "\n")
        # OpenBao 自己核对监听证书时两张都认，换证书前后健康检查都通过
        self.assertEqual((self.data / "openbao/tls/ca.pem").read_text(),
                         (self.data / "public/bootstrap-ca.pem").read_text() + bundle)

    def test_a_damaged_root_is_not_published(self):
        """读不出证书时停下，不会给空内容算一个指纹。"""
        self.succeed()
        (self.data / "tls/identity/root.pem").write_text("damaged\n")
        self.refuse("openssl x509 失败")

    def test_openbao_config_is_rendered_and_its_seal_key_is_64_hex_digits(self):
        self.succeed()
        config = (self.data / "openbao/config/openbao.hcl").read_text(encoding="utf-8")
        self.assertIn('current_key_id = "prod-a-1"', config)
        self.assertIn('current_key    = "file:///openbao/seal/prod-a-1.key"', config)
        self.assertIn('api_addr = "https://openbao.prod-a.internal:8200"', config)
        self.assertNotIn("__", config)
        # static 封印按长度认格式：多一个换行就不是十六进制的 32 字节了
        self.assertRegex((self.data / "openbao/seal/prod-a-1.key").read_text(), r"\A[0-9a-f]{64}\Z")

    def test_files_belong_to_the_users_of_the_official_images(self):
        self.succeed()
        for name, owner in {"tls/keycloak/server.key": "1000:0", "openbao/tls/server.key": "100:1000",
                            "openbao/seal/prod-a-1.key": "100:1000", "openbao/audit": "100:1000",
                            "openbao/config/openbao.hcl": "0:1000", "openbao/run": "0:1000", "openbao/run/serve.sh": "0:1000",
                            "openbao/run/agent.hcl": "0:1000", "tls/bootstrap-ca.key": "0:0",
                            "tls/identity/intermediate.key": "0:0", "tls/rustfs": "10001:10001",
                            "tls/rustfs/rustfs_key.pem": "10001:10001"}.items():
            self.assertEqual(self.host.owner(name), owner, name)

    def test_the_output_for_the_operator_belongs_to_whoever_deployed(self):
        """数据根归 root（用 sudo 建的）时看部署目录是谁的。"""
        for data, deploy, expected in (("1000:1000", "0:0", "1000:1000"), ("0:0", "1001:1001", "1001:1001"),
                                       ("0:0", "0:0", "0:0")):
            with tempfile.TemporaryDirectory() as work:
                host = Host(work, data_owner=data, deploy_owner=deploy)
                self.assertEqual(host.run("tls/init.sh", MW_ADVERTISE_HOST="mw.example.test").returncode, 0)
                self.assertEqual(host.owner("openbao/operator"), expected)
                self.assertEqual(host.owner("openbao/operator/identity-root.key"), expected)

    def test_second_run_rewrites_nothing(self):
        self.succeed()
        before = self.host.snapshot()
        output = self.succeed()
        self.assertEqual(self.host.snapshot(), before)
        self.assertNotIn("已签", output)
        self.assertNotIn("已建", output)

    def test_a_new_advertised_host_only_reissues_the_bootstrap_certificates(self):
        self.succeed()
        before = self.host.snapshot()
        self.succeed(host="192.0.2.10")
        after = self.host.snapshot()
        self.assertEqual(sorted(name for name in after if after[name] != before[name]),
                         [f"tls/{name}/{file}" for name in ("keycloak", "openbao")
                          for file in ("san.txt", "server.key", "server.pem")]
                         + [f"tls/rustfs/{file}" for file in ("rustfs_cert.pem", "rustfs_key.pem", "san.txt")])

    def test_a_bootstrap_certificate_is_reissued_before_it_expires(self):
        self.succeed()
        self.host.sign("tls/keycloak/server.pem", "tls/keycloak/server.key", "tls/bootstrap-ca.pem", "tls/bootstrap-ca.key",
                       "DNS:keycloak", 59)
        self.assertIn("60 天内到期", self.succeed())
        self.assertTrue(self.host.verifies("tls/keycloak/server.pem", "public/bootstrap-ca.pem",
                                           "-verify_hostname", "mw.example.test"))
        self.assertIn("keycloak 的引导证书不用换", self.succeed())

    def test_a_lost_bootstrap_ca_key_stops_until_the_operator_decides(self):
        self.succeed()
        (self.data / "tls/bootstrap-ca.key").unlink()
        self.refuse("没有它的私钥")
        (self.data / "tls/bootstrap-ca.pem").unlink()
        old = (self.data / "public/bootstrap-ca.pem").read_bytes()
        self.assertIn("不是当前引导 CA 签的", self.succeed())
        self.assertNotEqual((self.data / "public/bootstrap-ca.pem").read_bytes(), old)
        self.assertTrue(self.host.verifies("tls/keycloak/server.pem", "public/bootstrap-ca.pem"))

    def test_the_home_environment_of_existing_data_cannot_change(self):
        self.succeed()
        self.refuse("MW_HOME_ENV 不能改成 prod-b", home="prod-b")

    def test_unusable_names_are_refused_before_anything_is_created(self):
        for home in ("", "Prod", "1prod", "prod-", "prod_a", "a" * 33):
            self.refuse("MW_HOME_ENV", home=home)
        for host in ("", "2001:db8::1", "mw.example.test:8443", "https://mw.example.test", "mw example"):
            self.refuse("MW_ADVERTISE_HOST", host=host)
        self.assertEqual(list(self.data.iterdir()), [])

    def test_an_edited_openbao_config_is_kept_and_its_seal_key_must_exist(self):
        """换封印密钥要改这份配置，盖回模板就解不开封了。"""
        self.succeed()
        config = self.data / "openbao/config/openbao.hcl"
        config.write_text(config.read_text(encoding="utf-8").replace("prod-a-1", "prod-a-2"), encoding="utf-8")
        self.refuse("封印密钥 openbao/seal/prod-a-2.key 不见了")
        (self.data / "openbao/seal/prod-a-2.key").write_text("0" * 64)
        before = self.host.snapshot()
        self.assertIn("保留现有的", self.succeed())
        self.assertEqual(self.host.snapshot(), before)

    def listener_from_pki(self, days):
        self.host.sign("openbao/tls/server.pem", "openbao/tls/server.key", "tls/identity/intermediate.pem",
                       "tls/identity/intermediate.key", "URI:spiffe://prod-a/openbao", days)

    def test_the_listener_certificate_is_only_replaced_when_it_cannot_be_used(self):
        self.succeed()
        certificate, key = self.data / "openbao/tls/server.pem", self.data / "openbao/tls/server.key"
        bootstrap = (self.data / "tls/openbao/server.pem").read_bytes()
        self.listener_from_pki(11)
        before = self.host.snapshot()
        self.assertIn("监听证书在位", self.succeed())
        self.assertEqual(self.host.snapshot(), before)
        self.listener_from_pki(-1)
        self.assertIn("先用引导证书", self.succeed())
        self.assertEqual(certificate.read_bytes(), bootstrap)
        run_openssl("genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", key)
        self.assertIn("先用引导证书", self.succeed())
        self.assertEqual(key.read_bytes(), (self.data / "tls/openbao/server.key").read_bytes())

    def test_a_listener_with_less_than_ten_days_left_is_marked_until_it_is_replaced(self):
        """openbao-init 看这个记号决定续不续签；够用的时候不留文件。"""
        self.succeed()
        certificate, due = self.data / "openbao/tls/server.pem", self.data / "openbao/state/listener-due"
        for days, marked in ((11, False), (9, True), (11, False)):
            self.listener_from_pki(days)
            content = certificate.read_bytes()
            self.succeed()
            self.assertEqual((due.exists(), certificate.read_bytes()), (marked, content), days)

    def test_the_scripts_openbao_runs_follow_the_deployed_version(self):
        self.succeed()
        for name in ("agent.hcl", "serve.sh"):
            copy = self.data / "openbao/run" / name
            copy.write_text("旧版本", encoding="utf-8")
        self.succeed()
        for name in ("agent.hcl", "serve.sh"):
            self.assertEqual((self.data / "openbao/run" / name).read_bytes(),
                             (middleware_init_harness.INIT / "openbao" / name).read_bytes(), name)


if __name__ == "__main__":
    unittest.main()
