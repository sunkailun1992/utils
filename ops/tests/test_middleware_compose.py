"""中间件编排（ops/compose/middleware）的结构合同：服务齐全、会自愈、有上限、换机器只改 .env，仓库里不带私有值。不需要 Docker。"""
import json
import re
import sys
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
MIDDLEWARE = OPS / "compose/middleware"
sys.path[:0] = [str(OPS / "scripts"), str(MIDDLEWARE)]
import bootstrap
from fleet_provision import GROUP_NEEDS, SERVICE_GROUPS
from render_nacos import yaml_json

LONG_RUNNING = {"postgres", "redis", "nacos", "rocketmq-namesrv", "rocketmq-broker", "seata", "keycloak", "openbao"}
ONE_SHOT = {"prepare", "tls-init", "postgres-init", "nacos-init", "rocketmq-init", "openbao-init"}
OPTIONAL = {"openbao-agent": "identity", "qdrant": "vector", "rocketmq-dashboard": "console", "neo4j": "graph",
            "rustfs": "storage", "elasticsearch": "monitoring", "collector": "monitoring", "log-agent": "monitoring",
            "jaeger": "monitoring", "grafana": "monitoring", "prometheus": "monitoring-identity",
            "prometheus-agent": "monitoring-identity", "kibana": "kibana", "litellm": "ai"}
OPTIONAL_ONE_SHOT = {"rustfs-init": "storage", "elasticsearch-init": "monitoring", "litellm-init": "ai"}
GROUP_OF = {**OPTIONAL, **OPTIONAL_ONE_SHOT}

# 样例里有、compose.yaml 用不到的键，各有各的用途；别的键没人用就该删掉。
KEYS_FOR_BOOTSTRAP = {
    "MW_HOST_TYPE": "只作记录",
    "MW_DOCKER": "bootstrap.py 调 Docker 的命令",
    "MW_START_TIMEOUT_SECONDS": "bootstrap.py up 的等待上限",
    "MW_RAG_ENGINE_PORT": "服务目录里的 RAG 引擎对外的端口，环境参数里它的地址由这个拼",
    "MW_WEB_PORT": "服务目录里的管理后台对外的端口，环境参数里它的地址由这个拼",
}
# 不进这个分组任何容器的环境变量、由 prepare 写成文件给服务读的私有值。
THROUGH_FILES = {"monitoring": {"MW_ACTUATOR_TOKEN"}, "engine": {"MW_KEYCLOAK_PROMETHEUS_SECRET"}}
# 容器在服务目录里的分组，它发布的端口。
PORTS_ELSEWHERE = {"engine": {"MW_RAG_ENGINE_PORT"}, "web": {"MW_WEB_PORT"}}
GENERATED = {"password", "base64-32", "hex-32"}
PRIVATE_KEY = re.compile(r"(?:PASSWORD|SECRET|TOKEN|IDENTITY_KEY|IDENTITY_VALUE)$")
# 由人填的私有值：init 不替它生成，样例里空着。
TYPED_KEY = re.compile(r"_API_KEY$")
PRIVATE_VARIABLE = re.compile(
    r"(?:PASSWORD|SECRET|SECRETKEY|(?:SECRET|MASTER|SALT|API)_KEY|TOKEN|IDENTITY_KEY|IDENTITY_VALUE|REDISCLI_AUTH|NEO4J_AUTH|DATABASE_URL)$")
INTERPOLATION = re.compile(r"\$\{(MW_[A-Z0-9_]+)(?:(:-|:\?)([^{}]*))?\}")
IMAGE = re.compile(r"[a-z0-9./_-]+:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}")
# init 会写进 .env 的三项，用例里随便填一个。
FILLED = {"MW_DATA_ROOT": "/data-root", "MW_ADVERTISE_HOST": "mw.example", "MW_HOME_ENV": "demo"}


def interpolate(text, values):
    """按 Compose 的规则代入：空值等同没给，:- 取缺省值，:? 报错。缺省值里还可以再套一个，从里往外代。"""
    def replace(match):
        key, operator, argument = match.groups()
        if values.get(key):
            return values[key]
        if operator == ":?":
            raise AssertionError(f"必填的 {key} 没有值")
        return argument or ""
    text = str(text)
    while INTERPOLATION.search(text):
        text = INTERPOLATION.sub(replace, text)
    return text


def read_sample(path):
    """读主机样例，返回 {键: (值, 生成种类)}。

    Compose 把“键= # 说明”里的说明读成值，所以行内只允许 generate 标注，其余写法一律报错。"""
    entries = {}
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line or line.startswith("#"):
            continue
        match = re.fullmatch(r'(MW_[A-Z0-9_]+)=(?: # generate:([a-z0-9-]+)|("[^"]*"|[^\s"#]*))', line)
        if match is None or match.group(1) in entries:
            raise AssertionError(f"{path.name} 第 {number} 行写法不对或键重复")
        key, generate, value = match.groups()
        entries[key] = ((value or "").strip('"'), generate)
    return entries


def environment(service):
    declared = service.get("environment", {})
    if isinstance(declared, list):
        return dict(item.split("=", 1) for item in declared)
    return declared


def binds(service, values):
    """服务的目录绑定，逐条给（宿主路径, 容器路径, 是否只读）；tmpfs 不算。"""
    for volume in service.get("volumes", []):
        if isinstance(volume, dict):
            if volume["type"] != "tmpfs":
                yield interpolate(volume["source"], values), volume["target"], volume.get("read_only", False)
            continue
        source, target, *mode = interpolate(volume, values).split(":")
        yield source, target, "ro" in mode


def megabytes(text):
    number, unit = re.fullmatch(r"(\d+)([mg])b?", text).groups()
    return int(number) * (1024 if unit == "g" else 1)


class MiddlewareComposeTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.text = (MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8")
        cls.compose = yaml_json(cls.text)
        cls.services = cls.compose["services"]
        cls.samples = {kind: read_sample(MIDDLEWARE / f"hosts/{kind}.env.example") for kind in ("linux", "nas")}

    def host(self, kind="linux", **overrides):
        """一台主机的 .env：样例加上 init 会填的值。"""
        filled = {key: value or ("generated" if generate else FILLED.get(key, ""))
                  for key, (value, generate) in self.samples[kind].items()}
        return {**filled, **overrides}

    def ports(self, name, values):
        """服务发布的端口，{宿主端口: 容器端口}。"""
        published = {}
        for port in self.services[name].get("ports", []):
            _, host, container = interpolate(port, values).rsplit(":", 2)
            published[int(host)] = int(container)
        return published

    def test_core_services_are_complete_and_optional_ones_sit_behind_their_profile(self):
        """14 个核心服务都在；GROUP_OF 里的不带上它的分组就不会起。"""
        self.assertEqual(set(self.services), LONG_RUNNING | ONE_SHOT | set(GROUP_OF))
        for name, service in self.services.items():
            with self.subTest(service=name):
                self.assertEqual(service.get("profiles", []), [GROUP_OF[name]] if name in GROUP_OF else [])

    def test_a_group_only_depends_on_the_core_and_the_group_it_names(self):
        """只开一个分组也要起得来：依赖了没开的服务，Compose 会说它没有定义。"""
        for name, group in GROUP_OF.items():
            for dependency in self.services[name].get("depends_on", {}):
                with self.subTest(service=name, dependency=dependency):
                    self.assertIn(GROUP_OF.get(dependency), (None, group, *GROUP_NEEDS.get(group, ())))

    def test_every_private_value_of_a_group_is_checked_before_it_starts(self):
        """可选分组里不写必填插值，缺了值 Compose 不会说；bootstrap.py 照 GROUP_KEYS 在起之前报。"""
        required = {key for key, operator, _ in INTERPOLATION.findall(self.text) if operator == ":?"}
        for group in bootstrap.GROUPS:
            text = json.dumps([self.services[name] for name in GROUP_OF if GROUP_OF[name] == group])
            private = {key for key, _, _ in INTERPOLATION.findall(text) if PRIVATE_KEY.search(key)}
            with self.subTest(group=group):
                self.assertEqual((private - required) | THROUGH_FILES.get(group, set()), set(bootstrap.GROUP_KEYS.get(group, ())))

    def test_every_port_of_a_group_is_known_to_bootstrap(self):
        """没开的分组不占端口，bootstrap.py 照 GROUP_PORTS 略过它们；漏一个，没起的服务也会被报端口冲突。"""
        for group in bootstrap.GROUPS:
            ports = {key for name in GROUP_OF if GROUP_OF[name] == group for port in self.services[name].get("ports", [])
                     for key, _, _ in INTERPOLATION.findall(port) if key.endswith("_PORT")}
            with self.subTest(group=group):
                self.assertEqual(ports | PORTS_ELSEWHERE.get(group, set()), set(bootstrap.GROUP_PORTS.get(group, ())))

    def test_every_group_is_one_that_bootstrap_brings_along(self):
        """编排里的分组不是能写进 MW_PROFILES 的，就是登记过证书代理才带上的。两边差一个名字，那一组就永远起不来。"""
        identity = {group: agent for group, agent, _ in bootstrap.IDENTITY_GROUPS}
        self.assertEqual(set(OPTIONAL.values()), set(bootstrap.GROUPS) - set(SERVICE_GROUPS) | set(identity))
        self.assertEqual(set(PORTS_ELSEWHERE), set(SERVICE_GROUPS))
        self.assertLessEqual({follows for _, _, follows in bootstrap.IDENTITY_GROUPS}, {"", *bootstrap.GROUPS})
        for group, agent in identity.items():
            sources = {source for name, service in self.services.items() if OPTIONAL.get(name) == group
                       for source, _, _ in binds(service, self.host())}
            with self.subTest(group=group):
                self.assertIn(self.host()["MW_DATA_ROOT"] + "/agents/" + agent, sources)

    def test_only_the_agreed_compose_features_are_used(self):
        """只用老版本 Compose v2 也有的能力；不写死容器名，同一台机器才能起第二套。"""
        self.assertEqual({key for key in self.compose if not key.startswith("x-")}, {"name", "services"})
        self.assertEqual(self.compose["name"], "${MW_PROJECT:-fleet-mw}")
        for name, service in self.services.items():
            with self.subTest(service=name):
                self.assertFalse({"container_name", "env_file", "configs", "secrets", "extends", "build", "privileged",
                                  "network_mode"} & set(service))

    def test_long_running_services_recover_and_are_bounded(self):
        """常驻服务都有健康检查、自动重启、可在 .env 里调的内存上限与时区。"""
        for name in sorted((LONG_RUNNING | set(OPTIONAL)) & set(self.services)):
            service = self.services[name]
            with self.subTest(service=name):
                self.assertEqual(service["restart"], "unless-stopped")
                self.assertRegex(str(service.get("mem_limit")), r"^\$\{MW_[A-Z0-9_]+_MEMORY:-\d+m\}$")
                # PROBES 里的镜像没有外壳，自己做不了，由 bootstrap.py 借旁边的容器问。
                self.assertEqual(name not in bootstrap.PROBES, bool(service.get("healthcheck", {}).get("test")))
                self.assertEqual(environment(service).get("TZ"), "${MW_TZ:-Asia/Singapore}")

    def test_one_shot_tasks_never_restart(self):
        """一次性任务失败要停下来给人看；restart 必须是带引号的 "no"，不带引号会被读成布尔值。"""
        for name in sorted((ONE_SHOT | set(OPTIONAL_ONE_SHOT)) & set(self.services)):
            with self.subTest(service=name):
                self.assertEqual(self.services[name]["restart"], "no")

    def test_one_shot_tasks_run_as_root(self):
        """它们的脚本是从 ./init 绑进来的：有些 NAS 只认容器的主组，缺省用户不是 root 的镜像在那里读不到。"""
        for name in sorted((ONE_SHOT | set(OPTIONAL_ONE_SHOT)) & set(self.services)):
            service = self.services[name]
            if not service["image"].startswith(("postgres:", "nacos/nacos-server:")):  # 这两个镜像缺省就是 root
                with self.subTest(service=name):
                    self.assertEqual("0:0", service.get("user"))

    def test_dependencies_wait_for_the_right_moment(self):
        """依赖一次性任务要等它成功退出，依赖常驻服务要等它健康；常驻服务都排在建目录的 prepare 之后。"""
        for name, service in self.services.items():
            for dependency, rule in service.get("depends_on", {}).items():
                with self.subTest(service=name, dependency=dependency):
                    once = dependency in ONE_SHOT or dependency in OPTIONAL_ONE_SHOT
                    expected = "service_completed_successfully" if once else "service_healthy"
                    self.assertEqual(rule, {"condition": expected})
        for name in sorted((LONG_RUNNING | set(OPTIONAL)) & set(self.services)):
            reached, pending = set(), [name]
            while pending:
                current = pending.pop()
                if current not in reached:
                    reached.add(current)
                    pending += self.services.get(current, {}).get("depends_on", {})
            with self.subTest(service=name):
                self.assertIn("prepare", reached)

    def images(self):
        """各服务的镜像。Keycloak 可以用 MW_KEYCLOAK_IMAGE 换掉，这里看的是锁定的缺省值。"""
        return {name: re.sub(r"^\$\{MW_KEYCLOAK_IMAGE:-(.+)\}$", r"\1", service["image"])
                for name, service in self.services.items()}

    def test_images_are_pinned_and_one_version_has_one_digest(self):
        """镜像写成“仓库:版本@摘要”；同一个版本在不同服务里不能是两个摘要。"""
        digests = {}
        for name, image in self.images().items():
            with self.subTest(service=name):
                self.assertRegex(image, "^" + IMAGE.pattern + "$")
                tag, digest = image.split("@")
                self.assertEqual(digests.setdefault(tag, digest), digest)

    def test_image_digests_have_been_locked(self):
        """64 个 0 是起草时的占位，拉不下来；跑过 lock_images.py 之后这条才会过。"""
        for name, image in self.images().items():
            with self.subTest(service=name):
                self.assertFalse(image.endswith("0" * 64))

    def test_only_directories_are_bound_and_data_stays_under_one_root(self):
        """不绑单个文件：换文件会换 inode，NAS 上还读不到。数据只在数据根下，初始化目录一律只读。"""
        for kind in self.samples:
            values = self.host(kind)
            # 数据根取这台主机自己的值：linux 样例带缺省值，nas 样例留空、由 init 填。
            under_root = re.compile("^" + re.escape(values["MW_DATA_ROOT"]) + r"(?:/[A-Za-z0-9-]+)*$")
            for name, service in self.services.items():
                for source, target, read_only in binds(service, values):
                    with self.subTest(host=kind, service=name, target=target):
                        if source.startswith("./init/"):
                            self.assertTrue((MIDDLEWARE / source).is_dir())
                            self.assertTrue(read_only)
                        else:
                            self.assertRegex(source, under_root)

    def test_broker_carries_the_provision_script(self):
        """bootstrap.py provision 在 broker 容器里执行 /fleet-init/rocketmq/apply.sh。"""
        self.assertIn(("./init/rocketmq", "/fleet-init/rocketmq", True),
                      list(binds(self.services["rocketmq-broker"], self.host())))
        self.assertTrue((MIDDLEWARE / "init/rocketmq/apply.sh").is_file())

    def test_the_dashboard_keeps_its_management_endpoints_closed(self):
        """镜像里写死了一个账号，源码公开，能打开它的全部管理接口。这些接口用不着。"""
        self.assertEqual("-1", self.services["rocketmq-dashboard"]["environment"]["MANAGEMENT_SERVER_PORT"])

    def test_nothing_calls_its_vendor(self):
        """上报使用统计、查新版本、从网上取插件与价目表，这些镜像缺省都开着。装在内网里用不着，断了网的机器上还会一遍遍地等。
        Grafana 的开关多，在 test_middleware_monitoring.py 里。"""
        switches = {
            "keycloak": {"LIQUIBASE_ANALYTICS_ENABLED": "false"},
            "qdrant": {"QDRANT__TELEMETRY_DISABLED": "true"},
            "neo4j": {"NEO4J_dbms_usage__report_enabled": "false"},
            "rustfs": {"RUSTFS_CHECK_UPDATE": "false"},
            "litellm": {"LITELLM_LOCAL_MODEL_COST_MAP": "true", "LITELLM_TELEMETRY_DISABLED": "true", "CHECKPOINT_DISABLE": "1"},
            "kibana": {"TELEMETRY_OPTIN": "false", "NEWSFEED_ENABLED": "false"},
        }
        for name, expected in switches.items():
            with self.subTest(service=name):
                given = environment(self.services[name])
                self.assertEqual(expected, {key: given.get(key) for key in expected})
        self.assertIn("--xpack.fleet.isAirGapped=true", self.services["kibana"]["command"])

    def test_every_check_runs_a_script_its_service_can_read(self):
        """bootstrap.py check 找的服务属于那个分组，核心服务的不写分组。脚本真的挂在里面；没有挂的写成 @路径，内容由它当参数带进去，
        用哪个外壳跑看脚本的第一行。"""
        for group, title, command in bootstrap.CHECKS:
            service, = [word for word in command if word in self.services]
            with self.subTest(check=title):
                self.assertEqual(GROUP_OF.get(service, ""), group)
                carried = [word[1:] for word in command if word.startswith("@")]
                if carried:
                    text = (MIDDLEWARE / carried[0]).read_text(encoding="utf-8")
                    self.assertEqual(("#!/bin/" + command[-3], "-c"), (text.partition("\n")[0], command[-2]))
                    continue
                given = [word for word in command if word.startswith("/fleet-init/")]
                script, = given or [word for word in self.services[service]["entrypoint"] if word.startswith("/fleet-init/")]
                mounted = {target: source for source, target, _ in binds(self.services[service], self.host())}
                if given and command[0] == "run":  # 不换掉入口，这个路径就成了服务自己那个脚本的参数
                    self.assertEqual("sh", command[command.index("--entrypoint") + 1])
                self.assertTrue((MIDDLEWARE / mounted[script.rpartition("/")[0]] / script.rpartition("/")[2]).is_file())

    def test_kibana_gets_its_private_values_through_a_file(self):
        """镜像把它认识的环境变量都转成命令行参数，口令写在那里，主机上谁都看得到。换个它不认识的名字，在配置文件里引用。"""
        kibana = self.services["kibana"]
        private = {name for name, value in environment(kibana).items()
                   if any(PRIVATE_KEY.search(key) for key, _, _ in INTERPOLATION.findall(str(value)))}
        config = (MIDDLEWARE / "init/kibana/kibana.yml").read_text(encoding="utf-8")
        self.assertTrue(private)
        self.assertEqual({name for name in private if not name.startswith("FLEET_KIBANA_")}, set())
        self.assertEqual(set(re.findall(r"\$\{(\w+)\}", config)), private)
        folder = {target for _, target, _ in binds(kibana, self.host())}
        self.assertIn(kibana["command"][kibana["command"].index("-c") + 1].rpartition("/")[0], folder)

    def test_the_model_gateway_loads_the_files_prepare_put_in_place(self):
        """配置与日志器由 prepare 放进数据根；网关在配置旁边找日志器，两个要在同一个目录里。"""
        gateway = self.services["litellm"]
        folder = gateway["command"][gateway["command"].index("--config") + 1].rpartition("/")[0]
        self.assertIn((self.host()["MW_DATA_ROOT"] + "/litellm/config", folder, True), list(binds(gateway, self.host())))
        config = (MIDDLEWARE / "init/litellm/config.yaml").read_text(encoding="utf-8")
        for name in re.findall(r"\b(fleet_\w+)\.\w+", config):
            self.assertTrue((MIDDLEWARE / "init/litellm" / (name + ".py")).is_file())
        self.assertIn("fleet_safe_logger.safe_logger", config)
        # 每分钟的次数是各工作进程自己数的，开几个就按几倍放行。
        self.assertEqual("1", gateway["command"][gateway["command"].index("--num_workers") + 1])

    def test_the_model_gateway_keeps_nothing_people_wrote(self):
        """问答的正文不进它的库，也不进日志与链路；它自己的报错会带着上游返回的原文，所以也不打。"""
        config = (MIDDLEWARE / "init/litellm/config.yaml").read_text(encoding="utf-8")
        for line in ("store_prompts_in_spend_logs: false", "disable_error_logs: true", "turn_off_message_logging: true",
                     "redact_messages_in_exceptions: true"):
            with self.subTest(line=line):
                self.assertRegex(config, "(?m)^  " + line + "$")
        variables = environment(self.services["litellm"])
        self.assertEqual(("CRITICAL", "false", "NO_CONTENT"), (
            variables["LITELLM_LOG"], variables["LITELLM_OTEL_V2"], variables["OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT"]))

    def test_started_scripts_are_mounted_into_their_container(self):
        """entrypoint 与 command 里写的 /fleet-init/… 脚本，要真的在绑进去的目录里。"""
        for name, service in self.services.items():
            mounted = {target: source for source, target, _ in binds(service, self.host())}
            for word in [*service.get("entrypoint", []), *service.get("command", [])]:
                if word.startswith("/fleet-init/"):
                    folder, _, script = word.rpartition("/")
                    with self.subTest(service=name, script=word):
                        self.assertIn(folder, mounted)
                        self.assertTrue((MIDDLEWARE / mounted[folder] / script).is_file())

    @staticmethod
    def names(pattern, *files):
        """init/ 下几个文件里匹配到的变量名。"""
        return {name for file in files
                for name in re.findall(pattern, (MIDDLEWARE / "init" / file).read_text(encoding="utf-8"))}

    def test_init_scripts_receive_every_variable_they_need(self):
        """漏传一个变量，任务一起来就失败：prepare 逐个核对的、模板里 @键@ 的、脚本写成 ${键:?} 的都要在编排里。"""
        required, placeholder = r"(?<=\$\{)[A-Z0-9_]+(?=:\?\})", r"(?<=@)[A-Z][A-Z0-9_]*(?=@)"
        needed = {"prepare": self.names(r"\bMW_[A-Z0-9_]+", "prepare/prepare.sh")
                  | self.names(placeholder, "redis/redis.conf.template", "rocketmq/broker.conf.template",
                               *(path.relative_to(MIDDLEWARE / "init") for path in (MIDDLEWARE / "init/observability").rglob("*")
                                 if path.is_file())) - {"FLEET_LOG_STREAM", "FLEET_PUBLIC_HOST"},  # 这两个由 prepare.sh 自己算
                  "postgres-init": self.names(required, "postgres/init.sh", "postgres/check.sh") | {"LITELLM_DB_PASSWORD"},
                  "redis": self.names(required, "redis/check.sh"),
                  "rocketmq-dashboard": self.names(required, "console/check.sh"),
                  "nacos-init": self.names(required, "nacos/init.sh"),
                  "rocketmq-init": self.names(required, "rocketmq/lib.sh", "rocketmq/init.sh", "rocketmq/check.sh"),
                  "rocketmq-broker": self.names(required, "rocketmq/lib.sh"),
                  "neo4j": self.names(required, "neo4j/check.sh"),
                  "rustfs-init": self.names(required, "rustfs/init.sh"),
                  "elasticsearch-init": self.names(required, "elasticsearch/init.sh", "observability/check.sh"),
                  "litellm-init": self.names(r"\bMW_[A-Z0-9_]+", "litellm/init.py")}
        for name, variables in needed.items():
            with self.subTest(service=name):
                self.assertTrue(variables)
                # ROCKETMQ_HOME 是镜像自带的。
                self.assertEqual(sorted(variables - {"ROCKETMQ_HOME"} - set(environment(self.services[name]))), [])

    def test_no_private_value_address_or_environment_name_is_committed(self):
        """编排、样例与初始化文件里没有口令、主机地址、环境名；换环境、换机器只动 .env。"""
        files = [MIDDLEWARE / "compose.yaml", *sorted((MIDDLEWARE / "hosts").glob("[!.]*")),
                 *sorted(path for path in (MIDDLEWARE / "init").rglob("[!.]*") if path.is_file())]
        for path in files:
            text = path.read_text(encoding="utf-8")
            with self.subTest(file=path.name):
                self.assertLessEqual(set(re.findall(r"\b\d{1,3}(?:\.\d{1,3}){3}\b", text)), {"0.0.0.0", "127.0.0.1"})
                self.assertNotRegex(text, r"github[-_](?:dev|ci|test|prod)")
        for name, service in self.services.items():
            for key, value in environment(service).items():
                if PRIVATE_VARIABLE.search(key):
                    with self.subTest(service=name, variable=key):
                        self.assertRegex(str(value), r"\$\{MW_[A-Z0-9_]+(?::\?[^{}]+|:-)\}")
        for key, operator, argument in INTERPOLATION.findall(self.text):
            if (PRIVATE_KEY.search(key) or TYPED_KEY.search(key)) and operator != ":?":
                with self.subTest(key=key):
                    self.assertEqual(argument, "", "私有值不许有缺省值")

    def test_optional_services_have_no_required_interpolation(self):
        """没启用的分组 Compose 也会解析，写了 :? 就会拖累只起核心服务的机器。"""
        for name in GROUP_OF:
            with self.subTest(service=name):
                self.assertNotIn(":?", json.dumps(self.services[name], ensure_ascii=False))

    def test_every_key_is_in_both_samples_and_every_sample_key_is_used(self):
        """compose.yaml 用到的键两份样例都有；样例里的键都有人用，bootstrap.py 自己用的在名单里写明用途。"""
        used = set(re.findall(r"\$\{(MW_[A-Z0-9_]+)", self.text))
        self.assertFalse(used & set(KEYS_FOR_BOOTSTRAP), "已经在编排里用到的键不用列进名单")
        for kind, entries in self.samples.items():
            with self.subTest(sample=kind):
                self.assertEqual(sorted(used - set(entries)), [], "样例缺的键")
                self.assertEqual(sorted(set(entries) - used - set(KEYS_FOR_BOOTSTRAP)), [], "没人用的键")

    def test_samples_share_keys_and_leave_private_values_to_init(self):
        """两份样例键与顺序相同；私有值全部留空并标生成种类，别的键不标；要人给的几项留空，不猜。"""
        self.assertEqual(list(self.samples["linux"]), list(self.samples["nas"]))
        blank = {"linux": {"MW_ADVERTISE_HOST", "MW_PUBLIC_HOST", "MW_PUBLIC_HOST_ADDRESS", "MW_HOME_ENV", "MW_PROFILES",
                           "MW_KEYCLOAK_IMAGE", "MW_QWEN_API_KEY", "MW_DEEPSEEK_API_KEY"}}
        blank["nas"] = blank["linux"] | {"MW_DATA_ROOT"}
        for kind, entries in self.samples.items():
            for key, (value, generate) in entries.items():
                with self.subTest(sample=kind, key=key):
                    self.assertEqual(generate is not None, bool(PRIVATE_KEY.search(key)))
                    self.assertTrue(generate is None or generate in GENERATED)
                    self.assertEqual(value == "", generate is not None or key in blank[kind])
            self.assertEqual(entries["MW_HOST_TYPE"][0], kind)
            # Nacos 要求令牌密钥是 Base64，原文至少 32 字节，别的种类过不了它的启动检查。
            self.assertEqual(entries["MW_NACOS_AUTH_TOKEN"][1], "base64-32")

    def test_every_port_follows_the_bind_address(self):
        """端口都绑在 MW_BIND_ADDRESS 上，改成内网地址就一个都不漏；同一台机器上宿主端口不重复。"""
        for name, service in self.services.items():
            for port in service.get("ports", []):
                with self.subTest(service=name, port=port):
                    self.assertTrue(port.startswith("${MW_BIND_ADDRESS:-0.0.0.0}:"))
        for kind in self.samples:
            values = self.host(kind)
            published = [host for name in self.services for host in self.ports(name, values)]
            with self.subTest(sample=kind):
                self.assertEqual(sorted(published), sorted(set(published)))

    def test_broker_and_seata_listen_on_the_published_port(self):
        """broker 把“对外主机:监听端口”登记给客户端，Seata 把它写进全局事务号，所以宿主端口、容器端口、监听端口要同号。"""
        values = self.host(MW_ROCKETMQ_BROKER_PORT="20911", MW_SEATA_PORT="17091")
        self.assertEqual(self.ports("rocketmq-broker", values), {20911: 20911})
        self.assertEqual(self.ports("seata", values), {17091: 17091})
        for name, host_key, port_key, port in (
                ("rocketmq-broker", "ROCKETMQ_ADVERTISE_HOST", "ROCKETMQ_BROKER_PORT", "20911"),
                ("seata", "SEATA_IP", "SEATA_PORT", "17091")):
            variables = environment(self.services[name])
            with self.subTest(service=name):
                self.assertEqual(interpolate(variables[port_key], values), port)
                self.assertEqual(interpolate(variables[host_key], values), "mw.example")
                self.assertIn("$$" + port_key, " ".join(self.services[name]["healthcheck"]["test"]))

    def test_nacos_grpc_port_is_a_thousand_above_the_main_port(self):
        """客户端自己把主端口加 1000 去连 gRPC，两份样例都要守这个关系。"""
        for kind, entries in self.samples.items():
            with self.subTest(sample=kind):
                self.assertEqual(int(entries["MW_NACOS_GRPC_PORT"][0]), int(entries["MW_NACOS_PORT"][0]) + 1000)
                self.assertEqual(self.ports("nacos", self.host(kind))[int(entries["MW_NACOS_GRPC_PORT"][0])], 9848)

    def test_nas_sample_publishes_the_ports_already_in_use_there(self):
        """NAS 样例的端口照现网：以后从现网切过来，使用方不用改地址表。"""
        values = self.host("nas")
        for name, expected in {
                "postgres": {5432: 5432},
                "redis": {6379: 6379},
                "nacos": {8848: 8848, 9848: 9848, 18080: 8080},
                "rocketmq-namesrv": {9876: 9876},
                "rocketmq-broker": {10911: 10911},
                "seata": {7091: 7091},
                "qdrant": {6333: 6333},
                "rocketmq-dashboard": {18082: 8082},
                "neo4j": {7474: 7474, 7687: 7687},
                "rustfs": {18900: 9000},
                "elasticsearch": {9200: 9200},
                "collector": {14318: 4318},
                "jaeger": {16686: 16686},
                "grafana": {13000: 3000},
                "kibana": {5601: 5601},
                "litellm": {14000: 4000}}.items():
            with self.subTest(service=name):
                self.assertEqual(self.ports(name, values), expected)
        self.assertEqual((values["MW_KEYCLOAK_PORT"], values["MW_OPENBAO_PORT"], values["MW_WEB_PORT"]), ("18443", "18200", "10443"))

    def test_heaps_leave_room_inside_the_container_limit(self):
        """堆、直接内存或 Redis 数据上限加起来，比容器上限至少小 200 MB（元空间、线程栈、fork 时复制的页），
        否则装满之前先被系统杀掉。"""
        seata_direct = megabytes(environment(self.services["seata"])["JVM_MaxDirectMemorySize"])
        kibana_heap = int(re.search(r"--max-old-space-size=(\d+)$", environment(self.services["kibana"])["NODE_OPTIONS"]).group(1))
        jaeger_heap = int(re.fullmatch(r"(\d+)MiB", environment(self.services["jaeger"])["GOMEMLIMIT"]).group(1))
        for kind in self.samples:
            size = {key: megabytes(value) for key, value in self.host(kind).items()
                    if re.search(r"_(?:MEMORY|HEAP|MAXMEMORY|PAGECACHE)$", key)}
            for limit, inside in (
                    ("MW_REDIS_MEMORY", size["MW_REDIS_MAXMEMORY"]),
                    ("MW_NACOS_MEMORY", size["MW_NACOS_HEAP"]),
                    ("MW_ROCKETMQ_NAMESRV_MEMORY", size["MW_ROCKETMQ_NAMESRV_HEAP"]),
                    ("MW_ROCKETMQ_BROKER_MEMORY",
                     size["MW_ROCKETMQ_BROKER_HEAP"] + size["MW_ROCKETMQ_BROKER_DIRECT_MEMORY"]),
                    ("MW_SEATA_MEMORY", size["MW_SEATA_HEAP"] + seata_direct),
                    ("MW_ROCKETMQ_DASHBOARD_MEMORY", size["MW_ROCKETMQ_DASHBOARD_HEAP"]),
                    ("MW_NEO4J_MEMORY", size["MW_NEO4J_HEAP"] + size["MW_NEO4J_PAGECACHE"]),
                    # Elasticsearch 自己把直接内存的上限定成堆的一半。
                    ("MW_ELASTICSEARCH_MEMORY", size["MW_ELASTICSEARCH_HEAP"] * 3 // 2),
                    ("MW_KIBANA_MEMORY", kibana_heap),
                    ("MW_JAEGER_MEMORY", jaeger_heap)):
                with self.subTest(sample=kind, limit=limit):
                    self.assertLessEqual(inside + 200, size[limit])


if __name__ == "__main__":
    unittest.main()
