"""第一个管理员：Keycloak 的账号与 user 库里的三行一起建，断在哪里都接得上，不是自己建的不碰。

Keycloak 换成本机的一个 HTTPS 替身，数据库换成一张内存里的表。SQL 真的跑得通、建出来的人登得进去，由流水线里从零装的那一遍核对。
"""
import contextlib
import io
import json
import re
import shutil
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs, urlsplit

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware"), str(Path(__file__).resolve().parent)]
import bootstrap
import first_admin
from test_check_engine import Server, certificate

NAME, PUBLIC, SECRET, TOKEN = "demo-a", "fleet.example.test", "bootstrap-client-secret", "issued-admin-token"
USERS = f"/admin/realms/{NAME}/users"
REFUSAL = b'{"error_description": "told-by-keycloak"}'


@unittest.skipUnless(shutil.which("openssl"), "这台机器没有 openssl")
class FirstAdminTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.certificates = Path(temporary.name)
        certificate(cls.certificates / "bootstrap", "bootstrap", ("basicConstraints=critical,CA:TRUE", "keyUsage=critical,keyCertSign"))
        certificate(cls.certificates / "keycloak", "keycloak", [f"subjectAltName=DNS:{PUBLIC}"], cls.certificates / "bootstrap")

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.server = Server(self.certificates / "keycloak", self.keycloak)
        self.addCleanup(self.server.close)
        self.accounts, self.people, self.broken, self.migrated = {}, [], set(), True
        self.file = self.root / "admin" / "alice.txt"
        (self.root / "data" / "public").mkdir(parents=True)
        shutil.copy(self.certificates / "bootstrap/cert.pem", self.root / "data/public/bootstrap-ca.pem")
        self.write("middleware/.env", MW_PROJECT="fleet-test", MW_DATA_ROOT=self.root / "data", MW_ADVERTISE_HOST="127.0.0.1", MW_PUBLIC_HOST=PUBLIC,
                   MW_KEYCLOAK_PORT=self.server.port, MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET=SECRET)
        self.write("demo-a.env", GITHUB_NACOS_NAMESPACE=NAME, GITHUB_ADMIN_WEB_URL=f"https://{PUBLIC}")
        patcher = mock.patch.object(bootstrap.Docker, "run", self.psql)
        patcher.start()
        self.addCleanup(patcher.stop)

    def write(self, name, **values):
        path = self.root / name
        path.parent.mkdir(exist_ok=True)
        path.write_text("".join(f"{key}={value}\n" for key, value in values.items()))
        path.chmod(0o600)

    def keycloak(self, caller, path, headers, body):
        """管理接口只认引导客户端的令牌。登录名一个域里只有一个，建好的在 Location 里说编号。"""
        parts = urlsplit(path)
        if parts.path == "/realms/master/protocol/openid-connect/token":
            form = {key: value[0] for key, value in parse_qs(body.decode()).items()}
            right = {"grant_type": "client_credentials", "client_id": "fleet-bootstrap", "client_secret": SECRET}
            return (200, json.dumps({"access_token": TOKEN}).encode()) if form == right and "token" not in self.broken else (401, REFUSAL)
        self.assertEqual((USERS, "Bearer " + TOKEN), (parts.path, headers["Authorization"]))
        if parts.query:
            query = {key: value[0] for key, value in parse_qs(parts.query).items()}
            self.assertEqual({"username", "exact"}, set(query))
            return 200, json.dumps([account for account in self.accounts.values() if account["username"] == query["username"]]).encode()
        document = json.loads(body)
        if "account" in self.broken:
            return 500, REFUSAL
        if document["username"] in {account["username"] for account in self.accounts.values()}:
            return 409, REFUSAL
        subject = f"5f0c-{len(self.accounts)}"
        self.accounts[subject] = {**document, "id": subject}
        return 201, b"", {"Location": f"https://{PUBLIC}{USERS}/{subject}"}

    def psql(self, command, text=None, timeout=None):
        """user 库。只认脚本用到的三段 SQL，值从 -v 里取。"""
        words = command[command.index("exec"):]
        self.assertEqual(["exec", "--user", "0:0", "-T", "postgres", "psql"], words[:6])
        self.assertEqual("demo_a_user", words[words.index("-d") + 1])
        self.assertNotIn(self.password(), " ".join(command) + text)
        given = dict(words[index + 1].split("=", 1) for index, word in enumerate(words) if word == "-v")
        self.assertEqual("1", given.pop("ON_ERROR_STOP"))
        if "to_regclass" in text:
            return bootstrap.Result(0, "t\n" if self.migrated else "f\n", "")
        if text.startswith("SELECT"):
            return bootstrap.Result(0, json.dumps([person for person in self.people if person["username"] == given["username"]
                                                   or person["id"] == given["id"] or person["subject"] == given["subject"]]) + "\n", "")
        if "database" in self.broken:
            return bootstrap.Result(3, "", "ERROR: something about the row\n")
        self.assertRegex(text, r"(?s)\ABEGIN;\n.*\nCOMMIT;\n\Z")  # 三行要么都有，要么都没有
        rows = {table: dict(zip(columns.split(", "), values.split(", ")))
                for table, columns, values in re.findall(r"INSERT INTO (\w+) \((.*)\)\nVALUES \((.*)\);", text)}
        self.assertEqual(["auth_user", "auth_user_tenant", "auth_user_role"], list(rows))
        # 登录以后归哪个租户、有哪些权限，看这几样。
        self.assertEqual(("'PLATFORM_SUPER_ADMIN'", "'100'", "true", "'r_admin_100'"), (
            rows["auth_user"]["admin_type"], rows["auth_user_tenant"]["relation_tenant_id"], rows["auth_user_tenant"]["default_tenant"],
            rows["auth_user_role"]["role_id"]))
        self.assertEqual({"username", "id", "subject", "binding"}, set(given))
        self.people.append(self.person(given["id"], given["subject"], username=given["username"]))
        return bootstrap.Result(0, "", "")

    @staticmethod
    def person(number, subject, username="alice", **changes):
        return {"username": username, "id": number, "subject": subject, "tenant": "100", "type": "PLATFORM_SUPER_ADMIN", **changes}

    @staticmethod
    def account(subject, **changes):
        return {"id": subject, "username": "alice", **changes}

    def password(self):
        found = re.search(r"^临时口令：(\S+)$", self.file.read_text() if self.file.exists() else "", re.M)
        return found.group(1) if found else "还没有口令"

    def create(self, name="alice"):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = first_admin.main(["--env", NAME, "--env-file", str(self.root / "demo-a.env"), "--middleware-dir", str(self.root / "middleware"),
                                     "--username=" + name, "--password-file", str(self.root / "admin" / f"{name}.txt")])
        output = out.getvalue() + error.getvalue()
        for value in (SECRET, TOKEN, self.password(), "told-by-keycloak"):
            self.assertNotIn(value, output)
        return code, output

    def test_the_account_and_the_person_are_created_together(self):
        code, output = self.create()
        self.assertEqual(0, code, output)
        self.assertIn(str(self.file), output)
        (subject, account), = self.accounts.items()
        person, = self.people
        self.assertEqual(self.person(person["id"], subject), person)
        self.assertEqual({"id": subject, "username": "alice", "firstName": "alice", "enabled": True, "attributes": {"user_id": [person["id"]]},
                          "requiredActions": ["UPDATE_PASSWORD"], "groups": ["/openbao-admin"],
                          "credentials": [{"type": "password", "value": self.password(), "temporary": True}]}, account)
        # 主键和服务自己生成的一个样子：毫秒时刻左移 22 位。
        self.assertAlmostEqual(time.time(), ((int(person["id"]) >> 22) + 1288834974657) / 1000, delta=60)
        self.assertRegex(self.password(), r"\A([a-z2-9]{5}-){3}[a-z2-9]{5}\Z")
        self.assertEqual(0o600, self.file.stat().st_mode & 0o777)
        for word in ("alice", f"https://{PUBLIC}"):
            self.assertIn(word, self.file.read_text())

    def test_once_created_it_is_left_alone(self):
        """以后改了口令、撤了角色、连人都删了，重跑安装也不能给他补回来。"""
        self.create()
        text = self.file.read_text()
        for change in (lambda: None, self.people.clear, self.accounts.clear, lambda: self.broken.update(("token", "database"))):
            change()
            before = json.dumps([self.accounts, self.people])
            code, output = self.create()
            self.assertEqual((0, before, text), (code, json.dumps([self.accounts, self.people]), self.file.read_text()))
            self.assertIn("没有动", output)

    def test_an_interrupted_run_is_finished_by_the_next_one(self):
        """断在 Keycloak 之前，口令已经写好；断在数据库之前，账号已经建好。两种都接着建完，口令还是文件里那一个。"""
        for piece, accounts in (("account", 0), ("database", 1)):
            with self.subTest(piece=piece):
                self.broken = {piece}
                self.assertEqual(1, self.create()[0])
                self.assertEqual((accounts, 0), (len(self.accounts), len(self.people)))
                password = self.password()
                self.broken = set()
                code, output = self.create()
                self.assertEqual(0, code, output)
                (subject, account), = self.accounts.items()
                self.assertEqual([self.person(account["attributes"]["user_id"][0], subject)], self.people)
                self.assertEqual((password, password), (self.password(), account["credentials"][0]["value"]))
                self.accounts.clear()
                self.people.clear()
                self.file.unlink()

    def test_a_run_that_stopped_right_before_the_end_is_recognized(self):
        self.create()
        finished = self.file.read_text()
        self.file.write_text(first_admin.UNFINISHED + "\n" + finished.partition("\n")[2])
        code, output = self.create()
        self.assertEqual((0, 1, 1, finished), (code, len(self.accounts), len(self.people), self.file.read_text()), output)

    def test_a_name_that_belongs_to_someone_else_is_refused(self):
        """不把别人的账号变成管理员。占位的空文件一起拿掉，不然以后每次重跑都停在这里。"""
        ours = self.account("5f0c-0", attributes={"user_id": ["41"]})
        for name, accounts, people in (("控制台里手工建的", [self.account("5f0c-0")], []), ("Keycloak 有，库里没有", [ours], []),
                                       ("库里有，Keycloak 没有", [], [self.person("41", "5f0c-9")]),
                                       ("普通用户", [ours], [self.person("41", "5f0c-0", type="TENANT_ADMIN")]),
                                       ("别的租户的", [ours], [self.person("41", "5f0c-0", tenant="200")]),
                                       ("对着另一个账号", [ours], [self.person("41", "5f0c-9")]),
                                       ("编号被别人用了", [ours], [self.person("41", "5f0c-9", username="bob")])):
            with self.subTest(name=name):
                self.accounts, self.people = {account["id"]: account for account in accounts}, list(people)
                self.file.parent.mkdir(exist_ok=True)
                self.file.write_text("")
                code, output = self.create()
                self.assertEqual((2, len(accounts), people, False), (code, len(self.accounts), self.people, self.file.exists()), output)
                for word in ("alice", "--admin"):
                    self.assertIn(word, output)

    def test_asking_again_for_one_that_exists_keeps_the_password(self):
        """临时口令的文件删掉以后，又照第一次的整条命令重跑：不重置口令，也不留下一个对不上的文件。"""
        self.create()
        before = json.dumps([self.accounts, self.people])
        self.file.write_text("")
        code, output = self.create()
        self.assertEqual((0, before, False), (code, json.dumps([self.accounts, self.people]), self.file.exists()))
        self.assertIn("口令", output)

    def test_the_tables_have_to_be_there(self):
        """user 第一次起来时才建表。这时不能先把 Keycloak 的账号建了。"""
        self.migrated = False
        code, output = self.create()
        self.assertEqual((1, {}), (code, self.accounts))
        self.assertIn("9 个服务", output)

    def test_an_unanswering_keycloak_is_named(self):
        self.broken = {"token"}
        code, output = self.create()
        self.assertEqual((1, []), (code, self.people))
        self.assertIn("状态码 401", output)
        self.server.close()
        code, output = self.create()
        self.assertEqual(1, code)
        self.assertIn("连不上 Keycloak", output)

    def test_names_keycloak_would_change_are_refused(self):
        for name in ("Alice", "al", "a" * 65, "-alice", "al ice", "管理员", "alice/.."):
            with self.subTest(name=name):
                code, output = self.create(name)
                self.assertEqual((2, {}), (code, self.accounts))
                self.assertIn("小写", output)
        self.assertEqual("a.b_c-1", first_admin.check_username("a.b_c-1"))


class DeliveredFileTests(unittest.TestCase):
    def test_the_client_and_the_group_are_the_ones_the_installation_makes(self):
        compose = (OPS / "compose/middleware/compose.yaml").read_text(encoding="utf-8")
        self.assertIn(f"KC_BOOTSTRAP_ADMIN_CLIENT_ID: {first_admin.CLIENT}\n", compose)
        clients = (OPS / "keycloak/terraform/clients.tf").read_text(encoding="utf-8")
        self.assertRegex(clients, r'resource "keycloak_group" "openbao_admin" \{[^}]*name\s+= "%s"' % first_admin.OPENBAO_GROUP.strip("/"))


if __name__ == "__main__":
    unittest.main()
