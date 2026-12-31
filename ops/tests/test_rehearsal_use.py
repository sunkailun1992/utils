"""登录进去用一遍的那个脚本本身：后台连同它后面的服务换成本机的一个替身，走通一遍，再逐样弄坏，看它说不说得出是哪一样。"""
import contextlib
import io
import json
import re
import shutil
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(Path(__file__).resolve().parent)]
import check_support
import rehearsal_use
from test_check_engine import Server, certificate

NAME, PUBLIC, PASSWORD, TOKEN = "demo-a", "fleet.example.test", "changed-password", "cross-site-token"
LOGIN = '<form action="/login" method="post"><input name="username" value=""><input type="password" name="password"></form>'
TASK = {"id": "77", "status": "SUCCEEDED", "stage": "GRAPH", "failureCode": None, "failureMessage": None,
        "graph": {"nodeCount": 6, "edgeCount": 3, "skippedSourceCount": 0}}
CHUNKS = [{"content": "- 设备: 空压机甲\n- 说明: 空压机甲用于给喷漆房供气"}, {"content": "- 说明: 行车乙用于吊运大件"}]
GRAPH = {"nodeCount": 6, "edgeCount": 3, "nodes": [{"name": name} for pair in rehearsal_use.USES.items() for name in pair], "edges": [{"label": "用于"}]}


def events(*pieces):
    """ai 流式回答的样子：先一行心跳，再一段一段。"""
    return ":keep-alive\n\n" + "".join(f"data:{piece}\n\n" for piece in pieces)


@unittest.skipUnless(shutil.which("openssl"), "这台机器没有 openssl")
class RehearsalUseTests(unittest.TestCase):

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
        self.uploaded, self.calls = [], []
        self.plan = {"password": PASSWORD, "hello": [(200, events("好"))], "upload": [(202, {"id": "77"})], "progress": [(200, TASK)],
                     "retrieval": [(200, {"matched": True, "message": "ok", "chunks": CHUNKS})],
                     "unrelated": [(200, {"matched": False, "message": "no knowledge matched", "chunks": []})],
                     "graph": [(200, GRAPH)], "answer": [(200, events("空压机甲", "用于给喷漆", "房供气"))]}
        console = Server(self.certificates / "public", self.console)
        self.addCleanup(console.close)
        (self.root / "data" / "public").mkdir(parents=True)
        shutil.copy(self.certificates / "bootstrap/cert.pem", self.root / "data/public/bootstrap-ca.pem")
        for name, text in (("middleware/.env", f"MW_DATA_ROOT={self.root / 'data'}\nMW_ADVERTISE_HOST=127.0.0.1\nMW_PUBLIC_HOST={PUBLIC}\n"),
                           (f"env/{NAME}.env", f"GITHUB_NACOS_NAMESPACE={NAME}\nGITHUB_ADMIN_WEB_URL=https://{PUBLIC}:{console.port}\n"), ("password", PASSWORD)):
            path = self.root / name
            path.parent.mkdir(exist_ok=True)
            path.write_text(text, encoding="utf-8")
            path.chmod(0o600)
        for name, value in (("monotonic", lambda: self.now), ("sleep", self.sleep)):
            patcher = mock.patch.object(check_support.time, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds

    def next(self, name):
        """排着队的应答：一次用一个，最后一个一直用。"""
        answers = self.plan[name]
        status, document = answers.pop(0) if len(answers) > 1 else answers[0]
        if not isinstance(document, str):
            document = json.dumps({"success": True, "data": document} if status < 300 else document, ensure_ascii=False, separators=(",", ":"))
        return status, document.encode()

    def console(self, caller, path, headers, body):
        """登录在同一个地址上完成；接口只认登录时给的会话，写请求还要带对防跨站的请求头，那个 Cookie 由第一个读请求带来。"""
        if path == "/oauth2/authorization/keycloak":
            return 200, LOGIN.encode()
        if path == "/login":
            given = f"password={self.plan['password']}" in body.decode()
            return (302, b"", {"Location": "/", "Set-Cookie": "__Host-SESSION=signed-in; Path=/; Secure; HttpOnly"}) if given else (200, LOGIN.encode())
        if path == "/":
            return 200, b'<div id="root"></div>'
        self.calls.append(path)
        self.assertEqual("XMLHttpRequest", headers["X-Requested-With"])
        if "__Host-SESSION=signed-in" not in headers.get("Cookie", ""):
            return 401, b"{}"
        if path == "/auth/current/resources":
            return 200, b"{}", {"Set-Cookie": f"XSRF-TOKEN={TOKEN}; Path=/; Secure"}
        if body and headers["X-XSRF-TOKEN"] != TOKEN:
            return 403, b'{"code":"A0301","errorMessage":"csrf"}'
        if path == "/api/ai/chat":
            asked = json.loads(body)
            self.assertEqual(("text/event-stream", 16), (headers["Accept"], len(asked["conversationId"])))
            return self.next("answer" if asked["message"] == rehearsal_use.QUESTION else "hello")
        if path == "/api/rag/documents":
            self.uploaded.append((headers["Content-Type"], body))
            return self.next("upload")
        if path == "/api/rag/retrievals":
            return self.next("retrieval" if json.loads(body)["query"] == rehearsal_use.QUESTION else "unrelated")
        return self.next({"/api/rag/documents/ingestions/77": "progress", "/api/rag/graphs": "graph"}[path])

    def use(self):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = rehearsal_use.main(["--env", NAME, "--work-dir", str(self.root), "--username", "alice", "--password-file", str(self.root / "password")])
        output = out.getvalue() + error.getvalue()
        for value in (PASSWORD, TOKEN, "signed-in"):
            self.assertNotIn(value, output)
        return code, output

    def test_everything_is_really_used(self):
        code, output = self.use()
        self.assertEqual((0, 5), (code, len(output.splitlines())), output)
        self.assertEqual(["/auth/current/resources", "/api/ai/chat", "/api/rag/documents", "/api/rag/documents/ingestions/77",
                          "/api/rag/retrievals", "/api/rag/retrievals", "/api/rag/graphs", "/api/ai/chat"], self.calls)

    def test_what_is_uploaded_is_a_spreadsheet(self):
        self.use()
        (kind, body), = self.uploaded
        boundary = re.fullmatch(r"multipart/form-data; boundary=([0-9a-f]{32})", kind).group(1).encode()
        head, _, rest = body.partition(b"\r\n\r\n")
        self.assertTrue(head.startswith(b"--" + boundary + b"\r\n"))
        self.assertIn('name="file"; filename="设备用途.xlsx"'.encode(), head)
        content, _, tail = rest.rpartition(b"\r\n--" + boundary)
        self.assertEqual(b"--\r\n", tail)
        self.assertEqual(rehearsal_use.workbook(rehearsal_use.TABLE), content)
        with zipfile.ZipFile(io.BytesIO(content)) as archive:
            sheet = archive.read("xl/worksheets/sheet1.xml").decode()
            self.assertIn("/xl/worksheets/sheet1.xml", archive.read("[Content_Types].xml").decode())
            # 里面不带时刻：同样的内容要每次都是同样的字节。
            self.assertEqual({(1980, 1, 1, 0, 0, 0)}, {item.date_time for item in archive.infolist()})
        self.assertEqual([("A1", "设备"), ("B1", "说明"), ("A2", "空压机甲"), ("B2", "空压机甲用于给喷漆房供气")],
                         re.findall(r'<c r="(\w+)" t="inlineStr"><is><t>([^<]+)</t>', sheet)[:4])

    def test_it_waits_for_the_table_to_be_processed(self):
        self.plan["progress"] = [(200, {**TASK, "status": status, "graph": None}) for status in ("QUEUED", "RUNNING", "WAITING")] + [(503, {}), (200, TASK)]
        code, output = self.use()
        self.assertEqual((0, 4 * check_support.POLL_SECONDS), (code, self.now), output)

    def test_each_broken_piece_is_named(self):
        failed = {**TASK, "status": "FAILED", "stage": "EMBED", "failureCode": "INTERNAL_ERROR", "failureMessage": "向量没有写进去"}
        waiting = {**TASK, "status": "RUNNING", "stage": "PARSE"}
        skipped, no_graph = {**TASK, "graph": {**TASK["graph"], "skippedSourceCount": 1}}, {**TASK, "graph": None}
        fewer = {**TASK, "graph": {**TASK["graph"], "edgeCount": 2}}
        for change, reason in (({"password": "another"}, "登录以后没有回到后台"),
                               ({"hello": [(200, events("坏"))]}, "不是模型给的那句"),
                               ({"hello": [(200, "event:error\ndata:\ndata:[AI Agent 调用失败] 请稍后重试\n\n")]}, "对话没有答成：[AI Agent 调用失败]"),
                               ({"upload": [(413, {"code": "A0400", "errorMessage": "文件太大"})]}, "传表格：状态码 413，A0400，文件太大"),
                               ({"progress": [(200, failed)]}, "停在 EMBED：向量没有写进去（INTERNAL_ERROR）"),
                               ({"progress": [(200, waiting)]}, "还没处理完，停在 PARSE（RUNNING）"),
                               ({"progress": [(200, skipped)]}, "图谱没有建全"), ({"progress": [(200, no_graph)]}, "图谱没有建全"),
                               ({"progress": [(200, fewer)]}, "图谱没有建全"),
                               ({"retrieval": [(200, {"matched": False, "message": "no knowledge matched", "chunks": []})]}, "排第一的不是表格里那一行"),
                               ({"retrieval": [(200, {"matched": True, "message": "ok", "chunks": CHUNKS[::-1]})]}, "排第一的不是表格里那一行"),
                               ({"unrelated": [(200, {"matched": True, "message": "ok", "chunks": CHUNKS})]}, "应当是没有命中"),
                               ({"unrelated": [(200, {"matched": False, "message": "RAG retrieval is temporarily unavailable", "chunks": []})]}, "temporarily unavailable"),
                               ({"graph": [(200, {**GRAPH, "nodes": GRAPH["nodes"][:2]})]}, "缺 烘箱丙、行车乙"),
                               ({"graph": [(200, {**GRAPH, "edges": []})]}, "缺 “用于”这种关系"),
                               ({"graph": [(503, {})]}, "看图谱：状态码 503"),
                               ({"answer": [(200, events("好"))]}, "对话没有用上知识库")):
            with self.subTest(change=change):
                before, self.plan = self.plan, {**self.plan, **change}
                code, output = self.use()
                self.plan = before
                self.assertEqual(1, code)
                self.assertIn(reason, output)


if __name__ == "__main__":
    unittest.main()
