"""中间件初始化脚本（ops/compose/middleware/init）的行为：用替身命令跑真脚本，核对幂等、失败判定与退出码，
口令不出现在命令行参数和输出里。不需要 Docker，也不连任何中间件。"""
import json
import os
import shutil
import stat
import subprocess
import tempfile
import textwrap
import time
import unittest
from pathlib import Path

INIT = Path(__file__).resolve().parents[1] / "compose/middleware/init"
ADMIN_TOOL = "org.apache.rocketmq.tools.command.MQAdminStartup"

# 每个替身先把自己的参数记下来，再按 state.json 里的“服务端状态”作答。
PRELUDE = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
with open(os.environ["STUB_CALLS"], "a") as calls:
    calls.write(json.dumps([os.path.basename(sys.argv[0])] + sys.argv[1:]) + "\n")
state_file = Path(os.environ["STUB_STATE"])
state = json.loads(state_file.read_text()) if state_file.exists() else {}
def save():
    state_file.write_text(json.dumps(state))
'''


class InitScriptTests(unittest.TestCase):
    """替身放在 PATH 最前面；脚本要的变量全由用例给，不从开发机环境里带进来。"""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.calls_file = self.root / "calls.jsonl"
        self.calls_file.touch()
        self.state_file = self.root / "state.json"
        sleep = self.bin / "sleep"
        sleep.write_text("#!/bin/sh\nexit 0\n")
        sleep.chmod(0o755)

    def stand_in(self, name, body):
        path = self.bin / name
        path.write_text(PRELUDE + textwrap.dedent(body), encoding="utf-8")
        path.chmod(0o755)

    def shell_environment(self, variables):
        inherited = {key: value for key, value in os.environ.items()
                     if not key.startswith(("MW_", "PG", "NACOS_", "ROCKETMQ_", "FLEET_", "SEATA_", "NEO4J_", "RUSTFS_", "ELASTIC",
                                            "KIBANA_", "LOG_", "LITELLM_", "OTLP_", "GRAFANA_"))}
        return {**inherited, "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}",
                "STUB_CALLS": str(self.calls_file), "STUB_STATE": str(self.state_file), **variables}

    def run_script(self, script, variables, stdin="", init=INIT, arguments=()):
        return subprocess.run(["sh", str(init / script), *arguments], input=stdin, capture_output=True, encoding="utf-8",
                              timeout=120, env=self.shell_environment(variables))

    def calls(self, name):
        recorded = [json.loads(line) for line in self.calls_file.read_text().splitlines()]
        return [call[1:] for call in recorded if call[0] == name]

    def forget_calls(self):
        self.calls_file.write_text("")

    @property
    def state(self):
        return json.loads(self.state_file.read_text())

    @state.setter
    def state(self, value):
        self.state_file.write_text(json.dumps(value))

    def assert_hidden(self, secrets, *results):
        """口令既不在输出里，也不在任何一次调用的参数里。"""
        for secret in secrets:
            for result in results:
                self.assertNotIn(secret, result.stdout + result.stderr)
            self.assertNotIn(secret, self.calls_file.read_text())


class ShellSyntaxTests(unittest.TestCase):

    def test_scripts_parse_in_the_shell_that_runs_them(self):
        """容器里都用 sh 执行，有的镜像里它是 dash，不认 bash 的写法。要用 bash 的，第一行写明。"""
        scripts = sorted(INIT.rglob("*.sh"))
        self.assertGreaterEqual(len(scripts), 15)
        for script in scripts:
            shell = "bash" if script.read_text(encoding="utf-8").startswith("#!/bin/bash\n") else "sh"
            with self.subTest(script=str(script.relative_to(INIT))):
                checked = subprocess.run([shell, "-n", str(script)], capture_output=True, encoding="utf-8")
                self.assertEqual(checked.returncode, 0, checked.stderr)


class PrepareCase(InitScriptTests):
    """在拷出来的一份 init/ 上跑真的 prepare.sh；test_middleware_monitoring.py 也用它。"""

    PRIVATE = ("MW_POSTGRES_SUPERUSER_PASSWORD", "MW_REDIS_PASSWORD", "MW_NACOS_AUTH_TOKEN", "MW_NACOS_IDENTITY_KEY",
               "MW_NACOS_IDENTITY_VALUE", "MW_NACOS_ADMIN_PASSWORD", "MW_ROCKETMQ_ADMIN_PASSWORD",
               "MW_KEYCLOAK_DB_PASSWORD", "MW_OPENBAO_DB_PASSWORD")
    OPTIONAL = ("MW_NEO4J_PASSWORD", "MW_RUSTFS_ROOT_PASSWORD", "MW_RUSTFS_APP_PASSWORD", "MW_ELASTICSEARCH_PASSWORD",
                "MW_ELASTICSEARCH_WRITER_PASSWORD", "MW_ELASTICSEARCH_READER_PASSWORD", "MW_KIBANA_PASSWORD",
                "MW_KIBANA_ENCRYPTION_SECRET", "MW_LITELLM_DB_PASSWORD", "MW_LITELLM_MASTER_SECRET",
                "MW_LITELLM_SALT_SECRET", "MW_LITELLM_UI_PASSWORD", "MW_LITELLM_AGENT_SECRET", "MW_LITELLM_RAG_VECTOR_SECRET", "MW_LITELLM_RAG_ENGINE_SECRET",
                "MW_LITELLM_CATALOG_SECRET", "MW_LITELLM_METRICS_SECRET", "MW_GRAFANA_PASSWORD", "MW_OTLP_TOKEN",
                "MW_ACTUATOR_TOKEN", "MW_KEYCLOAK_PROMETHEUS_SECRET")
    OWNERS = {"postgres/data": "999:999", "redis/config": "999:999", "redis/data": "999:999", "nacos/data": "0:0",
              "rocketmq-namesrv/logs": "3000:3000", "rocketmq-broker/config": "3000:3000",
              "rocketmq-broker/logs": "3000:3000", "rocketmq-broker/store": "3000:3000",
              "rocketmq-dashboard/data": "0:0", "seata/sessionStore": "0:0", "qdrant/storage": "0:0",
              "neo4j/data": "7474:7474", "neo4j/logs": "7474:7474", "rustfs/data": "10001:10001",
              "elasticsearch/data": "1000:0", "kibana/data": "1000:0", "kibana/config": "1000:0",
              "litellm/config": "65534:65534", "litellm/init": "0:0",
              "collector/config": "10001:10001", "collector/secrets": "10001:10001", "log-agent/config": "10001:10001",
              "log-agent/state": "10001:10001", "service-logs": "10001:10001", "jaeger/config": "10001:10001",
              "jaeger/data": "10001:10001", "prometheus/config": "65534:1000", "prometheus/secrets": "65534:1000",
              "prometheus/data": "65534:1000", "prometheus/certs": "100:1000", "prometheus/agent": "100:1000",
              "grafana/data": "472:0", "grafana/provisioning": "472:0", "grafana/provisioning/datasources": "472:0",
              "grafana/provisioning/dashboards": "472:0", "grafana/provisioning/alerting": "472:0", "grafana/dashboards": "472:0"}
    SHARED = {"prometheus/certs": 0o750}  # 证书代理写、Prometheus 读，两边只有主组相同

    def setUp(self):
        super().setUp()
        # 用例不是 root，改不了属主。替身按 inode 记账（脚本先改临时文件的属主再改名，按路径会对不上），
        # 没记过的当成 root 建的，与容器里一样。
        self.stand_in("chown", r"""
            owner, *paths = [argument for argument in sys.argv[1:] if not argument.startswith("-")]
            for path in paths:
                tree = [path]
                if "-R" in sys.argv:
                    tree += [os.path.join(base, item) for base, folders, files in os.walk(path) for item in folders + files]
                for item in tree:
                    state[str(os.stat(item).st_ino)] = owner
            save()
            """)
        self.stand_in("ls", r"""
            path = sys.argv[-1]
            print("drwx------ 2", *state.get(str(os.stat(path).st_ino), "0:0").split(":"), "64 Jan  1 00:00", path)
            """)
        self.stand_in("getent", r"""
            sys.exit(0 if sys.argv[1:] in (["ahosts", "mw.example"], ["ahosts", "localhost"]) else 2)
            """)
        # 检出目录的权限跟着各人的 umask 走，拷一份出来统一。
        self.init = self.root / "init"
        shutil.copytree(INIT, self.init)
        for path in [self.init, *self.init.rglob("*")]:
            path.chmod(0o755 if path.is_dir() else 0o644)
        self.data = self.root / "data"
        self.data.mkdir()
        self.variables = {"FLEET_DATA_ROOT": str(self.data), "FLEET_INIT_ROOT": str(self.init),
                          "MW_ADVERTISE_HOST": "mw.example", "MW_ROCKETMQ_BROKER_PORT": "10911",
                          "ROCKETMQ_ADMIN_USERNAME": "fleet-admin", "MW_PROFILES": "all", "MW_HOME_ENV": "demo",
                          "MW_JAEGER_PORT": "16686", "MW_KEYCLOAK_PORT": "8443",
                          **{key: key.lower().replace("_", "-") + "-" + "0123456789" * 4 for key in self.PRIVATE + self.OPTIONAL}}

    def prepare(self, **changes):
        return self.run_script("prepare/prepare.sh", {**self.variables, **changes}, init=self.init)


class PrepareTests(PrepareCase):

    def test_first_run_creates_directories_and_renders_the_configs(self):
        """目录都建好、只有自己的运行用户进得去；几份配置只对运行用户可读，值都代进去了。"""
        result = self.prepare()
        self.assertEqual(result.returncode, 0, result.stderr)
        changed = {call[-1]: call[-2] for call in self.calls("chown")}
        for directory, owner in self.OWNERS.items():
            path = self.data / directory
            with self.subTest(directory=directory):
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), self.SHARED.get(directory, 0o700))
                self.assertEqual(changed.get(str(path), "0:0"), owner)
        redis, broker = self.data / "redis/config/redis.conf", self.data / "rocketmq-broker/config/broker.conf"
        kibana = self.data / "kibana/config/kibana.yml"
        for path, owner in ((redis, "999:999"), (broker, "3000:3000"), (kibana, "1000:0")):
            with self.subTest(file=path.name):
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o400)
                self.assertEqual(changed[str(path) + ".new"], owner)
                self.assertNotRegex(path.read_text(encoding="utf-8"), r"@[A-Z_]+@")
        # 网关镜像不以 root 跑，读不到绑进来的 init/：配置与它要载入的日志器原样放过去。
        for name in ("config.yaml", "fleet_safe_logger.py"):
            path = self.data / "litellm/config" / name
            with self.subTest(file=name):
                self.assertEqual((stat.S_IMODE(path.stat().st_mode), changed[str(path) + ".new"]), (0o400, "65534:65534"))
                self.assertEqual(path.read_bytes(), (INIT / "litellm" / name).read_bytes())
        self.assertIn("requirepass " + self.variables["MW_REDIS_PASSWORD"], redis.read_text(encoding="utf-8").splitlines())
        settings = dict(line.split("=", 1) for line in broker.read_text(encoding="utf-8").splitlines()
                        if not line.startswith("#"))
        admin = self.variables["MW_ROCKETMQ_ADMIN_PASSWORD"]
        self.assertEqual((settings["brokerIP1"], settings["listenPort"]), ("mw.example", "10911"))
        self.assertEqual(json.loads(settings["initAuthenticationUser"]), {"username": "fleet-admin", "password": admin})
        self.assertEqual(json.loads(settings["innerClientAuthenticationCredentials"]),
                         {"accessKey": "fleet-admin", "secretKey": admin})
        for switch, expected in (("authenticationEnabled", "true"), ("authorizationEnabled", "true"),
                                 ("autoCreateTopicEnable", "false"), ("enablePropertyFilter", "true")):
            self.assertEqual(settings[switch], expected, switch)
        self.assert_hidden([self.variables[key] for key in self.PRIVATE + self.OPTIONAL], result)

    def test_second_run_changes_nothing(self):
        """up 每次都会重跑 prepare：第二次不改属主、不重写配置，正在用的服务不受影响。"""
        self.assertEqual(self.prepare().returncode, 0)
        configs = sorted(path for path in self.data.rglob("*") if path.is_file())
        self.assertGreaterEqual(len(configs), 20)
        before = [(path.stat().st_ino, path.stat().st_mtime_ns) for path in configs]
        self.forget_calls()
        result = self.prepare()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.calls("chown"), [])
        self.assertEqual([(path.stat().st_ino, path.stat().st_mtime_ns) for path in configs], before)
        self.assertEqual([line for line in result.stdout.splitlines() if not line.endswith(" 未变")], [])
        self.assertEqual(list(self.data.rglob("*.new")), [])

    def test_changed_password_rewrites_only_its_own_config(self):
        self.assertEqual(self.prepare().returncode, 0)
        result = self.prepare(MW_REDIS_PASSWORD="another-password")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("redis/config/redis.conf 已更新", result.stdout)
        self.assertIn("rocketmq-broker/config/broker.conf 未变", result.stdout)
        self.assertIn("requirepass another-password",
                      (self.data / "redis/config/redis.conf").read_text(encoding="utf-8").splitlines())

    def test_data_moved_in_from_elsewhere_is_handed_to_the_service_user(self):
        """从别的机器搬来的数据目录属主不对，整棵改过来；别的目录不动。"""
        self.assertEqual(self.prepare().returncode, 0)
        owners = self.state
        owners[str((self.data / "postgres/data").stat().st_ino)] = "501:20"
        self.state = owners
        self.forget_calls()
        self.assertEqual(self.prepare().returncode, 0)
        self.assertEqual(self.calls("chown"), [["-R", "999:999", str(self.data / "postgres/data")]])

    def test_bad_parameters_stop_before_anything_is_created(self):
        """参数不对时点名是哪个键、不带出值，数据根下什么都不建。"""
        for key, value in (("MW_REDIS_PASSWORD", ""),
                           ("MW_NACOS_ADMIN_PASSWORD", "# generate:password"),
                           ("MW_ROCKETMQ_ADMIN_PASSWORD", 'quote"inside'),
                           ("MW_KEYCLOAK_DB_PASSWORD", "dollar$inside"),
                           ("MW_NACOS_AUTH_TOKEN", "c2hvcnQtdG9rZW4="),
                           ("MW_RUSTFS_APP_PASSWORD", "# generate:password"),
                           ("MW_KIBANA_PASSWORD", 'quote"inside'),
                           ("MW_NEO4J_PASSWORD", "slash/inside"),
                           ("MW_NEO4J_PASSWORD", "seven77"),
                           ("MW_RUSTFS_ROOT_PASSWORD", "seven77"),
                           ("MW_RUSTFS_APP_PASSWORD", "seven77"),
                           ("MW_KIBANA_ENCRYPTION_SECRET", "0123456789abcdef0123456789abcde"),
                           ("MW_LITELLM_DB_PASSWORD", "slash/inside"),
                           ("MW_LITELLM_SALT_SECRET", "# generate:password"),
                           ("MW_LITELLM_AGENT_SECRET", "twelve-chars"),
                           ("MW_OTLP_TOKEN", "# generate:password"),
                           ("MW_ADVERTISE_HOST", ""),
                           ("MW_ADVERTISE_HOST", "0.0.0.0"),
                           ("MW_ADVERTISE_HOST", "http://mw.example"),
                           ("MW_ADVERTISE_HOST", "unknown.example"),
                           ("MW_PUBLIC_HOST", "https://fleet.example"),
                           ("MW_ROCKETMQ_BROKER_PORT", "10911/tcp"),
                           ("MW_ROCKETMQ_BROKER_PORT", "1025"),
                           ("MW_ROCKETMQ_BROKER_PORT", "65001")):
            with self.subTest(key=key, value=value):
                result = self.prepare(**{key: value})
                self.assertEqual(result.returncode, 1)
                self.assertIn(key, result.stderr)
                if key in self.PRIVATE + self.OPTIONAL and value:
                    self.assertNotIn(value, result.stdout + result.stderr)
                self.assertEqual(list(self.data.iterdir()), [])

    def test_every_private_value_is_checked_for_characters(self):
        """私有值原样写进配置文件、SQL 与连接串；漏核对一个，要等到那个组件起不来才发现。"""
        for key in self.PRIVATE + self.OPTIONAL:
            with self.subTest(key=key):
                # 够长，拦下它的只会是字符，不是长度。
                result = self.prepare(**{key: 'quote"inside' + "-0123456789" * 4})
                self.assertEqual(result.returncode, 1)
                self.assertIn(key, result.stderr)

    def test_groups_that_are_not_used_need_no_private_values(self):
        """.env 是旧版本生成的，还没有可选分组的键：核心服务照常起。"""
        result = self.prepare(MW_PROFILES="", **{key: "" for key in self.OPTIONAL})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_loopback_address_only_warns(self):
        """单机试用可以写回环地址，但要说清楚别的机器连不上。"""
        result = self.prepare(MW_ADVERTISE_HOST="localhost")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("回环地址", result.stderr)

    def test_scripts_unreadable_to_the_broker_user_are_reported_early(self):
        """拷目录时权限带窄了，broker 里的 uid 3000 读不到 apply.sh；要在 up 时就报，不留到 provision。"""
        (self.init / "rocketmq/apply.sh").chmod(0o600)
        result = self.prepare()
        self.assertEqual(result.returncode, 1)
        self.assertIn("chmod -R a+rX init", result.stderr)

    def test_template_without_a_value_leaves_no_half_written_config(self):
        result = self.prepare(ROCKETMQ_ADMIN_USERNAME="")
        self.assertEqual(result.returncode, 1)
        self.assertIn("ROCKETMQ_ADMIN_USERNAME", result.stderr)
        self.assertEqual(list((self.data / "rocketmq-broker/config").iterdir()), [])


class PostgresInitTests(InitScriptTests):

    def setUp(self):
        super().setUp()
        # 替身只认账号与口令对不对，再按脚本文件名改状态；SQL 本身要在真库上验。
        self.stand_in("psql", r"""
            passwords = state["passwords"]
            if os.environ["PGPASSWORD"] != passwords.get(os.environ["PGUSER"]):
                sys.exit('psql: error: FATAL:  password authentication failed for user "%s"' % os.environ["PGUSER"])
            script = os.path.basename(sys.argv[-1])
            if script == "instance.sql":
                for role in os.environ["FLEET_DATABASES"].split():
                    if role not in passwords:
                        passwords[role] = None
                        print("CREATE ROLE")
            elif script == "password.sql":
                passwords[os.environ["FLEET_ROLE"]] = os.environ["FLEET_ROLE_PASSWORD"]
            save()
            """)
        self.state = {"passwords": {"postgres": "superuser-password"}}
        self.variables = {"PGUSER": "postgres", "PGDATABASE": "postgres", "PGPASSWORD": "superuser-password",
                          "KEYCLOAK_DB_PASSWORD": "keycloak-password", "OPENBAO_DB_PASSWORD": "openbao-password"}

    def initialize(self, **changes):
        return self.run_script("postgres/init.sh", {**self.variables, **changes})

    def password_changes(self):
        return sum(call[-1].endswith("password.sql") for call in self.calls("psql"))

    def test_roles_get_their_password_once_and_rerun_changes_nothing(self):
        first = self.initialize()
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual(self.state["passwords"], {"postgres": "superuser-password", "keycloak": "keycloak-password",
                                                   "openbao": "openbao-password"})
        self.assertEqual(self.password_changes(), 2)
        self.assert_hidden(self.state["passwords"].values(), first)
        self.forget_calls()
        second = self.initialize()
        self.assertEqual((second.returncode, second.stdout), (0, "keycloak 未变\nopenbao 未变\n"), second.stderr)
        self.assertEqual(self.password_changes(), 0)

    def test_changed_password_is_applied_to_that_role_only(self):
        self.assertEqual(self.initialize().returncode, 0)
        self.forget_calls()
        result = self.initialize(OPENBAO_DB_PASSWORD="rotated-password")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.state["passwords"]["openbao"], "rotated-password")
        self.assertEqual(self.password_changes(), 1)

    def test_the_database_of_an_optional_group_waits_for_its_password(self):
        """旧的 .env 里还没有网关的库口令：照旧只管两个。init 补上以后多建一个，原来的不动。"""
        self.assertEqual(self.initialize(LITELLM_DB_PASSWORD="").returncode, 0)
        self.assertEqual(set(self.state["passwords"]), {"postgres", "keycloak", "openbao"})
        self.forget_calls()
        result = self.initialize(LITELLM_DB_PASSWORD="gateway-password")
        self.assertEqual((result.returncode, result.stdout.splitlines()),
                         (0, ["CREATE ROLE", "keycloak 未变", "openbao 未变", "litellm 已设口令"]), result.stderr)
        self.assertEqual((self.state["passwords"]["litellm"], self.password_changes()), ("gateway-password", 1))
        self.assert_hidden(["gateway-password"], result)

    def test_wrong_superuser_password_is_explained_and_nothing_runs(self):
        """数据目录是以前建的、.env 是新生成的：要说清楚是口令对不上，不能只丢一句登录失败。"""
        result = self.initialize(PGPASSWORD="freshly-generated")
        self.assertEqual(result.returncode, 1)
        self.assertIn("MW_POSTGRES_SUPERUSER_PASSWORD", result.stderr)
        self.assertEqual([call for call in self.calls("psql") if "-f" in call], [])

    def test_statement_logging_is_off_before_the_password_statement(self):
        """改口令的语句带明文，三个会写进服务器日志的开关都要先关。"""
        script = (INIT / "postgres/password.sql").read_text(encoding="utf-8")
        for setting in ("log_statement", "log_min_duration_statement", "log_min_error_statement"):
            with self.subTest(setting=setting):
                self.assertLess(script.index(f"SET {setting} "), script.index("ALTER ROLE"))


class NacosInitTests(InitScriptTests):

    PASSWORD = "nacos-admin-password"

    def setUp(self):
        super().setUp()
        # stale：用户缓存还没刷新的登录次数，这期间口令对也登录不上。
        self.stand_in("curl", r"""
            password = sys.stdin.read()
            refused = '{"code":403,"message":"user not found!","data":null}'
            if sys.argv[-1].endswith("/nacos/v3/auth/user/login"):
                if state["stale"]:
                    state["stale"] -= 1
                    save()
                    print(refused)
                elif password == state["password"]:
                    print('{"accessToken":"issued-token","tokenTtl":18000,"globalAdmin":true,"username":"nacos"}')
                else:
                    print(refused)
            elif state.get("broken"):
                print(json.dumps({"code": 500, "message": "rejected " + password, "data": None}))
            elif sys.argv[-1].endswith("/nacos/v3/auth/user/admin"):
                if state["password"] is None:
                    state["password"] = password
                    save()
                    print(json.dumps({"code": 0, "message": "success", "data": {"username": "nacos", "password": password}}))
                else:
                    print('{"code":409,"message":"have admin user cannot use it.","data":null}')
            """)
        self.state = {"password": None, "stale": 0}

    def initialize(self, password=PASSWORD):
        return self.run_script("nacos/init.sh", {"NACOS_SERVER": "http://nacos:8848", "NACOS_ADMIN_PASSWORD": password})

    def requests(self, path):
        return sum(call[-1].endswith(path) for call in self.calls("curl"))

    def test_first_run_sets_the_password_and_waits_until_it_works(self):
        self.state = {"password": None, "stale": 4}
        result = self.initialize()
        self.assertEqual((result.returncode, result.stdout), (0, "nacos 管理员已设口令\n"), result.stderr)
        self.assertEqual(self.state, {"password": self.PASSWORD, "stale": 0})
        self.assertEqual(self.requests("/admin"), 1)
        self.assert_hidden([self.PASSWORD, "issued-token"], result)

    def test_rerun_only_logs_in(self):
        self.state = {"password": self.PASSWORD, "stale": 0}
        result = self.initialize()
        self.assertEqual((result.returncode, result.stdout), (0, "nacos 管理员未变\n"), result.stderr)
        self.assertEqual((self.requests("/login"), self.requests("/admin")), (1, 0))

    def test_existing_admin_is_kept_while_the_user_cache_is_still_loading(self):
        """服务刚重启、用户还没装进缓存时第一次登录会失败；这时设口令的接口回 409，不能当成出错。"""
        self.state = {"password": self.PASSWORD, "stale": 3}
        result = self.initialize()
        self.assertEqual((result.returncode, result.stdout), (0, "nacos 管理员未变\n"), result.stderr)
        self.assertEqual(self.state["password"], self.PASSWORD)

    def test_password_that_does_not_match_the_data_directory_is_reported(self):
        self.state = {"password": "from-an-older-install", "stale": 0}
        result = self.initialize()
        self.assertEqual(result.returncode, 1)
        self.assertIn("MW_NACOS_ADMIN_PASSWORD", result.stderr)
        self.assertEqual(self.state["password"], "from-an-older-install")
        self.assertEqual(self.requests("/login"), 31)

    def test_unexpected_answer_is_reported_by_code_only(self):
        """响应体可能带着口令，报错只给结果码。"""
        self.state = {"password": None, "stale": 0, "broken": True}
        result = self.initialize()
        self.assertEqual(result.returncode, 1)
        self.assertIn("结果码 500", result.stderr)
        self.assert_hidden([self.PASSWORD], result)

    def test_empty_password_never_reaches_the_server(self):
        """口令留空时服务端会自己随机生成一个，谁也不知道，所以一次请求都不能发。"""
        self.assertNotEqual(self.initialize("").returncode, 0)
        self.assertEqual(self.calls("curl"), [])


class RocketMqScriptTests(InitScriptTests):

    ADMIN_PASSWORD = "admin-password"
    # 第二个以 - 开头、带等号：分成两个参数传时，工具会把它当成另一个选项。
    USER_PASSWORD, MESSAGE_PASSWORD = "user-password", "-b=message/password+"
    DESIRED = f"""# 注释与空行都跳过

topic USER_EVENT
topic ORDER_EVENT
group demo-message-user
user demo-user {USER_PASSWORD}
user demo-message {MESSAGE_PASSWORD}
acl demo-user Topic:USER_EVENT Pub
acl demo-message Topic:USER_EVENT sub,GET
acl demo-message Topic:ORDER_EVENT Get
acl demo-message Topic:ORDER_EVENT Sub
acl demo-message Group:demo-message-* Sub
"""

    def setUp(self):
        super().setUp()
        self.scratch = self.root / "scratch"
        self.scratch.mkdir()
        self.stand_in("mktemp", r"""
            import tempfile
            print(tempfile.mkdtemp(dir=os.environ["STUB_SCRATCH"]))
            """)
        # 按官方 5.5.0 工具的输出格式作答：异常只打印堆栈、退出码仍是 0；账号表带明文口令；没有授权时什么都不打印。
        self.stand_in("java", r"""
            sys.stdin.read()  # 标准输入没断开的话，调用方正在逐行读的内容会在这里被吃光
            main = sys.argv.index("org.apache.rocketmq.tools.command.MQAdminStartup")
            command, rest = sys.argv[main + 1], sys.argv[main + 2:]

            def fail(reason):
                print("org.apache.rocketmq.tools.command.SubCommandException: " + command + " command failed", file=sys.stderr)
                print("Caused by: org.apache.rocketmq.client.exception.MQBrokerException: CODE: 1  DESC: " + reason,
                      file=sys.stderr)
                sys.exit(0)

            options, index = {}, 0
            while index < len(rest):
                token = rest[index]
                if token.startswith("--"):
                    long_name, _, long_value = token[2:].partition("=")
                    options[long_name] = long_value
                    index += 1
                elif command == "exportMetadata" and token in ("-t", "-g"):
                    options[token[1:]] = True
                    index += 1
                elif rest[index + 1].startswith("-"):
                    sys.exit("Missing argument for option: " + token[1:])
                else:
                    options[token[1:]] = rest[index + 1]
                    index += 2

            admin, admin_password = "fleet-admin", state["admin"]
            home = [item.split("=", 1)[1] for item in sys.argv if item.startswith("-Drocketmq.home.dir=")][0]
            credentials = Path(home, "conf/tools.yml").read_text()
            if options.get("n") != "rocketmq-namesrv:9876":
                fail("no name server")
            if command != "clusterList" and not state["trusting"] and credentials != 'accessKey: "%s"\nsecretKey: "%s"\n' % (admin, admin_password):
                fail(state["refusal"])
            if command in state["broken"]:
                fail("refused on purpose")

            broker = options.get("b")
            if command == "clusterList":
                state["polls"] += 1
                save()
                row = "%-22s  %-22s  %-4s  %-22s %-16s"
                print(row % ("#Cluster Name", "#Broker Name", "#BID", "#Addr", "#Version"))
                if state["polls"] > state["registered_after"]:
                    print(row % ("DefaultCluster", "broker-a", "0", state["registered"], "V5_5_0"))
            elif command in ("listUser", "getUser"):
                users = [(admin, admin_password, "Super", "enable")]
                users += [(name, password, "Normal", "enable") for name, password in state["users"].items()]
                users = [user for user in users if command == "listUser" or user[0] == options["u"]]
                for user in [("#UserName", "#Password", "#UserType", "#UserStatus")] + users if users else []:
                    print("%-16s  %-22s  %-22s  %-22s" % user)
            elif command == "exportMetadata":
                kind, table, key, name = (("topics", "topicConfigTable", "topicName", "topic.json") if "t" in options else
                                          ("groups", "subscriptionGroupTable", "groupName", "subscriptionGroup.json"))
                target = Path(options["f"], name)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(json.dumps({table: {item: {"order": False, key: item} for item in state[kind]}}, indent="\t"))
                sys.stdout.write("export %s success" % target)
            elif command == "updateTopic":
                state["topics"].append(options["t"])
                save()
                print("create topic to %s success." % broker)
            elif command in ("sendMessage", "consumeMessage") and state["unknown_for"]:
                state["unknown_for"] -= 1
                save()
                fail("No route info of this topic: " + options["t"])
            elif command == "sendMessage":
                if state["keeps"]:
                    state["messages"].append(options["p"])
                    save()
                for row in (("#Broker Name", "#QID", "#Send Result", "#MsgId"), ("broker-a", "0", "SEND_OK", "7F00000100011B28C6A8")):
                    print("%-32s  %-4s  %-20s    %s" % row)
            elif command == "consumeMessage":
                if not options["s"].endswith("000") or len(options["s"]) != 13:
                    fail("-s takes milliseconds")
                print("Consume ok")
                for text in state["messages"]:
                    print("MSGID: 7F00000100011B28C6A8 MessageExt [topic=%s] BODY: %s" % (options["t"], text))
            elif command == "updateSubGroup":
                if (options.get("m"), options.get("d")) != ("true", "true"):
                    fail("group differs from an automatically created one")
                state["groups"].append(options["g"])
                save()
                print("create subscription group to %s success." % broker)
            elif command == "createUser":
                if options["u"] in state["users"]:
                    fail("The user is existed")
                state["users"][options["u"]] = options["password"]
                save()
                print("create user to %s success." % broker)
            elif command == "updateUser":
                state["users"][options["u"]] = options["password"]
                save()
                print("update user to %s success." % broker)
            elif command == "listAcl":
                row = "%-16s  %-10s  %-22s  %-20s  %-24s  %-10s"
                if state["acls"]:
                    print(row % ("#Subject", "#PolicyType", "#Resource", "#Actions", "#SourceIp", "#Decision"))
                for name, resources in state["acls"].items():
                    for resource, actions in resources.items():
                        print(row % ("User:" + name, "Custom", resource, "[" + ", ".join(actions) + "]", "null", "Allow"))
            elif command == "createAcl":
                name = options["s"].split(":", 1)[1]
                if name not in state["users"]:
                    fail("The subject of " + options["s"] + " is not exist.")
                for resource in options["r"].split(","):
                    state["acls"].setdefault(name, {})[resource] = options["a"].split(",")
                save()
                print("create acl to %s success." % broker)
            else:
                sys.exit("The sub command %s not exist." % command)
            """)
        self.state = {"admin": self.ADMIN_PASSWORD, "users": {}, "topics": [], "groups": [], "acls": {}, "broken": [],
                      "polls": 0, "registered_after": 0, "registered": "mw.example:10911", "trusting": False, "refusal": "check signature failed",
                      "messages": ["fleet-check-from-an-earlier-run"], "keeps": True, "unknown_for": 0}
        self.variables = {"ROCKETMQ_HOME": "/opt/rocketmq", "NAMESRV_ADDR": "rocketmq-namesrv:9876",
                          "ROCKETMQ_BROKER_PORT": "10911", "ROCKETMQ_ADVERTISE_HOST": "mw.example",
                          "ROCKETMQ_ADMIN_USERNAME": "fleet-admin", "ROCKETMQ_ADMIN_PASSWORD": self.ADMIN_PASSWORD,
                          "STUB_SCRATCH": str(self.scratch)}

    def initialize(self, **changes):
        return self.run_script("rocketmq/init.sh", {**self.variables, **changes})

    def apply(self, desired, **changes):
        return self.run_script("rocketmq/apply.sh", {**self.variables, **changes}, stdin=desired)

    def commands(self):
        return [call[call.index(ADMIN_TOOL) + 1] for call in self.calls("java")]

    def change(self, **values):
        self.state = {**self.state, **values}

    def assert_output_hides(self, *results):
        """口令不在输出里，带凭据的临时目录也没留下。建账号时工具只收命令行参数，所以这里不查参数。"""
        for result in results:
            for secret in (self.ADMIN_PASSWORD, self.USER_PASSWORD, self.MESSAGE_PASSWORD):
                self.assertNotIn(secret, result.stdout + result.stderr)
        self.assertEqual(list(self.scratch.iterdir()), [])

    def test_desired_state_is_written_once_and_rerun_only_reads(self):
        """第一次全部写进去；第二次只查四次现状，一条都不写。"""
        first = self.apply(self.DESIRED)
        self.assertEqual(first.returncode, 0, first.stderr)
        state = self.state
        self.assertEqual((state["topics"], state["groups"]), (["USER_EVENT", "ORDER_EVENT"], ["demo-message-user"]))
        self.assertEqual(state["users"], {"demo-user": self.USER_PASSWORD, "demo-message": self.MESSAGE_PASSWORD})
        self.assertEqual(state["acls"], {
            "demo-user": {"Topic:USER_EVENT": ["Pub"]},
            "demo-message": {"Topic:USER_EVENT": ["Sub", "Get"], "Topic:ORDER_EVENT": ["Sub", "Get"],
                             "Group:demo-message-*": ["Sub"]}})
        self.assertIn("topic USER_EVENT created", first.stdout.splitlines())
        self.assertIn("acl demo-message Group:demo-message-* created", first.stdout.splitlines())
        self.assertEqual(first.stdout.splitlines()[-1], "summary created=9 updated=0 unchanged=0 failed=0")
        self.assertEqual(self.commands().count("createAcl"), 3, "同一账号、同样动作的资源并成一次调用")
        self.forget_calls()
        second = self.apply(self.DESIRED)
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertEqual(self.commands(), ["listUser", "exportMetadata", "exportMetadata", "listAcl"])
        self.assertEqual(second.stdout.splitlines()[-1], "summary created=0 updated=0 unchanged=9 failed=0")
        self.assert_output_hides(first, second)

    def test_only_differences_are_written_and_extras_are_left_alone(self):
        """口令或动作变了就地更新；动作顺序不同不算变化；期望里没写的账号、主题、授权不删。"""
        self.assertEqual(self.apply(self.DESIRED).returncode, 0)
        state = self.state
        state["topics"].append("MANUAL")
        state["users"]["operator"] = "operator-password"
        state["acls"]["operator"] = {"Topic:MANUAL": ["Pub"]}
        state["acls"]["demo-message"]["Topic:ORDER_EVENT"] = ["Get", "Sub"]
        self.state = state
        self.forget_calls()
        result = self.apply(self.DESIRED.replace(self.USER_PASSWORD, "rotated-password").replace(
            "Topic:USER_EVENT Pub", "Topic:USER_EVENT Pub,Sub"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([line for line in result.stdout.splitlines() if not line.endswith(" unchanged")],
                         ["user demo-user updated", "acl demo-user Topic:USER_EVENT updated",
                          "summary created=0 updated=2 unchanged=7 failed=0"])
        self.assertEqual([command for command in self.commands() if command.startswith(("create", "update"))],
                         ["updateUser", "createAcl"])
        after = self.state
        self.assertEqual(after["users"]["demo-user"], "rotated-password")
        self.assertEqual(after["acls"]["demo-user"], {"Topic:USER_EVENT": ["Pub", "Sub"]})
        self.assertEqual((after["topics"][-1], after["users"]["operator"], after["acls"]["operator"]),
                         ("MANUAL", "operator-password", {"Topic:MANUAL": ["Pub"]}))

    def test_invalid_input_is_refused_as_a_whole(self):
        """整份先校验：有一行不对就以 2 退出、一次都不调工具；报错只给行号，不带原文。"""
        for line in ("topic", "topic a/b", "topic two names", "topic " + "x" * 128, "group with:colon", "queue name",
                     "user demo-user", "user demo user-password extra", "user a:b user-password", 'user demo pass"word',
                     "user fleet-admin user-password", "user demo-user another-password",
                     "acl demo-user Topic:USER_EVENT", "acl demo-user USER_EVENT Pub", "acl demo-user Cluster:a Pub",
                     "acl demo-user Topic: Pub", "acl demo-user Topic:a*b Pub", "acl demo-user Topic:a Fly",
                     "acl demo-user Topic:a Pub,Fly", "acl fleet-admin Topic:a Pub"):
            with self.subTest(line=line):
                result = self.apply(f"topic GOOD\nuser demo-user {self.USER_PASSWORD}\n{line}\n")
                self.assertEqual((result.returncode, result.stdout), (2, ""))
                self.assertIn("第 3 行", result.stderr)
                self.assertNotIn("password", result.stderr)
                self.assertNotIn('pass"word', result.stderr)
        self.assertEqual(self.calls("java"), [])
        self.assertEqual(list(self.scratch.iterdir()), [])

    def test_exception_with_exit_code_zero_counts_as_failure(self):
        """官方工具抛异常也以 0 退出；要按成功文字判断，其余各项照常写完，最后以 1 退出。"""
        self.change(broken=["updateTopic", "createUser"])
        result = self.apply(self.DESIRED)
        self.assertEqual(result.returncode, 1)
        lines = result.stdout.splitlines()
        self.assertIn("topic USER_EVENT failed", lines)
        self.assertIn("group demo-message-user created", lines)
        self.assertIn("user demo-message failed", lines)
        self.assertIn("acl demo-user Topic:USER_EVENT failed", lines, "账号没建成，授权也不会成功")
        self.assertEqual(lines[-1], "summary created=1 updated=0 unchanged=0 failed=8")
        self.assertIn("refused on purpose", result.stderr)
        self.assert_output_hides(result)

    def test_failed_lookup_stops_instead_of_guessing(self):
        """现状查不到时不能当成“都没有”去重写。"""
        for command in ("exportMetadata", "listAcl"):
            self.change(broken=[command])
            self.forget_calls()
            with self.subTest(command=command):
                result = self.apply("topic USER_EVENT\nacl demo-user Topic:USER_EVENT Pub\n")
                self.assertEqual(result.returncode, 1)
                self.assertNotIn("createAcl", self.commands())
        self.assertEqual(self.state["acls"], {})

    def test_wrong_admin_credentials_stop_at_the_first_call(self):
        self.change(admin="from-an-older-install")
        result = self.apply(self.DESIRED)
        self.assertEqual((result.returncode, result.stdout), (1, ""))
        self.assertEqual(self.commands(), ["listUser"])
        self.assert_output_hides(result)

    def test_init_waits_for_the_registration_and_checks_the_admin(self):
        """broker 健康之后可能还没登记到 namesrv，要等；整个过程只读。"""
        self.change(registered_after=3)
        result = self.initialize()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.commands(), ["clusterList"] * 4 + ["getUser"])
        self.assert_output_hides(result)

    def test_init_refuses_a_broker_registered_under_another_address(self):
        """换了对外地址而 broker 还在用旧地址登记时，客户端会连错，要报出来。"""
        self.change(registered="old.example:10911")
        result = self.initialize()
        self.assertEqual(result.returncode, 1)
        self.assertIn("MW_ADVERTISE_HOST", result.stderr)
        self.assertEqual(len(self.commands()), 60)

    def test_init_explains_an_admin_password_from_an_older_data_directory(self):
        self.change(admin="from-an-older-install")
        result = self.initialize()
        self.assertEqual(result.returncode, 1)
        self.assertIn("MW_ROCKETMQ_ADMIN_PASSWORD", result.stderr)
        self.assert_output_hides(result)

    def check(self, **state):
        self.change(**state)
        result = self.run_script("rocketmq/check.sh", self.variables)
        self.assert_output_hides(result)
        return result

    def test_a_message_goes_out_and_comes_back_through_the_registered_address(self):
        """刚建的主题要过一会儿才查得到，所以会多试几次。"""
        result = self.check(unknown_for=2)
        self.assertEqual((0, 1), (result.returncode, len(result.stdout.splitlines())), result.stderr)
        self.assertEqual((["fleet-check"], 2), (self.state["topics"], len(self.state["messages"])))
        created, = [call for call in self.calls("java") if "updateTopic" in call]
        self.assertEqual("mw.example:10911", created[created.index("-b") + 1])

    def test_what_does_not_work_with_messages_is_named(self):
        before = self.state
        for state, message in (({"broken": ["updateTopic"]}, "连不上 broker"), ({"broken": ["sendMessage"]}, "消息发不出去"),
                               ({"broken": ["consumeMessage"]}, "收不回来"), ({"keeps": False}, "收不回来"),
                               ({"trusting": True}, "认证没有生效"), ({"refusal": "connect to mw.example:10911 failed"}, "别的错")):
            with self.subTest(state=state):
                self.state = before
                result = self.check(**state)
                self.assertEqual((1, ""), (result.returncode, result.stdout))
                self.assertIn(message, result.stderr.splitlines()[-1])


class SeataRunTests(InitScriptTests):

    # 官方启动脚本的要点：靠 $0 找安装目录，Java 放后台，脚本自己跑完就结束。
    LAUNCHER = r"""#!/bin/bash
printf '%s' "$0" >"$MARKS/launcher"
nohup python3 "$MARKS/server.py" &
echo "seata-server is starting"
"""
    SERVER = r"""
import os, signal, sys, time
marks = os.environ["MARKS"]
def stop(*_):
    time.sleep(0.3)
    open(os.path.join(marks, "stopped"), "w").close()
    sys.exit(5)
signal.signal(signal.SIGTERM, stop)
if os.environ.get("CRASH"):
    sys.exit(7)
# run.sh 在启动脚本返回之后才设好信号处理，隔一会儿再报就绪，免得用例的信号到得比它早。
time.sleep(0.5)
open(os.path.join(marks, "ready"), "w").close()
# 用例中途失败时没人来停它，一分钟后自己退出。
time.sleep(60)
"""

    def setUp(self):
        super().setUp()
        self.launcher = self.root / "bin with space" / "seata-server.sh"
        self.launcher.parent.mkdir()
        self.launcher.write_text(self.LAUNCHER)
        (self.root / "server.py").write_text(self.SERVER)
        self.variables = {"SEATA_LAUNCHER": str(self.launcher), "MARKS": str(self.root)}

    def test_container_ends_with_the_status_of_the_server(self):
        """Java 自己退出时容器也要退出，restart 策略才会拉起；镜像缺省命令会一直挂着。"""
        result = self.run_script("seata/run.sh", {**self.variables, "CRASH": "1"})
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertEqual((self.root / "launcher").read_text(), str(self.launcher))

    def test_stop_signal_reaches_the_server_and_is_waited_for(self):
        """停容器时 Java 收得到信号，并且等它收尾完才退出。"""
        process = subprocess.Popen(["sh", str(INIT / "seata/run.sh")], stdin=subprocess.DEVNULL,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                   env=self.shell_environment(self.variables))
        try:
            deadline = time.monotonic() + 30
            while not (self.root / "ready").exists():
                self.assertLess(time.monotonic(), deadline, "替身没有起来")
                time.sleep(0.05)
            process.terminate()
            self.assertEqual(process.wait(timeout=30), 5)
        finally:
            process.kill()
            process.wait()
        self.assertTrue((self.root / "stopped").exists())


if __name__ == "__main__":
    unittest.main()
