"""bootstrap.py check 用的几份核对脚本：数据库、Redis、向量库、RocketMQ 控制台。真的跑一遍脚本，对面换成替身。

消息队列的在 test_middleware_init_scripts.py，和它别的脚本共用一个假的 mqadmin。真组件上过不过得去，由流水线里从零装的那一遍核对。
"""
import base64
import http.server
import json
import subprocess
import threading
import unittest

from test_middleware_init_scripts import INIT, InitScriptTests


class DatabaseTests(InitScriptTests):
    VARIABLES = {"PGHOST": "postgres", "PGUSER": "postgres", "PGPASSWORD": "superuser-password"}

    def setUp(self):
        super().setUp()
        self.stand_in("psql", r"""
            if os.environ["PGPASSWORD"] != "superuser-password" and state["authentication"]:
                sys.exit(state["refusal"])
            text = sys.stdin.read() if "-c" not in sys.argv else sys.argv[-1]
            state["ran"].append(text)
            save()
            if state["writable"]:
                print(state["kept"] if "INSERT" in text else 1)
            else:
                sys.exit("ERROR:  cannot execute CREATE TABLE in a read-only transaction")
            """)
        self.answers()

    def answers(self, **changes):
        self.state = {"authentication": True, "writable": True, "kept": "written", "ran": [],
                      "refusal": 'psql: error: FATAL:  password authentication failed for user "postgres"', **changes}

    def check(self):
        result = self.run_script("postgres/check.sh", self.VARIABLES)
        self.assert_hidden(["superuser-password"], result)
        return result

    def test_it_writes_and_leaves_nothing_behind(self):
        result = self.check()
        self.assertEqual((0, 1), (result.returncode, len(result.stdout.splitlines())), result.stderr)
        text, = self.state["ran"]
        self.assertEqual(("BEGIN;", "ROLLBACK;"), (text.splitlines()[0], text.splitlines()[-1]))
        self.assertNotIn("COMMIT", text)

    def test_what_does_not_work_is_named(self):
        for state, message in (({"writable": False}, "写不进去"), ({"kept": ""}, "读不回来"), ({"authentication": False}, "认证没有生效"),
                               ({"refusal": "psql: error: connection to server failed: Connection refused"}, "别的错")):
            with self.subTest(message=message):
                self.answers(**state)
                result = self.check()
                self.assertEqual((1, ""), (result.returncode, result.stdout))
                self.assertIn(message, result.stderr.splitlines()[-1])


class RedisTests(InitScriptTests):
    def setUp(self):
        super().setUp()
        self.stand_in("redis-cli", r"""
            if not os.environ.get("REDISCLI_AUTH") and state["authentication"]:
                print("(error) NOAUTH Authentication required.")
                sys.exit(1)
            command, key, *rest = sys.argv[1:]
            if command == state["broken"]:
                print("(error) OOM command not allowed when used memory > 'maxmemory'.")
                sys.exit(1)
            if command == "set":
                state["keys"][key] = rest
                print("OK")
            elif command == "get":
                print(state["keys"].get(key, [""])[0])
            else:
                print(1 if state["keys"].pop(key, None) else 0)
            save()
            """)

    def check(self, **changes):
        """内容是当 sh -c 的参数带进容器的，这里也这样跑。"""
        self.state = {"authentication": True, "broken": "", "keys": {}, **changes}
        script = (INIT / "redis/check.sh").read_text(encoding="utf-8")
        result = subprocess.run(["sh", "-c", script], stdin=subprocess.DEVNULL, capture_output=True, encoding="utf-8", timeout=60,
                                env=self.shell_environment({"REDISCLI_AUTH": "redis-password"}))
        self.assert_hidden(["redis-password"], result)
        return result

    def test_it_writes_and_leaves_nothing_behind(self):
        result = self.check()
        self.assertEqual((0, 1), (result.returncode, len(result.stdout.splitlines())), result.stderr)
        self.assertEqual({}, self.state["keys"])
        written, = [call for call in self.calls("redis-cli") if call[0] == "set"]
        self.assertEqual(["ex", "60"], written[-2:])  # 中途断了，它自己过期

    def test_what_does_not_work_is_named(self):
        for state, message in (({"broken": "set"}, "写不进"), ({"broken": "get"}, "读不回来"), ({"broken": "del"}, "删不掉"),
                               ({"authentication": False}, "认证没有生效")):
            with self.subTest(message=message):
                result = self.check(**state)
                self.assertEqual((1, ""), (result.returncode, result.stdout))
                self.assertIn(message, result.stderr.splitlines()[-1])


class HttpTests(unittest.TestCase):
    """对面是一个本机的 HTTP 服务。answer(方法, 路径, 头, 正文) 返回 (状态码, 正文[, 头])。"""

    def setUp(self):
        case = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def answer(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode()
                case.requests.append((self.command, self.path, body))
                status, text, *headers = case.answer(self.command, self.path, self.headers, body)
                self.send_response(status)
                for key, value in (headers[0] if headers else {}).items():
                    self.send_header(key, value)
                self.end_headers()
                self.wfile.write(text.encode())

            do_GET = do_PUT = do_POST = do_DELETE = answer

            def log_message(self, *_):
                pass

        self.requests = []
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def answer(self, method, path, headers, body):
        raise NotImplementedError

    def run_check(self, script, **variables):
        """内容是当 bash -c 的参数带进容器的，这里也这样跑。"""
        text = (INIT / script).read_text(encoding="utf-8")
        return subprocess.run(["bash", "-c", text], stdin=subprocess.DEVNULL, capture_output=True, encoding="utf-8", timeout=60,
                              env={"PATH": "/usr/bin:/bin", "FLEET_CHECK_PORT": str(self.server.server_address[1]), **variables})


class VectorStoreTests(HttpTests):
    def setUp(self):
        super().setUp()
        self.collections, self.broken, self.choose = {"demo_rag": {}}, "", max

    def answer(self, method, path, headers, body):
        name, _, rest = path[len("/collections/"):].partition("/")
        if self.broken and (method + " " + rest).startswith(self.broken):
            return 500, '{"status":{"error":"No space left on device"}}'
        if method == "DELETE":
            return 200, json.dumps({"result": self.collections.pop(name, None) is not None})
        if method == "PUT" and not rest:
            if name in self.collections:
                return 409, "{}"
            self.collections[name] = {}
            return 200, '{"result":true}'
        if name not in self.collections:
            return 404, "{}"
        if method == "PUT":
            self.assertEqual("points?wait=true", rest)
            self.collections[name] = {point["id"]: point["vector"] for point in json.loads(body)["points"]}
            return 200, '{"result":{"status":"completed"}}'
        if method == "POST":
            asked = json.loads(body)["query"]
            found = self.choose(self.collections[name], key=lambda number: sum(a * b for a, b in zip(asked, self.collections[name][number])))
            return 200, '{"result":{"points":[{"id":%d,"version":1,"score":0.9}]}}' % found
        return 200, "{}"

    def test_it_writes_queries_and_leaves_nothing_behind(self):
        self.collections["fleet-check"] = {9: [1, 1, 1, 1]}  # 上一次中途断掉留下的
        result = self.run_check("qdrant/check.sh")
        self.assertEqual((0, 1), (result.returncode, len(result.stdout.splitlines())), result.stderr)
        self.assertEqual({"demo_rag": {}}, self.collections)
        self.assertEqual({"/collections/fleet-check"}, {path.partition("/points")[0] for _, path, _ in self.requests})

    def test_what_does_not_work_is_named(self):
        for broken, message in (("PUT ", "建不了集合"), ("PUT points", "写不进去"), ("POST", "查不了"), ("DELETE", "删不掉")):
            with self.subTest(broken=broken):
                self.broken = broken
                self.collections.pop("fleet-check", None)
                result = self.run_check("qdrant/check.sh")
                self.assertEqual((1, ""), (result.returncode, result.stdout))
                self.assertIn(message, result.stderr.splitlines()[-1])
        self.broken, self.choose = "", min  # 查得出来，却是最远的那个
        self.collections.pop("fleet-check", None)
        result = self.run_check("qdrant/check.sh")
        self.assertEqual((1, ""), (result.returncode, result.stdout))
        self.assertIn("不是最近的", result.stderr)
        self.server.shutdown()
        self.server.server_close()
        result = self.run_check("qdrant/check.sh")
        self.assertEqual(1, result.returncode)
        self.assertIn("连不上向量库", result.stderr)


class ConsoleTests(HttpTests):
    """替身照镜像里的写法来：登录收 JSON，写请求要带防跨站的令牌，还自带一个能看管理接口的账号。"""
    PASSWORD = 'p"ss\\w=rd%41'  # 不转义就会把 JSON 拆坏

    def setUp(self):
        super().setUp()
        self.open, self.exposed, self.trusting, self.answering, self.token = False, False, False, 200, "issued-token"
        self.brokers, self.password = '{"broker-a":{"0":{}}}', self.PASSWORD

    def answer(self, method, path, headers, body):
        if path == "/actuator/env":
            if base64.b64decode(headers.get("Authorization", "").partition("Basic ")[2]) != b"rocketmq:1234567":
                return 401, ""
            return (200, '{"activeProfiles":[]}') if self.exposed else (404, "")
        if path == "/rocketmq-dashboard/csrf-token":
            return 200, '{"parameterName":"_csrf","headerName":"X-XSRF-TOKEN"}', {
                "Set-Cookie": f"XSRF-TOKEN={self.token}; Path=/"} if self.token else {}
        if path == "/login/login.do":
            if (headers.get("Cookie"), headers.get("X-XSRF-TOKEN")) != (f"XSRF-TOKEN={self.token}", self.token):
                return 403, ""
            if headers.get_content_type() != "application/json":
                return 200, '{"status":-1,"data":null,"errMsg":"Content-Type is not supported"}'
            if self.answering != 200:
                return self.answering, ""
            if json.loads(body) == {"username": "fleet-admin", "password": self.password} or self.trusting:
                return 200, '{"status":0,"data":{"loginUserName":"fleet-admin","loginUserRole":1},"errMsg":null}', {
                    "Set-Cookie": "JSESSIONID=issued-session; Path=/; HttpOnly"}
            return 200, '{"status":-1,"data":null,"errMsg":"Bad username or password!"}'
        self.assertEqual("/cluster/list.query", path)
        if headers.get("Cookie") != "JSESSIONID=issued-session" and not self.open:
            return 302, "", {"Location": "/#/login?redirect=/cluster/list.query"}
        return 200, '{"status":0,"data":{"clusterInfo":{},"brokerServer":%s},"errMsg":null}' % self.brokers

    def check(self):
        result = self.run_check("console/check.sh", ROCKETMQ_CONFIG_ACCESSKEY="fleet-admin", ROCKETMQ_CONFIG_SECRETKEY=self.PASSWORD)
        for secret in (self.PASSWORD, json.dumps(self.PASSWORD)[1:-1], "issued-token", "issued-session"):
            self.assertNotIn(secret, result.stdout + result.stderr)
        self.assertFalse([path for _, path, _ in self.requests if "password" in path])  # 网址会进访问日志
        return result

    def test_only_the_administrator_sees_the_broker(self):
        result = self.check()
        self.assertEqual((0, 1), (result.returncode, len(result.stdout.splitlines())), result.stderr)

    def test_what_does_not_work_is_named(self):
        for changes, message in (({"open": True}, "没登录的应该转去登录页"), ({"exposed": True}, "自带的账号打得开它的管理接口"),
                                 ({"token": ""}, "没有给登录要带的令牌"), ({"trusting": True}, "口令不对也能登录"),
                                 ({"answering": 503}, "没有照常应答，现在是：HTTP/1.0 503"),
                                 ({"password": "from-an-older-install"}, "MW_ROCKETMQ_ADMIN_PASSWORD"), ({"brokers": "{}"}, "看不到 broker")):
            with self.subTest(message=message):
                before = {name: getattr(self, name) for name in changes}
                vars(self).update(changes)
                result = self.check()
                vars(self).update(before)
                self.assertEqual((1, ""), (result.returncode, result.stdout))
                self.assertIn(message, result.stderr.splitlines()[-1])


if __name__ == "__main__":
    unittest.main()
