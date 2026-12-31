"""tls-init 的脚本：在临时目录里真用 openssl 跑，核对建了什么、归谁、第二次执行不动什么、换地址只重签什么、哪些情况停下不往下走。"""
import hashlib
import shutil
import ssl
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import middleware_init_harness
from middleware_init_harness import Host, openssl, run_openssl
from test_check_engine import certificate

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
public/rustfs-names.txt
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
tls/web/cert.pem
tls/web/key.pem
tls/web/san.txt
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
class TlsInitCase(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.host = Host(work.name)
        self.data = self.host.data

    def start(self, home="prod-a", host="mw.example.test", public=""):
        return self.host.run("tls/init.sh", home=home, MW_ADVERTISE_HOST=host, MW_PUBLIC_HOST=public)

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


class TlsInitTests(TlsInitCase):
    def test_first_run_creates_everything_and_shows_no_key(self):
        output = self.succeed()
        files = self.host.snapshot()
        self.assertEqual(sorted(files), FILES)
        for name, (_, _, mode) in files.items():
            if name.endswith((".key", "key.pem")):
                self.assertEqual(mode, 0o600, name)
        for name in ("openbao/audit", "openbao/plugins", "openbao/state"):
            self.assertTrue((self.data / name).is_dir(), name)
        self.assertNotIn("PRIVATE KEY", output)

    def test_server_certificates_cover_every_name_they_are_reached_by(self):
        self.succeed()
        for certificate, names in (("tls/keycloak/server.pem", ("keycloak", "localhost", "mw.example.test")),
                                   ("tls/openbao/server.pem", ("openbao", "openbao.prod-a.internal", "mw.example.test")),
                                   ("tls/rustfs/rustfs_cert.pem", ("rustfs", "localhost", "mw.example.test")),
                                   ("tls/web/cert.pem", ("admin-web", "localhost", "mw.example.test"))):
            for name in names:
                self.assertTrue(self.host.verifies(certificate, "public/bootstrap-ca.pem", "-verify_hostname", name), name)
            self.assertFalse(self.host.verifies(certificate, "public/bootstrap-ca.pem", "-verify_hostname", "other.test"))

    def test_an_ipv4_address_is_written_as_an_ip_name(self):
        self.succeed(host="192.0.2.10")
        self.assertTrue(self.host.verifies("tls/keycloak/server.pem", "public/bootstrap-ca.pem", "-verify_ip", "192.0.2.10"))

    def test_the_public_name_is_added_where_browsers_connect(self):
        """登录页、对象存储与管理后台，内网地址与公开域名都打得开。OpenBao 只有服务连，证书不动；域名就是对外地址的，也不用重签。"""
        self.succeed()
        before = self.host.snapshot()
        self.succeed(public="mw.example.test")
        self.assertEqual(before, self.host.snapshot())
        self.succeed(public="fleet.example.test")
        after = self.host.snapshot()
        self.assertEqual({"keycloak", "rustfs", "rustfs-names.txt", "web"}, {name.split("/")[1] for name in after if after[name] != before[name]})
        for path in ("tls/keycloak/server.pem", "tls/rustfs/rustfs_cert.pem", "tls/web/cert.pem"):
            for name in ("mw.example.test", "fleet.example.test"):
                with self.subTest(certificate=path, name=name):
                    self.assertTrue(self.host.verifies(path, "public/bootstrap-ca.pem", "-verify_hostname", name))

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
                            "tls/rustfs/rustfs_key.pem": "10001:10001", "tls/web": "101:101", "tls/web/key.pem": "101:101",
                            "tls/public": "0:0"}.items():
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
                         ["public/rustfs-names.txt"]
                         + [f"tls/{name}/{file}" for name in ("keycloak", "openbao")
                          for file in ("san.txt", "server.key", "server.pem")]
                         + [f"tls/rustfs/{file}" for file in ("rustfs_cert.pem", "rustfs_key.pem", "san.txt")]
                         + [f"tls/web/{file}" for file in ("cert.pem", "key.pem", "san.txt")])

    def test_a_bootstrap_certificate_is_reissued_before_it_expires(self):
        """停了很久、已经过期的也一样，说的原因也是到期。"""
        self.succeed()
        for days in (59, -1):
            with self.subTest(days=days):
                self.host.sign("tls/keycloak/server.pem", "tls/keycloak/server.key", "tls/bootstrap-ca.pem", "tls/bootstrap-ca.key",
                               "DNS:keycloak", days)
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
        for public in ("https://fleet.example.test", "fleet.example.test:443", "fleet example"):
            self.refuse("MW_PUBLIC_HOST", public=public)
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


class OfficialCertificateTests(TlsInitCase):
    """放进 tls/public 的正式证书：登录页、对象存储与管理后台换成它，拿走就退回自己签的。

    镜像里可能自带一批公共 CA，所以这里的几个根证书都放进系统信任的目录：核对时只能认给它的那一张。"""

    NAME = "fleet.example.test"
    CERTIFICATES = ("tls/keycloak/server.pem", "tls/web/cert.pem", f"tls/rustfs/{NAME}/rustfs_cert.pem")
    KEYS = {"tls/keycloak/server.key": "1000:0", "tls/web/key.pem": "101:101", f"tls/rustfs/{NAME}/rustfs_key.pem": "10001:10001"}

    @classmethod
    def setUpClass(cls):
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        cls.issued, cls.trusted = Path(folder.name) / "issued", Path(folder.name) / "trusted"
        authority = ("basicConstraints=critical,CA:TRUE", "keyUsage=critical,keyCertSign")
        for name, issuer in (("root", None), ("middle", "root"), ("other", None)):
            certificate(cls.issued / name, "official " + name, authority, issuer and cls.issued / issuer)
        for name, names, purpose, issuer in (
                ("leaf", "DNS:" + cls.NAME, "serverAuth", "middle"), ("wildcard", "DNS:*.example.test", "serverAuth", "middle"),
                ("direct", "DNS:" + cls.NAME, "serverAuth", "root"), ("stranger", "DNS:other.example.test", "serverAuth", "middle"),
                ("client", "DNS:" + cls.NAME, "clientAuth", "middle")):
            certificate(cls.issued / name, name, ("subjectAltName=" + names, "extendedKeyUsage=" + purpose), cls.issued / issuer)
        # 域名只写在 CN 里的老写法：openssl 核对名字时还认，浏览器与 Go 早就不认了。
        certificate(cls.issued / "common", cls.NAME, ("extendedKeyUsage=serverAuth",), cls.issued / "middle")
        cls.trusted.mkdir()
        for name in ("root", "other"):
            (cls.trusted / (name + ".pem")).write_text(cls.text(name))
        run_openssl("rehash", cls.trusted)

    @classmethod
    def text(cls, name, part="cert.pem"):
        return (cls.issued / name / part).read_text()

    def start(self, home="prod-a", host="mw.example.test", public=""):
        return self.host.run("tls/init.sh", home=home, MW_ADVERTISE_HOST=host, MW_PUBLIC_HOST=public, SSL_CERT_DIR=str(self.trusted))

    def place(self, leaf="leaf", chain=("middle",), ca="root", key=None):
        """照发证机构给的样子放好：证书后面跟着中间证书，根证书另放一个文件。"""
        for name, text in (("cert.pem", "".join(map(self.text, (leaf, *chain)))), ("key.pem", key or self.text(leaf, "key.pem")),
                           ("ca.pem", self.text(ca))):
            (self.data / "tls/public" / name).write_text(text)

    def take_away(self):
        for path in (self.data / "tls/public").iterdir():
            path.unlink()

    def test_it_is_used_where_browsers_connect_and_nowhere_else(self):
        self.succeed(public=self.NAME)
        before = self.host.snapshot()
        self.place()
        placed = {name for name in self.host.snapshot() if name.startswith("tls/public/")}
        output = self.succeed(public=self.NAME)
        after = self.host.snapshot()
        self.assertEqual({*self.CERTIFICATES, *self.KEYS, f"tls/rustfs/{self.NAME}/.tls-init", "public/bootstrap-ca.pem", "public/rustfs-names.txt",
                          *placed}, {name for name in after if after[name] != before.get(name)})
        for name in self.CERTIFICATES:
            self.assertEqual((self.data / "tls/public/cert.pem").read_text(), (self.data / name).read_text(), name)
        for name, owner in self.KEYS.items():
            self.assertEqual((0o600, owner), (after[name][2], self.host.owner(name)), name)
        # 两个 CA 都信：对象存储在容器之间仍用自己签的那一张，Keycloak 也要过一会儿才换上。
        self.assertEqual((self.data / "tls/bootstrap-ca.pem").read_text() + self.text("root"), (self.data / "public/bootstrap-ca.pem").read_text())
        self.assertTrue(self.host.verifies("tls/web/cert.pem", "public/bootstrap-ca.pem", "-untrusted", self.data / "tls/web/cert.pem",
                                           "-verify_hostname", self.NAME))
        self.assertNotIn("PRIVATE KEY", output)
        self.succeed(public=self.NAME)
        self.assertEqual(after, self.host.snapshot())

    def test_a_key_with_its_parameters_in_front_is_written_the_usual_way(self):
        """有的工具给的 EC 私钥是老写法，前面还带一段参数。组件各有各认得的写法，统一成 PKCS#8。"""
        key = self.issued / "leaf/key.pem"
        old = run_openssl("ecparam", "-name", "prime256v1").stdout + run_openssl("pkey", "-in", key, "-traditional").stdout
        self.assertIn("BEGIN EC PRIVATE KEY", old)
        self.succeed(public=self.NAME)
        self.place(key=old)
        self.succeed(public=self.NAME)
        for name in self.KEYS:
            self.assertEqual("-----BEGIN PRIVATE KEY-----", (self.data / name).read_text().splitlines()[0], name)
            self.assertEqual(1, (self.data / name).read_text().count("BEGIN "), name)

    def test_taking_it_away_goes_back_to_the_ones_signed_here(self):
        """直接由根证书签的那种也一样：系统信任那个根，不等于它是自己签的。"""
        for leaf, chain in (("leaf", ("middle",)), ("direct", ())):
            with self.subTest(leaf=leaf):
                self.succeed(public=self.NAME)
                before = (self.data / "public/bootstrap-ca.pem").read_text()
                self.place(leaf, chain)
                self.succeed(public=self.NAME)
                self.take_away()
                self.assertEqual(2, self.succeed(public=self.NAME).count("不是当前引导 CA 签的"))
                self.assertEqual(before, (self.data / "public/bootstrap-ca.pem").read_text())
                for name in ("tls/keycloak/server.pem", "tls/web/cert.pem", "tls/rustfs/rustfs_cert.pem"):
                    self.assertTrue(self.host.verifies(name, "tls/bootstrap-ca.pem", "-verify_hostname", self.NAME), name)
                self.assertFalse((self.data / "tls/rustfs" / self.NAME).exists())

    def test_the_names_object_storage_answers_to_are_written_down_when_they_change(self):
        """RustFS 自己重读时不收少了名字的证书，bootstrap.py 看这个文件是不是比容器新，决定要不要重启它。续期的名字没变，不用重启。"""
        def written():
            return self.host.snapshot()["public/rustfs-names.txt"], (self.data / "public/rustfs-names.txt").read_text()

        self.succeed(public=self.NAME)
        alone = written()
        self.assertIn("DNS:" + self.NAME, alone[1])
        self.host.sign("tls/rustfs/rustfs_cert.pem", "tls/rustfs/rustfs_key.pem", "tls/bootstrap-ca.pem", "tls/bootstrap-ca.key", "DNS:rustfs", 59)
        self.assertIn("60 天内到期", self.succeed(public=self.NAME))
        self.assertEqual(alone, written())
        self.place()
        self.succeed(public=self.NAME)
        official = written()
        self.assertEqual(alone[1] + f"{self.NAME}/rustfs_cert.pem\n", official[1][:official[1].rindex("X509v3")])
        self.place("direct", ())
        self.succeed(public=self.NAME)
        self.assertEqual(official, written())
        self.place("wildcard")
        self.succeed(public=self.NAME)
        self.assertNotEqual(official[1], written()[1])
        self.take_away()
        self.succeed(public=self.NAME)
        self.assertEqual(alone[1], written()[1])

    def test_the_directory_of_a_former_name_does_not_stay_behind(self):
        """RustFS 把每个子目录当一个域名，有一对不对就整份不换：换了域名，旧的那个要跟着清掉。有人自己放的不碰。"""
        self.succeed(public=self.NAME)
        by_hand = self.data / "tls/rustfs/files.example.test"
        by_hand.mkdir()
        (by_hand / "rustfs_key.pem").write_text("放在这里的人自己管\n", encoding="utf-8")
        self.place("wildcard")
        self.succeed(public=self.NAME)
        self.succeed(public="login.example.test")
        self.assertEqual(["files.example.test", "login.example.test"],
                         sorted(path.name for path in (self.data / "tls/rustfs").iterdir() if path.is_dir()))

    def test_one_that_would_not_work_changes_nothing_and_says_why(self):
        """换上才发现不对，登录页就打不开了。"""
        encrypted = run_openssl("pkey", "-in", self.issued / "leaf/key.pem", "-aes256", "-passout", "pass:secret").stdout
        self.succeed(public=self.NAME)
        for change, reason in (
                ({"key": encrypted}, "口令"), ({"key": self.text("other", "key.pem")}, "不是一对"), ({"chain": ()}, "unable to get local issuer"),
                ({"ca": "other"}, "unable to get local issuer"), ({"ca": "middle", "chain": ()}, "unable to get issuer"),
                ({"leaf": "stranger"}, "hostname mismatch"), ({"leaf": "client"}, "purpose"),
                ({"leaf": "common"}, "subjectAltName")):
            with self.subTest(change=sorted(change), reason=reason):
                self.place(**change)
                self.refuse(reason, public=self.NAME)
        self.place()
        self.refuse("MW_PUBLIC_HOST")
        authorities = self.data / "tls/public/ca.pem"
        authorities.write_text(self.text("root") + self.text("other"))
        self.refuse("只放一张", public=self.NAME)
        authorities.unlink()
        self.refuse("cert.pem key.pem", public=self.NAME)

    def test_a_link_to_nowhere_or_an_empty_file_is_not_the_same_as_none(self):
        """certbot 的 live 目录里都是软链接，指着容器里看不见的地方：当成没放，就悄悄换回自己签的了。"""
        self.succeed(public=self.NAME)
        self.place()
        self.succeed(public=self.NAME)
        names = ("cert.pem", "key.pem", "ca.pem")
        for title, put in (("断了的链接", lambda path: path.symlink_to("/nowhere/" + path.name)), ("空文件", lambda path: path.touch())):
            for chosen in (names, names[:1]):
                self.take_away()
                self.place()
                for name in chosen:
                    path = self.data / "tls/public" / name
                    path.unlink()
                    put(path)
                with self.subTest(title, files=len(chosen)):
                    self.refuse("tls/public/cert.pem", public=self.NAME)

    def test_one_in_use_that_expires_is_kept_and_mentioned(self):
        """到期了没换，登录页本来就打不开了。这时再停下，OpenBao 的监听证书也没人续，一天之内服务之间跟着全断。"""
        self.succeed(public=self.NAME)
        self.place()
        self.succeed(public=self.NAME)
        self.host.sign("tls/public/cert.pem", self.issued / "leaf/key.pem", self.issued / "root/cert.pem", self.issued / "root/key.pem",
                       "DNS:" + self.NAME, -1)
        for name in self.CERTIFICATES:
            shutil.copyfile(self.data / "tls/public/cert.pem", self.data / name)
        before = self.host.snapshot()
        result = self.start(public=self.NAME)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertRegex(result.stderr, "(?m)^tls-init：正在用的正式证书过期了")
        self.assertEqual(before, self.host.snapshot())

    def test_an_expired_one_and_incomplete_ones_are_refused(self):
        self.succeed(public=self.NAME)
        self.place()
        # 没写是谁签的：平时的核对不管，引擎与核对脚本用的 Python 不收。
        for options, reason in (({"days": -1}, "expired"), ({"days": 2, "issuer": "none"}, "Authority Key Identifier")):
            with self.subTest(reason=reason):
                self.host.sign("tls/public/cert.pem", self.issued / "leaf/key.pem", self.issued / "root/cert.pem", self.issued / "root/key.pem",
                               "DNS:" + self.NAME, **options)
                self.refuse(reason, public=self.NAME)
        # JVM 的入口脚本拿 CN 当别名并入信任库。
        nameless = self.host.work / "nameless.key"
        run_openssl("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-subj", "/O=official", "-days", "2",
                    "-keyout", nameless, "-out", self.data / "tls/public/ca.pem")
        self.host.sign("tls/public/cert.pem", self.issued / "leaf/key.pem", "tls/public/ca.pem", nameless, "DNS:" + self.NAME, 2)
        self.refuse("CN", public=self.NAME)


if __name__ == "__main__":
    unittest.main()
