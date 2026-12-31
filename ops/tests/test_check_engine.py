"""ops/scripts/check_engine.py：替身是一个要客户端证书的 HTTPS 入口（后面就当是引擎）、一个发令牌的 Keycloak 和一个 Qdrant，证书用 openssl 现做。"""
import base64
import contextlib
import io
import json
import shutil
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / "scripts"))
import check_engine
import check_support

NAME, SECRET, TOKEN = "demo-a", "rag-client-secret", "issued-access-token"
TOKEN_SECONDS = 60


def openssl(*arguments):
    subprocess.run(["openssl", *map(str, arguments)], check=True, capture_output=True, stdin=subprocess.DEVNULL)


def certificate(folder, name, extensions, issuer=None):
    """做一张证书：<folder>/{cert,key}.pem。不给 issuer 就自己签自己（当 CA 用）。"""
    folder.mkdir(parents=True, exist_ok=True)
    request, config = folder / "request.pem", folder / "extensions.cnf"
    # Python 3.13 起缺省严格核对：每张都要有自己的标识，不是自己签的还要写明是谁签的。
    identifiers = ("subjectKeyIdentifier=hash", *(["authorityKeyIdentifier=keyid"] if issuer else []))
    config.write_text("\n".join(("[added]", *identifiers, *extensions)) + "\n", encoding="utf-8")
    openssl("req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-subj", "/CN=" + name,
            "-keyout", folder / "key.pem", "-out", request)
    signer = ("-CA", issuer / "cert.pem", "-CAkey", issuer / "key.pem", "-CAcreateserial") if issuer else ("-signkey", folder / "key.pem")
    openssl("x509", "-req", "-in", request, "-days", "2", "-extfile", config, "-extensions", "added", *signer, "-out", folder / "cert.pem")


class Server:
    """本机的一个 HTTPS 服务，不给证书目录就是明文的：每个请求交给 answer(调用方身份, 路径, 头, 正文)，照它给的 (状态码, 正文) 回，
    第三项是另外要带的响应头，可以不给。"""

    def __init__(self, folder, answer, callers=None, optional=False):
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                names = dict((self.connection.getpeercert() or {}).get("subjectAltName", ())) if folder else {}
                status, text, *more = answer(names.get("URI", "").rpartition("/")[2], self.path, self.headers, body)
                self.send_response(status)
                for name, value in (more[0] if more else {}).items():
                    self.send_header(name, value)
                self.send_header("Content-Length", str(len(text)))
                self.end_headers()
                self.wfile.write(text)

            do_GET = do_POST

            def log_message(self, *arguments):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        if folder:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(folder / "cert.pem", folder / "key.pem")
            if callers:
                context.load_verify_locations(callers)
                context.verify_mode = ssl.CERT_OPTIONAL if optional else ssl.CERT_REQUIRED
            self.server.socket = context.wrap_socket(self.server.socket, server_side=True)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.port = self.server.server_port

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()


@unittest.skipUnless(shutil.which("openssl"), "这台机器没有 openssl")
class CheckEngineTests(unittest.TestCase):

    RECOGNIZED = (200, {"chunks": [{"content": "知识库升级验收\n检索文档"}, {"content": "扫描文件 8 正常"}]})
    EMPTY = (200, {"nodeCount": 0})
    REFUSED = (401, {"error": {"code": "UNAUTHORIZED"}})

    @staticmethod
    def collection(**sparse):
        """Qdrant 说的集合是什么样。没有引擎时 rag 建的只有稠密向量，开着引擎建的多一栏稀疏的。"""
        return 200, {"result": {"config": {"params": {"vectors": {"size": 1024, "distance": "Cosine"}, **sparse}}}}

    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.root = Path(temporary.name)
        authority = ("basicConstraints=critical,CA:TRUE", "keyUsage=critical,keyCertSign")
        certificate(cls.root / "root", "root", authority)
        certificate(cls.root / "bootstrap", "bootstrap", authority)
        certificate(cls.root / "keycloak", "keycloak", ["subjectAltName=DNS:login.example.test"], cls.root / "bootstrap")
        for service in ("rag-engine", "rag", "user"):
            certificate(cls.root / "identity" / NAME / service, service,
                        [f"subjectAltName=URI:spiffe://{NAME}/{service},DNS:{service}.{NAME}.internal"], cls.root / "root")
        (cls.root / "public").mkdir()
        shutil.copy(cls.root / "root/cert.pem", cls.root / "public/trust-bundle.pem")
        shutil.copy(cls.root / "bootstrap/cert.pem", cls.root / "public/bootstrap-ca.pem")

    def setUp(self):
        self.now, self.requests = 0, []
        for name, value in (("monotonic", lambda: self.now), ("sleep", self.sleep)):
            patcher = mock.patch.object(check_support.time, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sleep(self, seconds):
        self.now += seconds

    def engine(self, caller, path, headers, body):
        """入口按身份放行，引擎再看令牌；parses、graphs 是预先写好的回答，有几个就依次给，最后一个一直给。"""
        self.requests.append((caller, path))
        if caller not in self.plan["callers"]:
            return 403, b"RBAC: access denied"
        valid = {f"Bearer {TOKEN}-{self.now - age}" for age in range(TOKEN_SECONDS)}
        if headers["Authorization"] not in valid and self.plan["tokens"]:
            return 401, b'{"error":{"code":"UNAUTHORIZED"}}'
        self.assertEqual(("fleet-check", "application/json"), (headers["X-Tenant-Id"], headers["Content-Type"]))
        document = json.loads(body)
        if path == "/v1/parses":
            self.assertEqual(check_engine.IMAGE.read_bytes(), base64.b64decode(document["contentBase64"]))
            answers = self.plan["parses"]
        else:
            self.assertEqual("/v1/graphs/queries", path)
            answers = self.plan["graphs"]
        status, answer = answers.pop(0) if len(answers) > 1 else answers[0]
        return status, json.dumps(answer, ensure_ascii=False).encode()

    def keycloak(self, caller, path, headers, body):
        form = {key: value[0] for key, value in parse_qs(body.decode()).items()}
        right = {"grant_type": "client_credentials", "client_id": "github-rag", "client_secret": SECRET}
        if path != f"/realms/{NAME}/protocol/openid-connect/token" or form != right or not self.plan["issues"]:
            return 401, b'{"error":"unauthorized_client"}'
        return 200, json.dumps({"access_token": f"{TOKEN}-{self.now}"}).encode()

    def qdrant(self, caller, path, headers, body):
        self.assertEqual("/collections/demo_a_rag", path)
        status, answer = self.plan["stored"]
        return status, json.dumps(answer).encode()

    def check(self, listening=True, identity="rag-engine", optional=False, identities=None, storing=True, **plan):
        self.plan = {"callers": {"rag"}, "tokens": True, "issues": True, "parses": [self.RECOGNIZED], "graphs": [self.EMPTY],
                     "stored": self.collection(sparse_vectors={"lexical-v1": {"modifier": "idf"}}), **plan}
        engine = Server(self.root / "identity" / NAME / identity, self.engine, self.root / "public/trust-bundle.pem", optional)
        keycloak = Server(self.root / "keycloak", self.keycloak)
        self.addCleanup(keycloak.close)
        self.addCleanup(engine.close) if listening else engine.close()
        qdrant = Server(None, self.qdrant)
        self.addCleanup(qdrant.close) if storing else qdrant.close()
        path = self.root / "demo-a.env"
        path.write_text(f"GITHUB_NACOS_NAMESPACE={NAME}\nGITHUB_RAG_ENGINE_URL=https://127.0.0.1:{engine.port}\n"
                        # 公开域名在服务器自己上可以解析不到：连的是这台机器的对外地址，只按域名核对证书。
                        f"GITHUB_KEYCLOAK_ISSUER_URI=https://login.example.test:{keycloak.port}/realms/{NAME}\nGITHUB_POSTGRESQL_HOST=127.0.0.1\n"
                        f"GITHUB_KEYCLOAK_RAG_CLIENT_SECRET={SECRET}\n"
                        f"GITHUB_QDRANT_HOST=127.0.0.1\nGITHUB_QDRANT_PORT={qdrant.port}\n", encoding="utf-8")
        path.chmod(0o600)
        output, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(error):
            code = check_engine.main(["--env", NAME, "--env-file", str(path), "--identity-root", str(identities or self.root / "identity"),
                                      "--public", str(self.root / "public"), "--wait", "120"])
        for value in (SECRET, TOKEN):
            self.assertNotIn(value, output.getvalue() + error.getvalue())
        return code, output.getvalue(), error.getvalue()

    def test_a_working_engine_passes(self):
        code, output, error = self.check()
        self.assertEqual((0, "", 5, 0), (code, error, len(output.splitlines()), self.now))
        self.assertEqual({"rag", "user"}, {caller for caller, _ in self.requests})

    def test_an_engine_that_is_still_starting_is_waited_for(self):
        """图库连上之前引擎对图谱的回答是 503，OCR 载入模型之前也是。等得比令牌的有效期还久也行。"""
        rounds = 2 * TOKEN_SECONDS // check_support.POLL_SECONDS
        code, _, error = self.check(parses=[(503, {"error": {"code": "OCR_UNAVAILABLE"}}), self.RECOGNIZED],
                                    graphs=[(503, {"error": {"code": "GRAPH_WORKER_UNAVAILABLE"}})] * rounds + [self.EMPTY])
        self.assertEqual((0, ""), (code, error))
        self.assertEqual((1 + rounds) * check_support.POLL_SECONDS, self.now)

    def test_each_broken_piece_is_named(self):
        for change, reason in (({"listening": False}, "连不上引擎的入口"), ({"identity": "user"}, "不是引擎的（Hostname mismatch"),
                               ({"tokens": False}, "应该是 401"), ({"issues": False}, "Keycloak 没有给 github-rag 令牌"),
                               ({"callers": {"rag", "user"}}, "只放行 rag"), ({"optional": True}, "没有客户端证书也连得上"),
                               ({"parses": [(503, {"error": {"code": "OCR_UNAVAILABLE"}})]}, "OCR_UNAVAILABLE"),
                               ({"parses": [(200, {"chunks": [{"content": "知识库升级验收"}]})]}, "没有认出来"),
                               ({"graphs": [(503, {"error": {"code": "GRAPH_WORKER_UNAVAILABLE"}})]}, "GRAPH_WORKER_UNAVAILABLE"),
                               ({"graphs": [(200, {"nodeCount": 3})]}, "空知识库的图谱里有东西"),
                               ({"storing": False}, "向量库"), ({"stored": (500, {})}, "状态码 500")):
            with self.subTest(change=change):
                self.now = 0
                code, _, error = self.check(**change)
                self.assertEqual(1, code)
                self.assertIn(reason, error)

    def test_a_token_the_engine_cannot_check_is_not_blamed_on_something_else(self):
        """引擎取不到 Keycloak 的公钥、签发地址对不上，都回 401。前两项照样过，到认图片时才看得出来：别让人去查 OCR 和图库。"""
        for part in ("parses", "graphs"):
            with self.subTest(part):
                self.now = 0
                code, _, error = self.check(**{part: [self.REFUSED]})
                self.assertEqual(1, code)
                self.assertIn("rag_engine_auth_failed", error)
                self.assertNotRegex(error, "rag-ocr|图库")

    def test_the_reason_a_handshake_failed_is_told(self):
        """rag 或 user 自己的证书过期了，入口在握手时就拒绝：只说连不上，会让人去查入口。"""
        refused = ssl.SSLError(1, "alert")
        refused.reason = "SSLV3_ALERT_CERTIFICATE_EXPIRED"
        with mock.patch.object(check_engine.http.client.HTTPConnection, "connect", side_effect=refused):
            code, _, error = self.check()
        self.assertEqual(1, code)
        self.assertIn("SSLV3_ALERT_CERTIFICATE_EXPIRED", error)

    def test_a_collection_from_before_the_engine_has_to_be_prepared(self):
        """开了 engine，rag 每收一份文件都先看集合有没有稀疏向量那一栏，没有就不收。还没传过文件的没有集合，第一份文件会建，不算不对。"""
        code, _, error = self.check(stored=(404, {"status": {"error": "Not found"}}))
        self.assertEqual((0, ""), (code, error))
        for sparse in ({}, {"sparse_vectors": None}, {"sparse_vectors": {}}):
            with self.subTest(sparse=sparse):
                code, _, error = self.check(stored=self.collection(**sparse))
                self.assertEqual(1, code)
                self.assertIn("python -m rag_engine.sparse_index prepare --apply", error)

    def test_a_file_that_cannot_be_read_is_not_a_broken_engine(self):
        """rag 与 user 没起来过就没有证书。要说出是哪个文件，不能说成引擎连不上。"""
        partial = self.root / "partial"
        shutil.copytree(self.root / "identity", partial)
        (partial / NAME / "user/key.pem").unlink()
        code, _, error = self.check(identities=partial)
        self.assertEqual((2, []), (code, self.requests))
        self.assertIn("user/key.pem", error)
        with mock.patch.object(check_engine, "IMAGE", self.root / "missing.png"):
            code, _, error = self.check()
        self.assertEqual(2, code)
        self.assertIn("missing.png", error)


if __name__ == "__main__":
    unittest.main()
