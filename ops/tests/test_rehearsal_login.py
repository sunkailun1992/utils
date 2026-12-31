"""演练登录的那个脚本本身：后台（连同它后面的网关）与 Keycloak 换成本机的两个替身，走一遍第一次登录与以后的登录，再逐样弄坏。"""
import contextlib
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs, urlsplit

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(Path(__file__).resolve().parent)]
import check_support
import rehearsal_login
from test_check_engine import Server, certificate

NAME, PUBLIC, TEMPORARY = "demo-a", "fleet.example.test", "abcde-fghij-kmnpq-rstuv"
SECRET, TOKEN, REALM = "bootstrap-client-secret", "issued-admin-token", f"/realms/{NAME}"
LOGIN = """<form id="kc-form-login" action="{}?session_code=1&amp;tab_id=2" method="post"><input name="username" value="">
<input type="password" name="password"><input type="checkbox" name="rememberMe"><input type="hidden" name="credentialId"></form>"""
CHANGE = """<select onchange="go(this)"></select><form action="{}?execution=UPDATE_PASSWORD&amp;tab_id=2" method="post">
<input type="password" name="password-new"><input type="password" name="password-confirm"><input type="checkbox" name="logout-sessions" value="on" checked></form>"""


@unittest.skipUnless(shutil.which("openssl"), "这台机器没有 openssl")
class RehearsalLoginTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.certificates = Path(temporary.name)
        certificate(cls.certificates / "bootstrap", "bootstrap", ("basicConstraints=critical,CA:TRUE", "keyUsage=critical,keyCertSign"))
        certificate(cls.certificates / "public", "public", [f"subjectAltName=DNS:{PUBLIC}"], cls.certificates / "bootstrap")

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root, self.now = Path(temporary.name).resolve(), 0
        self.passwords, self.expired = {TEMPORARY}, True  # Keycloak 认的口令；是不是登录以后先要改掉
        self.plan = {"registered": True, "callback": [302], "interface": [200], "permissions": ["user:auth:resources"], "groups": ["/openbao-admin"]}
        web, keycloak = Server(self.certificates / "public", self.web), Server(self.certificates / "public", self.keycloak)
        self.addCleanup(web.close)
        self.addCleanup(keycloak.close)
        self.console, self.issuer = f"https://{PUBLIC}:{web.port}", f"https://{PUBLIC}:{keycloak.port}{REALM}"
        (self.root / "data" / "public").mkdir(parents=True)
        shutil.copy(self.certificates / "bootstrap/cert.pem", self.root / "data/public/bootstrap-ca.pem")
        self.write("middleware/.env", f"MW_DATA_ROOT={self.root / 'data'}\nMW_ADVERTISE_HOST=127.0.0.1\nMW_PUBLIC_HOST={PUBLIC}\n"
                                      f"MW_KEYCLOAK_PORT={keycloak.port}\nMW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET={SECRET}\n")
        self.write(f"env/{NAME}.env", f"GITHUB_NACOS_NAMESPACE={NAME}\nGITHUB_ADMIN_WEB_URL={self.console}\n")
        self.write("admin/alice.txt", f"# 建好了\n登录名：alice\n临时口令：{TEMPORARY}\n")
        self.changed = self.root / "changed"
        for name, value in (("monotonic", lambda: self.now), ("sleep", self.sleep)):
            patcher = mock.patch.object(check_support.time, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(exist_ok=True)
        path.write_text(text, encoding="utf-8")
        path.chmod(0o600)

    def next(self, name):
        """排着队的应答：一次用一个，最后一个一直用。"""
        answers = self.plan[name]
        return answers.pop(0) if len(answers) > 1 else answers[0]

    def web(self, caller, path, headers, body):
        """后台给页面，登录与接口转给网关。会话只认登录回来时给的那个 Cookie。"""
        parts, cookies = urlsplit(path), headers.get("Cookie", "")
        if parts.path == "/oauth2/authorization/keycloak":
            return 302, b"", {"Location": self.issuer + "/protocol/openid-connect/auth?state=1", "Set-Cookie": "STARTED=1; Path=/; Secure"}
        if parts.path == "/login/oauth2/code/keycloak":
            self.assertIn("STARTED=1", cookies)
            status = self.next("callback")
            return status, b"", {"Location": "/", "Set-Cookie": "__Host-SESSION=signed-in; Path=/; Secure; HttpOnly"} if status == 302 else {}
        if parts.path == "/auth/current/resources":
            self.assertEqual("XMLHttpRequest", headers["X-Requested-With"])
            status = self.next("interface") if "__Host-SESSION=signed-in" in cookies else 401
            return status, json.dumps({"success": status == 200, "data": {"permissions": self.plan["permissions"]}}).encode()
        return 200, b'<div id="root"></div>'

    def keycloak(self, caller, path, headers, body):
        parts, form = urlsplit(path), {key: value[0] for key, value in parse_qs(body.decode(), keep_blank_values=True).items()}
        query = {key: value[0] for key, value in parse_qs(parts.query).items()}
        action = self.issuer + "/login-actions/"
        signed_in = 302, b"", {"Location": self.console + "/login/oauth2/code/keycloak?code=only-once"}
        if parts.path == REALM + "/protocol/openid-connect/auth":
            page = LOGIN.format(action + "authenticate").encode()
            return (200, page, {"Set-Cookie": f"AUTH_SESSION_ID=1; Path={REALM}/; Secure"}) if self.plan["registered"] else (400, b"Invalid redirect uri")
        if parts.path == REALM + "/login-actions/authenticate":
            self.assertIn("AUTH_SESSION_ID=1", headers["Cookie"])
            self.assertEqual(({"session_code": "1", "tab_id": "2"}, {"username", "password", "credentialId"}, "alice"), (query, set(form), form["username"]))
            if form["password"] not in self.passwords:
                return 200, LOGIN.format(action + "authenticate").encode()
            return (302, b"", {"Location": action + "required-action"}) if self.expired else signed_in
        if parts.path == REALM + "/login-actions/required-action":
            if not form:
                return 200, CHANGE.format(action + "required-action").encode()
            self.assertEqual({"password-new", "password-confirm"}, set(form))
            self.assertEqual(form["password-new"], form["password-confirm"])
            self.passwords, self.expired = {form["password-new"], *(self.passwords if self.plan.get("keeps") else ())}, False
            return signed_in
        if parts.path == "/realms/master/protocol/openid-connect/token":
            return 200, json.dumps({"access_token": TOKEN}).encode()
        self.assertEqual("Bearer " + TOKEN, headers["Authorization"])
        users = f"/admin/realms/{NAME}/users"
        return 200, json.dumps({users: [{"id": "5f0c", "username": "alice"}],
                                users + "/5f0c/groups": [{"path": path} for path in self.plan["groups"]]}[parts.path]).encode()

    def sign_in(self):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = rehearsal_login.main(["--env", NAME, "--work-dir", str(self.root), "--username", "alice", "--password-file", str(self.changed)])
        output = out.getvalue() + error.getvalue()
        for value in (SECRET, TOKEN, "only-once", *self.passwords):
            self.assertNotIn(value, output)
        return code, output

    def test_the_first_time_the_password_has_to_be_changed(self):
        code, output = self.sign_in()
        self.assertEqual((0, 4), (code, len(output.splitlines())), output)
        fresh = self.changed.read_text()
        self.assertEqual(({fresh}, 0o600), (self.passwords, self.changed.stat().st_mode & 0o777))
        self.assertNotEqual(TEMPORARY, fresh)
        # 以后再跑，用改好的那个
        code, output = self.sign_in()
        self.assertEqual((0, 3, fresh), (code, len(output.splitlines()), self.changed.read_text()), output)

    def test_a_service_that_was_just_restarted_is_waited_for(self):
        self.plan["interface"] = [503, 502, 200]
        code, output = self.sign_in()
        self.assertEqual((0, 2 * check_support.POLL_SECONDS), (code, self.now), output)

    def test_each_broken_piece_is_named(self):
        for change, reason in (({"registered": False}, "没有到登录页"), ({"callback": [502]}, "改好口令以后没有回到后台"),
                               ({"callback": [302, 502]}, "用新口令登录以后没有回到后台"), ({"interface": [503]}, "调不通接口"),
                               ({"permissions": []}, "管理员的权限"), ({"keeps": True}, "还能拿它登录"), ({"groups": []}, "OpenBao")):
            with self.subTest(change=change):
                self.passwords, self.expired, before = {TEMPORARY}, True, dict(self.plan)
                self.changed.unlink(missing_ok=True)
                self.plan.update(change)
                code, output = self.sign_in()
                self.plan = before
                self.assertEqual(1, code)
                self.assertIn(reason, output)
        self.passwords, self.expired = {TEMPORARY}, False
        self.changed.unlink(missing_ok=True)
        code, output = self.sign_in()
        self.assertEqual(1, code)
        self.assertIn("没有要求改口令", output)


if __name__ == "__main__":
    unittest.main()
