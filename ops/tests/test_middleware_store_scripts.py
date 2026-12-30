"""图库、对象存储、日志库的初始化与核对脚本（init/neo4j、init/rustfs、init/elasticsearch）：用替身命令跑真脚本。
替身照各组件的规则记账号、判权限，所以核对脚本要真的发出越权的请求、真的被拒绝才算过。不需要 Docker。"""
import json
import re
import unittest
from pathlib import Path

from test_middleware_init_scripts import INIT, InitScriptTests

OPS = Path(__file__).resolve().parents[1]


class Neo4jCheckTests(InitScriptTests):

    ALLOWED = ("apoc.meta.data", "apoc.version")
    PASSWORD = "graph-password"

    def setUp(self):
        super().setUp()
        # 只认脚本里用到的几种语句；口令、放行的过程与沙箱都看服务端状态。
        self.stand_in("cypher-shell", r"""
            if os.environ.get("NEO4J_USERNAME") != "neo4j":
                sys.exit("no username")
            if state["auth"] and os.environ.get("NEO4J_PASSWORD") != state["password"]:
                sys.exit(state["refusal"])
            text = sys.argv[-1] if sys.argv[-1].startswith("RETURN") else sys.stdin.read()
            for statement in filter(None, (part.strip() for part in text.split(";"))):
                if statement.startswith("CREATE"):
                    state["nodes"] += 1 if state["writable"] else 0
                elif statement.endswith("DELETE probe"):
                    state["nodes"] = 0
                elif statement.startswith("CALL apoc.meta.data"):
                    if state["sandboxed"]:
                        save()
                        sys.exit("apoc.meta.data is unavailable because it is sandboxed")
                    print('answer\n"meta=%d"' % state["nodes"])
                elif statement.startswith("SHOW"):
                    print("name")
                    for name in state["loaded"]:
                        if (name == "apoc.version") == statement.startswith("SHOW FUNCTIONS"):
                            print('"%s"' % name)
                else:
                    label = statement.split("RETURN '")[-1].split("=")[0] if "RETURN '" in statement else ""
                    print('answer\n"%s=%d"' % (label, state["nodes"]) if label else "1")
            save()
            """)
        self.state = {"password": self.PASSWORD, "auth": True, "writable": True, "sandboxed": False, "nodes": 1,
                      "loaded": list(self.ALLOWED), "refusal": "The client is unauthorized due to authentication failure."}

    def check(self):
        return self.run_script("neo4j/check.sh", {"NEO4J_AUTH": "neo4j/" + self.PASSWORD,
                                                  "NEO4J_dbms_security_procedures_allowlist": ",".join(self.ALLOWED)})

    def test_a_working_store_passes_and_keeps_no_probe(self):
        """上一次中途断掉留下的探针节点也一起清掉。"""
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state["nodes"], 0)
        self.assert_hidden([self.PASSWORD], result)

    def test_each_defect_is_found(self):
        good = self.state
        for change, reason in (({"password": "from-an-older-install"}, "MW_NEO4J_PASSWORD"),
                               ({"writable": False}, "写"), ({"sandboxed": True}, "APOC"),
                               ({"loaded": ["apoc.meta.data"]}, "APOC"),
                               ({"loaded": [*self.ALLOWED, "apoc.load.json"]}, "APOC"),
                               ({"auth": False}, "认证"), ({"refusal": "Unable to connect to localhost:7687"}, "别的错")):
            with self.subTest(change=change):
                self.state = {**good, "nodes": 0, **change}
                result = self.check()
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(reason, result.stderr)
                self.assert_hidden([self.PASSWORD], result)


class RustfsInitTests(InitScriptTests):

    ROOT_PASSWORD, APP_PASSWORD = "root-password", "app-password"

    def setUp(self):
        super().setUp()
        self.work = self.root / "work"
        self.work.mkdir()
        # 按别名里的凭据认人，按存着的策略判权限；退出码照 rc 的约定：4 没有权限，5 找不到。
        self.stand_in("rc", r"""
            config = Path(os.environ["HOME"], "aliases.json")
            aliases = json.loads(config.read_text()) if config.exists() else {}
            words = [word for word in sys.argv[1:] if word not in ("--ignore-existing", "--force", "--replace")]

            def leave(code=0, text=""):
                save()
                sys.stdout.write(text)
                sys.exit(code)

            if words[:2] == ["alias", "import"]:
                for alias in json.loads(Path(words[2]).read_text())["aliases"]:
                    if alias["endpoint"] != "https://rustfs:9000" or alias["ca_bundle"] != "/public/ca.pem":
                        leave(1)
                    aliases[alias["name"]] = alias
                config.write_text(json.dumps(aliases))
                leave()

            kind, action = words[0], words[1]
            if kind == "admin":
                action, rest = words[1] + " " + words[2], words[3:]
                target = rest[0]
            else:
                rest = words[2:]
                target = rest[-1]
            name, _, path = target.partition("/")
            bucket, _, item = path.partition("/")
            alias = aliases[name]
            broken = state["broken"].get("%s %s %s" % (kind, action, name))
            if broken:
                leave(broken)
            credentials = alias.get("credentials") or {}
            user = credentials.get("access_key")
            if user == "fleet-root":
                if credentials["secret_key"] != state["root"]:
                    leave(4)
            elif user is not None and not state["loose_password"] and state["users"].get(user, {}).get("secret") != credentials["secret_key"]:
                leave(4)

            def allowed(verb, resource):
                if user == "fleet-root":
                    return True
                if user is None:
                    return state["anonymous"]
                rules = state["policies"].get(state["users"][user].get("policy"), {"Statement": []})["Statement"]
                return any(verb in rule["Action"] and any(
                    resource == pattern or pattern.endswith("*") and resource.startswith(pattern[:-1])
                    for pattern in rule["Resource"]) for rule in rules)

            whole, single = "arn:aws:s3:::" + bucket, "arn:aws:s3:::" + bucket + "/" + item
            if kind == "admin":
                if user != "fleet-root":
                    leave(0 if state["loose_admin"] else 4)
                if action == "policy create":
                    state["policies"][rest[1]] = json.loads(Path(rest[2]).read_text())
                elif action == "policy attach":
                    state["users"][rest[3]]["policy"] = rest[1]
                elif action == "user info":
                    leave(0 if rest[1] in state["users"] else 5)
                elif action == "user add":
                    state["users"][rest[1]] = {"secret": rest[2]}
                elif action == "user passwd":
                    state["users"][rest[1]]["secret"] = os.environ[rest[3]]
                else:
                    leave(2)
                leave()
            verb = {"bucket create": "s3:CreateBucket", "bucket remove": "s3:DeleteBucket", "object copy": "s3:PutObject",
                    "object show": "s3:GetObject", "object list": "s3:ListBucket", "object remove": "s3:DeleteObject"}[kind + " " + action]
            if not allowed(verb, whole if kind == "bucket" or action == "list" else single):
                leave(4)
            if verb == "s3:CreateBucket":
                state["buckets"].setdefault(bucket, {})
                leave()
            if bucket not in state["buckets"]:
                leave(5)
            objects = state["buckets"][bucket]
            if verb == "s3:DeleteBucket":
                del state["buckets"][bucket]
            elif verb == "s3:PutObject":
                objects[item] = Path(rest[0]).read_text()
            elif verb == "s3:GetObject":
                leave(0, objects[item]) if item in objects else leave(5)
            elif verb == "s3:DeleteObject":
                objects.pop(item, None)
            leave()
            """)
        self.state = {"root": self.ROOT_PASSWORD, "users": {}, "policies": {}, "buckets": {}, "anonymous": False,
                      "loose_admin": False, "loose_password": False, "broken": {}}
        self.variables = {"RUSTFS_ENDPOINT": "https://rustfs:9000", "RUSTFS_CA_FILE": "/public/ca.pem",
                          "RUSTFS_ROOT_USER": "fleet-root", "RUSTFS_ROOT_PASSWORD": self.ROOT_PASSWORD,
                          "RUSTFS_APP_PASSWORD": self.APP_PASSWORD, "MW_HOME_ENV": "demo-a", "FLEET_WORK_DIR": str(self.work)}

    def script(self, *arguments, **changes):
        """跑脚本；每次都是新的容器，内存盘是空的。"""
        for path in self.work.iterdir():
            path.unlink()
        return self.run_script("rustfs/init.sh", {**self.variables, **changes}, arguments=arguments)

    def initialized(self):
        result = self.script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.forget_calls()
        return self.state

    def password_changes(self):
        return sum(call[:3] == ["admin", "user", "passwd"] for call in self.calls("rc"))

    def test_first_run_creates_one_bucket_and_an_account_limited_to_it(self):
        result = self.script()
        self.assertEqual(result.returncode, 0, result.stderr)
        state = self.state
        self.assertEqual(list(state["buckets"]), ["demo-a-files"])
        self.assertEqual(state["users"], {"demo-a-ai": {"secret": self.APP_PASSWORD, "policy": "demo-a-files-rw"}})
        resources = {resource for rule in state["policies"]["demo-a-files-rw"]["Statement"] for resource in rule["Resource"]}
        self.assertEqual(resources, {"arn:aws:s3:::demo-a-files", "arn:aws:s3:::demo-a-files/*"})
        self.assert_hidden([self.ROOT_PASSWORD, self.APP_PASSWORD], result)

    def test_rerun_keeps_the_account_and_its_secret(self):
        before = self.initialized()
        result = self.script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state, before)
        self.assertEqual(self.password_changes(), 0)
        self.assertNotIn(["admin", "user", "add"], [call[:3] for call in self.calls("rc")])

    def test_a_changed_password_reaches_the_account(self):
        self.initialized()
        result = self.script(RUSTFS_APP_PASSWORD="rotated-password")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state["users"]["demo-a-ai"], {"secret": "rotated-password", "policy": "demo-a-files-rw"})
        self.assertEqual(self.password_changes(), 1)
        self.assert_hidden(["rotated-password"], result)

    def test_only_a_refused_password_is_written_again(self):
        """列桶没成功也可能是连不上：这时去改口令，会盖住真正的原因。"""
        self.state = {**self.initialized(), "broken": {"object list app": 3}}
        result = self.script()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("退出码 3", result.stderr)
        self.assertEqual(self.password_changes(), 0)

    def test_the_policy_is_the_one_already_in_use(self):
        """ops/rustfs 那一份给现有的 NAS 用；两处只差桶名。"""
        policy = (INIT / "rustfs/app-policy.json").read_text(encoding="utf-8").replace("@BUCKET@", "github-dev-files")
        self.assertEqual(json.loads(policy), json.loads((OPS / "rustfs/app-policy.json").read_text(encoding="utf-8")))

    def test_check_leaves_nothing_behind(self):
        before = self.initialized()
        result = self.script("check")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state, before)
        self.assert_hidden([self.ROOT_PASSWORD, self.APP_PASSWORD], result)

    def test_check_finds_an_account_that_can_do_too_much_or_too_little(self):
        good = self.initialized()

        def also(action):
            """在本来的策略上，对所有的桶多给一个动作。"""
            policy = json.loads(json.dumps(good["policies"]["demo-a-files-rw"]))
            policy["Statement"].append({"Action": [action], "Resource": ["arn:aws:s3:::*"]})
            return {"policies": {"demo-a-files-rw": policy}}

        read_only = {"Statement": [{"Action": ["s3:ListBucket", "s3:GetObject"], "Resource": ["arn:aws:s3:::demo-a-files*"]}]}
        for change, reason in ((also("s3:GetObject"), "读别的桶"), (also("s3:ListBucket"), "列别的桶"),
                               (also("s3:PutObject"), "写别的桶"), (also("s3:DeleteObject"), "删别的桶"),
                               (also("s3:CreateBucket"), "建桶"), ({"policies": {"demo-a-files-rw": read_only}}, "写"),
                               ({"anonymous": True}, "匿名"), ({"loose_admin": True}, "管账号"),
                               ({"loose_password": True}, "口令不对"), ({"buckets": {}}, "写")):
            with self.subTest(reason=reason, change=list(change)):
                self.state = {**json.loads(json.dumps(good)), **change}
                result = self.script("check")
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(reason, result.stderr)
                self.assertLessEqual(set(self.state["buckets"]), {"demo-a-files"}, "临时的桶没有删掉")
                self.assertEqual(self.state["buckets"].get("demo-a-files", {}), {}, "探针没有删掉")

    def test_check_fails_when_it_cannot_delete_what_it_made(self):
        self.state = {**self.initialized(), "broken": {"bucket remove root": 1}}
        result = self.script("check")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("删临时桶", result.stderr)

    def test_an_unknown_argument_is_refused(self):
        self.assertEqual(self.script("chek").returncode, 2)
        self.assertEqual(self.calls("rc"), [])


class ElasticsearchInitTests(InitScriptTests):

    SECRETS = {"ELASTIC_PASSWORD": "elastic-password", "LOG_WRITER_PASSWORD": "writer-password",
               "LOG_READER_PASSWORD": "reader-password", "KIBANA_SYSTEM_PASSWORD": "kibana-password"}

    def setUp(self):
        super().setUp()
        self.work = self.root / "work"
        self.work.mkdir()
        # 一个只认脚本用到的那些接口的日志库：401 是没登录或口令不对，403 是登录了但没有权限。
        self.stand_in("curl", r"""
            import re
            from urllib.parse import parse_qs, urlsplit
            values, index = {}, 1
            while index < len(sys.argv) - 1:
                if sys.argv[index] == "-sS":
                    index += 1
                else:
                    values[sys.argv[index]] = sys.argv[index + 1]
                    index += 2
            target = urlsplit(sys.argv[-1])
            method, parts = values["-X"], target.path.strip("/").split("/")
            body = Path(values["--data-binary"][1:]).read_text() if "--data-binary" in values else ""

            def reply(code, document=None):
                Path(values["-o"]).write_text(json.dumps(document or {}))
                save()
                sys.stdout.write(str(code))
                sys.exit(0)

            if target.netloc != "elasticsearch:9200" or state.get("down"):
                sys.stdout.write("000")
                sys.exit(7)
            found = re.fullmatch(r'user = "([^:]+):(.+)"\n', Path(values["-K"]).read_text())
            user = found.group(1) if found else None
            if "%s %s" % (method, user) in state["broken"]:
                reply(state["broken"]["%s %s" % (method, user)])
            if found and not state["loose_password"] and state["users"].get(user, {}).get("password") != found.group(2):
                reply(401)
            if not found and not state["anonymous"]:
                reply(401)

            def may(privilege, name):
                if user in ("elastic", None):
                    return True
                return any(name in rule["names"] and privilege in rule["privileges"]
                           for role in state["users"][user]["roles"] for rule in state["roles"].get(role, {}).get("indices", []))

            if parts == ["_security", "_authenticate"]:
                reply(200, {"username": user, "roles": state["users"][user]["roles"]})
            if parts[-1] == "_doc" and method == "POST":
                if not may("create_doc", parts[0]):
                    reply(403)
                state["docs"]["id-%d" % len(state["docs"])] = json.loads(body)
                reply(201, {"_index": ".ds-" + parts[0], "_id": list(state["docs"])[-1], "result": "created"})
            if parts[-1] == "_search":
                if not may("read", parts[0]):
                    reply(403)
                wanted = parse_qs(target.query)["q"][0].partition(":")[2].strip('"')
                hits = [name for name, document in state["docs"].items() if document["event"] == wanted]
                reply(200, {"hits": {"total": {"value": len(hits) if state["refreshed"] else 0}}})
            if len(parts) == 3 and parts[1] == "_doc" and method == "DELETE":
                if not may("delete", parts[0][4:]):
                    reply(403)
                del state["docs"][parts[2]]
                reply(200)
            if user != "elastic":
                reply(403 if user else 200)
            if parts[-1] in state["refuse"]:
                reply(400, {"error": "refused " + body})
            if parts[0] == "_index_template":
                state["templates"][parts[1]] = json.loads(body)
            elif parts[0] == "_data_stream" and method == "GET":
                reply(200 if parts[1] in state["streams"] else 404)
            elif parts[0] == "_data_stream" and parts[-1] == "_lifecycle":
                state["streams"][parts[1]]["lifecycle"] = json.loads(body)
            elif parts[0] == "_data_stream" and method == "PUT":
                template, = [item for item in state["templates"].values() if parts[1] in item["index_patterns"]]
                state["streams"][parts[1]] = {"mappings": template["template"]["mappings"], "lifecycle": template["template"]["lifecycle"]}
            elif parts[-1] == "_mapping":
                state["streams"][parts[0]]["mappings"] = json.loads(body)
            elif parts[-1] == "_refresh":
                state["refreshed"] = True
            elif parts[:2] == ["_security", "role"]:
                state["roles"][parts[2]] = json.loads(body)
            elif parts[:2] == ["_security", "user"] and parts[-1] == "_password":
                state["users"][parts[2]]["password"] = json.loads(body)["password"]
            elif parts[:2] == ["_security", "user"]:
                state["users"][parts[2]] = json.loads(body)
            else:
                reply(405)
            reply(200)
            """)
        self.state = {"users": {"elastic": {"password": self.SECRETS["ELASTIC_PASSWORD"], "roles": ["superuser"]},
                                "kibana_system": {"password": "", "roles": ["kibana_system"]}},
                      "roles": {}, "templates": {}, "streams": {}, "docs": {}, "refreshed": False, "anonymous": False,
                      "loose_password": False, "refuse": [], "broken": {}}
        self.variables = {**self.SECRETS, "ELASTICSEARCH_URL": "http://elasticsearch:9200", "MW_HOME_ENV": "demo-a",
                          "LOG_RETENTION_DAYS": "30", "FLEET_WORK_DIR": str(self.work)}

    def script(self, *arguments, **changes):
        return self.run_script("elasticsearch/init.sh", {**self.variables, **changes}, arguments=arguments)

    def initialized(self):
        result = self.script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.forget_calls()
        return self.state

    def writes(self, word):
        """路径里带这个词、又不是只读的请求有几次。"""
        return sum(word in call[-1] and call[call.index("-X") + 1] != "GET" for call in self.calls("curl"))

    def test_first_run_creates_the_log_stream_and_two_narrow_accounts(self):
        result = self.script()
        self.assertEqual(result.returncode, 0, result.stderr)
        state = self.state
        self.assertEqual(list(state["streams"]), ["demo_a_runtime_log"])
        self.assertEqual(state["streams"]["demo_a_runtime_log"]["lifecycle"], {"data_retention": "30d"})
        template, = state["templates"].values()
        self.assertIn("data_stream", template)
        self.assertEqual(state["roles"], {
            "demo-a-log-writer": {"indices": [{"names": ["demo_a_runtime_log"], "privileges": ["create_doc"]}]},
            # 两项集群权限是 Grafana 核对数据源时要的：看版本，看集群是不是正常。
            "demo-a-log-reader": {"cluster": ["cluster:monitor/main", "cluster:monitor/health"],
                                  "indices": [{"names": ["demo_a_runtime_log"], "privileges": ["read", "view_index_metadata"]}]}})
        self.assertEqual({name: (item["password"], item["roles"]) for name, item in state["users"].items()}, {
            "elastic": ("elastic-password", ["superuser"]), "kibana_system": ("kibana-password", ["kibana_system"]),
            "demo-a-log-writer": ("writer-password", ["demo-a-log-writer"]),
            "demo-a-log-reader": ("reader-password", ["demo-a-log-reader"])})
        self.assert_hidden(self.SECRETS.values(), result)

    def test_rerun_leaves_accounts_and_data_alone(self):
        before = self.initialized()
        result = self.script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state, before)
        self.assertEqual(self.writes("/_security/user/"), 0)

    def test_a_new_mapping_or_retention_reaches_an_existing_stream(self):
        before = self.initialized()
        before["streams"]["demo_a_runtime_log"]["mappings"] = {"properties": {}}
        self.state = before
        self.assertEqual(self.script(LOG_RETENTION_DAYS="7").returncode, 0)
        stream = self.state["streams"]["demo_a_runtime_log"]
        self.assertEqual(stream["lifecycle"], {"data_retention": "7d"})
        self.assertIn("trace_id", stream["mappings"]["properties"])

    def test_only_the_account_whose_password_changed_is_written(self):
        self.initialized()
        for variable, name in (("LOG_READER_PASSWORD", "demo-a-log-reader"), ("KIBANA_SYSTEM_PASSWORD", "kibana_system")):
            with self.subTest(name=name):
                self.forget_calls()
                result = self.script(**{variable: "rotated-password"})
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.state["users"][name]["password"], "rotated-password")
                self.assertEqual((self.writes("/_security/user/"), self.writes("/_security/user/" + name)), (1, 1))
                self.assert_hidden(["rotated-password"], result)
                self.variables[variable] = "rotated-password"

    def test_a_server_error_is_not_taken_for_a_wrong_password(self):
        """日志库自己出错时去改账号，既改不成，又盖住了真正的原因。"""
        good = self.initialized()
        for name in ("demo-a-log-writer", "demo-a-log-reader", "kibana_system"):
            with self.subTest(name=name):
                self.forget_calls()
                self.state = {**good, "broken": {"GET " + name: 503}}
                result = self.script()
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn("503", result.stderr)
                self.assertEqual(self.writes("/_security/user/"), 0)

    def test_an_account_moved_to_another_role_is_put_back(self):
        state = self.initialized()
        state["users"]["demo-a-log-reader"]["roles"] = ["superuser"]
        self.state = state
        self.assertEqual(self.script().returncode, 0)
        self.assertEqual(self.state["users"]["demo-a-log-reader"]["roles"], ["demo-a-log-reader"])

    def test_an_administrator_password_from_an_older_data_directory_is_explained(self):
        before = self.state
        result = self.script(ELASTIC_PASSWORD="freshly-generated")
        self.assertEqual(result.returncode, 1)
        self.assertIn("MW_ELASTICSEARCH_PASSWORD", result.stderr)
        self.assertEqual(self.state, before)

    def test_a_refused_request_is_reported_by_status_only(self):
        """响应体可能带着口令。"""
        self.state = {**self.state, "refuse": ["demo-a-log-writer"]}
        result = self.script()
        self.assertEqual(result.returncode, 1)
        self.assertIn("400", result.stderr)
        self.assert_hidden(self.SECRETS.values(), result)
        self.state = {**self.state, "down": True}
        self.assertIn("000", self.script().stderr)

    def test_retention_must_be_a_number_of_days(self):
        for value in ("0", "30d", "-1", "x"):
            with self.subTest(value=value):
                result = self.script(LOG_RETENTION_DAYS=value)
                self.assertEqual(result.returncode, 1)
                self.assertIn("MW_LOG_RETENTION_DAYS", result.stderr)
        self.assertEqual(self.calls("curl"), [])

    def test_mappings_are_those_of_the_existing_template(self):
        """ops/observability/es 那一份给现有的 NAS 用，两处的字段要一样，看板与采集器才能共用。"""
        template = json.loads((OPS / "observability/es/runtime-log-index-template.json").read_text(encoding="utf-8"))
        self.assertEqual(json.loads((INIT / "elasticsearch/runtime-log-mappings.json").read_text(encoding="utf-8")),
                         template["template"]["mappings"])

    def test_check_writes_reads_and_leaves_nothing_behind(self):
        self.initialized()
        result = self.script("check")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state["docs"], {})
        self.assert_hidden(self.SECRETS.values(), result)

    def test_check_finds_an_account_that_can_do_too_much_or_too_little(self):
        good = self.initialized()

        def roles(writer=("create_doc",), reader=("read", "view_index_metadata"), names=("demo_a_runtime_log",)):
            return {"roles": {"demo-a-log-writer": {"indices": [{"names": list(names), "privileges": list(writer)}]},
                              "demo-a-log-reader": {"indices": [{"names": ["demo_a_runtime_log"], "privileges": list(reader)}]}}}

        for change, reason in ((roles(writer=()), "写"), (roles(writer=("create_doc", "read")), "只写账号"),
                               (roles(writer=("create_doc", "delete")), "只写账号"),
                               (roles(names=("demo_a_runtime_log", "demo_a_runtime_log_denied")), "别的索引"),
                               (roles(reader=()), "读"), (roles(reader=("read", "create_doc")), "只读账号"),
                               ({"anonymous": True}, "没有登录"), ({"loose_password": True}, "口令不对")):
            with self.subTest(reason=reason, change=change):
                self.state = {**json.loads(json.dumps(good)), **change}
                result = self.script("check")
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(reason, result.stderr)
                probes = [name for name, item in self.state["docs"].items() if re.match("fleet-check-", item["event"])]
                self.assertEqual(probes, [], "探针没有删掉")

    def test_check_fails_when_it_cannot_delete_its_probe(self):
        self.state = {**self.initialized(), "broken": {"DELETE elastic": 503}}
        result = self.script("check")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("删", result.stderr)

    def test_an_unknown_argument_is_refused(self):
        self.assertEqual(self.script("chek").returncode, 2)
        self.assertEqual(self.calls("curl"), [])


if __name__ == "__main__":
    unittest.main()
