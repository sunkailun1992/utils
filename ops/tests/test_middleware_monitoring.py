"""监控这一组：拷过来的配置没有走样，按开着的分组渲染，几份配置与编排互相对得上，核对脚本说得准。

配置先经真的 prepare.sh 渲染再看，curl 用替身。不需要 Docker：组件读不读得懂这些配置、起不起得来，以中间件演练为准。"""
import hashlib
import json
import re
import stat
import sys
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
MIDDLEWARE = OPS / "compose/middleware"
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "openbao"), str(MIDDLEWARE), str(OPS / "observability")]
import bootstrap
import render as existing
from enroll_service import _CREDENTIALS as CREDENTIAL_FILES
from fleet_provision import SERVICES as FLEET_SERVICES
from render_nacos import yaml_json
from test_middleware_init_scripts import INIT, InitScriptTests, PrepareCase
from test_services_compose import HEALTH_PORTS

HERE, THERE = INIT / "observability", OPS / "observability"

# prepare.sh 放进数据根的监控文件 -> 读它的容器用户。
RENDERED = {
    "collector/config/collector.yaml": "10001:10001", "collector/config/collector.local.yaml": "10001:10001",
    "collector/secrets/otlp_token": "10001:10001",
    "log-agent/config/collector-agent.yaml": "10001:10001", "log-agent/config/collector-agent.local.yaml": "10001:10001",
    "jaeger/config/jaeger.yaml": "10001:10001",
    "prometheus/config/prometheus.yml": "65534:1000", "prometheus/config/alerts.yaml": "65534:1000",
    "prometheus/secrets/actuator_token": "65534:1000", "prometheus/agent/agent.hcl": "100:1000",
    "grafana/provisioning/datasources/fleet.yaml": "472:0", "grafana/provisioning/dashboards/fleet.yaml": "472:0",
    "grafana/provisioning/alerting/fleet.yaml": "472:0", "grafana/dashboards/fleet.json": "472:0",
}
# 开了另一个分组才有的两份：前一份跟着 ai，后一份跟着 engine。
GATEWAY_TOKEN = "prometheus/secrets/litellm_metrics_token"
ENGINE_SECRET = "prometheus/secrets/prometheus_client_secret"


def merged(first, second):
    """Collector 合并两份配置的规则：映射按键合并，别的（包括列表）以后一份为准。"""
    if not (isinstance(first, dict) and isinstance(second, dict)):
        return second
    return {**first, **{key: merged(first[key], value) if key in first else value for key, value in second.items()}}


class CopiedConfigurationTests(unittest.TestCase):
    """现网用的那一套在 ops/observability，新装的从那里拷一份，只有下面写明的地方不同。那边改了、这里没跟上，在这里红。"""

    COPIES = {
        "collector.yaml": ("collector.yaml", {"@FLEET_LOG_STREAM@": "github_dev_runtime_log"}),
        "collector-agent.yaml": ("collector-agent.yaml", {}),
        "jaeger.yaml": ("jaeger.yaml", {}),
        "grafana/alerting.yaml": ("grafana/provisioning/alerting/fleet.yaml", {}),
        "grafana/dashboards.yaml": ("grafana/provisioning/dashboards/fleet.yaml", {"/etc/fleet/dashboards": "/var/lib/grafana/dashboards"}),
        "grafana/fleet.json": ("grafana/dashboards/fleet.json", {"http://@MW_ADVERTISE_HOST@:@MW_JAEGER_PORT@": "http://localhost:16686",
                                                                 "@MW_HOME_ENV@": "github-dev"}),
    }

    def test_copies_differ_only_where_the_machine_does(self):
        for name, (source, changes) in self.COPIES.items():
            text = (HERE / name).read_text(encoding="utf-8")
            with self.subTest(file=name):
                for new, old in changes.items():
                    self.assertIn(new, text)
                    text = text.replace(new, old)
                self.assertEqual((THERE / source).read_text(encoding="utf-8"), text)


class RenderedMonitoringTests(PrepareCase):

    def files(self, profiles="all", environment="demo-a", **changes):
        """在一个全新的数据根里渲染一遍，返回 {相对路径: 正文}。"""
        self.data = self.root / f"data-{len(list(self.root.glob('data*')))}"
        self.data.mkdir()
        result = self.prepare(FLEET_DATA_ROOT=str(self.data), MW_PROFILES=profiles, MW_HOME_ENV=environment, **changes)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_hidden([self.variables[key] for key in self.PRIVATE + self.OPTIONAL], result)
        return {str(path.relative_to(self.data)): path.read_text(encoding="utf-8")
                for path in sorted(self.data.rglob("*")) if path.is_file()}

    def test_only_an_open_group_gets_its_configuration(self):
        """没开监控的机器上没有这些文件，.env 里也可以没有它们要的值。"""
        for profiles, expected in (("", set()), ("vector,ai", set()), ("monitoring", set(RENDERED)),
                                   ("storage, monitoring", set(RENDERED)), ("ai,monitoring", {*RENDERED, GATEWAY_TOKEN}),
                                   ("vector,graph,ai,engine", set()), ("all", {*RENDERED, GATEWAY_TOKEN, ENGINE_SECRET})):
            with self.subTest(profiles=profiles):
                empty = {} if expected else dict.fromkeys(
                    ("MW_OTLP_TOKEN", "MW_ACTUATOR_TOKEN", "MW_GRAFANA_PASSWORD", "MW_KEYCLOAK_PROMETHEUS_SECRET"), "")
                files = self.files(profiles, **empty)
                self.assertEqual(expected, {name for name in files if name.split("/")[0] in {path.split("/")[0] for path in RENDERED}})
                for name in expected:
                    self.assertNotRegex(files[name], r"@[A-Z][A-Z0-9_]*@|(?m:^ *#@)", name)

    def test_conditions_are_paired_and_name_real_groups(self):
        """分组名写错，开着全部分组时照样留得下，只有点名开几组的机器上才会少一段。"""
        found = set()
        for path in sorted(HERE.rglob("*")):
            if path.is_file():
                marks = re.findall(r"(?m)^ *#@(.*)$", path.read_text(encoding="utf-8"))
                found |= {mark.removeprefix("if ") for mark in marks[::2]}
                with self.subTest(file=path.name):
                    self.assertEqual([True, False] * (len(marks) // 2), [mark.startswith("if ") for mark in marks])
                    self.assertEqual(set(), set(marks[1::2]) - {"end"})
        self.assertEqual({"storage", "ai", "engine"}, found)
        self.assertLessEqual(found, set(bootstrap.GROUPS))

    def test_a_closed_group_takes_away_only_its_own_lines(self):
        """模板一行渲染成一行。没开的分组只少它自己那几行，“#@end”后面的都还在：不然它后面的抓取任务会跟着不见。"""
        templates = {path.name: path.read_text(encoding="utf-8") for path in HERE.iterdir() if path.is_file()}
        self.assertEqual(3, sum("#@end" in text for text in templates.values()))
        for profiles, gone in (("monitoring", r"(?ms)^ *#@if .*?^ *#@end\n"), ("all", r"(?m)^ *#@.*\n")):
            files = self.files(profiles)
            for name in RENDERED:
                template = templates.get(Path(name).name)
                if template is not None:
                    with self.subTest(profiles=profiles, file=name):
                        self.assertEqual(len(re.sub(gone, "", template).splitlines()), len(files[name].splitlines()))

    def test_files_belong_to_the_user_that_reads_them(self):
        self.files()
        changed = {call[-1]: call[-2] for call in self.calls("chown")}
        for name, owner in {**RENDERED, GATEWAY_TOKEN: "65534:1000", ENGINE_SECRET: "65534:1000"}.items():
            path = self.data / name
            with self.subTest(file=name):
                self.assertEqual((0o400, owner), (stat.S_IMODE(path.stat().st_mode), changed[str(path) + ".new"]))

    def test_tokens_are_whole_files(self):
        files = self.files()
        self.assertEqual({"collector/secrets/otlp_token": self.variables["MW_OTLP_TOKEN"],
                          "prometheus/secrets/actuator_token": self.variables["MW_ACTUATOR_TOKEN"],
                          GATEWAY_TOKEN: "sk-" + self.variables["MW_LITELLM_METRICS_SECRET"],
                          ENGINE_SECRET: self.variables["MW_KEYCLOAK_PROMETHEUS_SECRET"]},
                         {name: text.strip() for name, text in files.items() if "/secrets/" in name})

    def test_prometheus_finds_its_tokens_and_rules_before_its_configuration(self):
        """它看见配置变了就重读，那时令牌与规则要已经放好。"""
        lines = self.prepare().stdout.splitlines()
        written = [line.split()[0] for line in lines if line.startswith(("prometheus/config/", "prometheus/secrets/"))]
        self.assertEqual((5, "prometheus/config/prometheus.yml"), (len(written), written[-1]))

    def test_logs_go_to_the_stream_the_log_store_was_given(self):
        """日志流由 init/elasticsearch/init.sh 建，名字是环境名换成下划线。"""
        files = self.files(environment="demo-a")
        collector = yaml_json(files["collector/config/collector.yaml"])
        sources = yaml_json(files["grafana/provisioning/datasources/fleet.yaml"])["datasources"]
        self.assertEqual("demo_a_runtime_log", collector["exporters"]["elasticsearch/runtime"]["logs_index"])
        self.assertEqual("demo_a_runtime_log", sources[-1]["jsonData"]["index"])
        self.assertIn("""tr - _)_runtime_log\"""", (INIT / "elasticsearch/init.sh").read_text(encoding="utf-8"))

    def test_prometheus_scrapes_the_services_the_way_the_existing_one_does(self):
        """与 ops/observability/render.py 渲染给现网的逐项相同，只是目标换成编排里的名字。取令牌的那条连接多写一项：信哪个 CA。"""
        config = yaml_json(self.files(environment="github-dev")["prometheus/config/prometheus.yml"])
        wanted = existing.render({
            "environment": "github-dev", "engine": "rag-engine-envoy:8443", "http_mtls": True,
            "keycloak_token_url": "https://mw.example:8443/realms/github-dev/protocol/openid-connect/token",
            "services": {name: f"{name}:{port}" for name, port in HEALTH_PORTS.items()}})
        jobs = {job["job_name"]: job for job in config["scrape_configs"]}
        self.assertEqual(len(jobs), len(config["scrape_configs"]))
        jobs["fleet-rag-engine"]["oauth2"].pop("tls_config")
        self.assertEqual({job["job_name"]: job for job in wanted["scrape_configs"]},
                         {name: job for name, job in jobs.items() if name != "fleet-litellm"})
        self.assertEqual(wanted["global"], config["global"])

    def test_a_token_is_fetched_from_the_address_it_is_issued_at(self):
        """正式证书里只有公开域名，没有容器名。用容器名连、另外报公开域名也不行：Keycloak 拿握手报的名字与请求头里的主机名比，不同就
        回 421。连签发地址，几个名字才是同一个，换不换证书都一样。"""
        for public, name in (("", "mw.example"), ("fleet.example", "fleet.example")):
            files = self.files(MW_PUBLIC_HOST=public, MW_KEYCLOAK_PORT="18443")
            login, = [job["oauth2"] for job in yaml_json(files["prometheus/config/prometheus.yml"])["scrape_configs"] if "oauth2" in job]
            with self.subTest(public=public):
                self.assertEqual((f"https://{name}:18443/realms/demo-a/protocol/openid-connect/token", {"ca_file": "/public/bootstrap-ca.pem"}),
                                 (login["token_url"], login["tls_config"]))

    def test_the_model_gateway_is_scraped_when_it_is_there(self):
        """照 ops/ai-gateway 给现网的那份模板：只留点名的指标。没开分组 ai 就没有这个任务，不然它一直是抓不到。"""
        template = json.loads((OPS / "ai-gateway/prometheus-job.template.json").read_text(encoding="utf-8"))
        template["authorization"]["credentials_file"] = "/run/secrets/litellm_metrics_token"
        template["static_configs"] = [{"targets": ["litellm:4000"], "labels": {"application": "litellm", "environment": "demo-a"}}]
        for profiles, expected in (("all", [template]), ("monitoring", [])):
            jobs = yaml_json(self.files(profiles)["prometheus/config/prometheus.yml"])["scrape_configs"]
            with self.subTest(profiles=profiles):
                self.assertEqual(expected, [job for job in jobs if job["job_name"] == "fleet-litellm"])

    def test_the_engine_is_scraped_when_it_is_there(self):
        """引擎的容器在服务目录里，带上监控时它的入口也在这个网络里。没开分组 engine 就没有这个任务。"""
        for profiles, expected in (("all", 1), ("ai,monitoring", 0)):
            jobs = [job for job in yaml_json(self.files(profiles)["prometheus/config/prometheus.yml"])["scrape_configs"]
                    if job["job_name"] == "fleet-rag-engine"]
            with self.subTest(profiles=profiles):
                self.assertEqual(expected, len(jobs))
                for job in jobs:
                    self.assertEqual(("rag-engine.demo-a.internal", "https://mw.example:8443/realms/demo-a/protocol/openid-connect/token", "demo-a"),
                                     (job["tls_config"]["server_name"], job["oauth2"]["token_url"], job["static_configs"][0]["labels"]["environment"]))

    def test_alerts_only_differ_about_the_certificates(self):
        theirs = {rule["alert"]: rule for rule in yaml_json((THERE / "alerts.yaml").read_text(encoding="utf-8"))["groups"][0]["rules"]}
        group, = yaml_json(self.files()["prometheus/config/alerts.yaml"])["groups"]
        ours = {rule["alert"]: rule for rule in group["rules"]}
        self.assertEqual(("demo-a-availability", list(theirs)), (group["name"], list(ours)))
        self.assertEqual(["MiddlewareCertificateExpiring", "MiddlewareCertificateUnmeasured"],
                         [name for name in theirs if theirs[name] != ours[name]])

    def test_every_certificate_that_is_measured_is_also_missed(self):
        """量的是这台机器上有的那几张；少量一张、没开的组件还在等读数，都会让告警说错。"""
        for profiles, expected in (("monitoring", {"openbao", "keycloak"}), ("monitoring,storage", {"openbao", "keycloak", "rustfs"})):
            files = self.files(profiles)
            named = {variable: name for name, variable in re.findall(
                r'set\(attributes\["server"\], "([a-z-]+)"\) where .* == "\$\{env:(\w+):-', files["collector/config/collector.yaml"])}
            targets = yaml_json(files["collector/config/collector.local.yaml"])["receivers"]["tls_check"]["targets"]
            rules = {rule["alert"]: rule["expr"] for rule in yaml_json(files["prometheus/config/alerts.yaml"])["groups"][0]["rules"]}
            with self.subTest(profiles=profiles):
                self.assertEqual(expected, {named[re.fullmatch(r"\$\{env:(\w+)\}", target["endpoint"]).group(1)] for target in targets})
                self.assertEqual(expected, set(re.findall(r'server="([a-z-]+)"', rules["MiddlewareCertificateUnmeasured"])))
                self.assertIn('server="openbao"', rules["OpenBaoServerCertificateExpiring"])
                expiring = re.search(r'server=~"([a-z|-]+)"', rules["MiddlewareCertificateExpiring"]).group(1).split("|")
                self.assertEqual({"keycloak", "rustfs"}, set(expiring))

    def test_grafana_only_logs_in_differently(self):
        """日志库用账号口令登录；三个数据源的编号、链接到链路的写法都不变，看板照旧能用。"""
        ours = yaml_json(self.files()["grafana/provisioning/datasources/fleet.yaml"])["datasources"]
        theirs = yaml_json((THERE / "grafana/provisioning/datasources/fleet.yaml").read_text(encoding="utf-8"))["datasources"]
        self.assertEqual(theirs[:2], ours[:2])
        logs, before = ours[2], theirs[2]
        self.assertEqual((True, "$LOG_READER", {"basicAuthPassword": "$LOG_READER_PASSWORD"}),
                         (logs.pop("basicAuth"), logs.pop("basicAuthUser"), logs.pop("secureJsonData")))
        for source in (logs, before):
            source["jsonData"].pop("index")
        del before["secureJsonData"], before["jsonData"]["httpHeaderName1"]
        self.assertEqual(before, logs)

    def test_the_dashboard_is_named_after_the_environment_and_links_to_this_jaeger(self):
        text = self.files()["grafana/dashboards/fleet.json"]
        self.assertEqual("demo-a-fleet", json.loads(text)["uid"])
        self.assertIn("http://mw.example:16686", text)

    def test_a_changed_group_choice_only_rewrites_what_depends_on_it(self):
        """后来才开对象存储：多量一张证书、多等一个读数，别的文件不动。"""
        self.files("monitoring")
        result = self.prepare(FLEET_DATA_ROOT=str(self.data), MW_PROFILES="monitoring,storage", MW_HOME_ENV="demo-a")
        self.assertEqual(["collector/config/collector.local.yaml 已更新", "prometheus/config/alerts.yaml 已更新"],
                         [line for line in result.stdout.splitlines() if line.endswith("已更新")])


class MonitoringComposeTests(unittest.TestCase):

    SERVICES = ("collector", "log-agent", "jaeger", "grafana", "prometheus", "prometheus-agent")

    @classmethod
    def setUpClass(cls):
        cls.services = yaml_json((MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8"))["services"]

    def mounts(self, service):
        """数据根下的目录怎么挂进去：{容器路径: (数据根里的相对路径, 是否只读)}。"""
        found = {}
        for volume in self.services[service].get("volumes", []):
            if isinstance(volume, str) and volume.startswith("${MW_DATA_ROOT}/"):
                source, target, *mode = volume.removeprefix("${MW_DATA_ROOT}/").split(":")
                found[target] = (source, "ro" in mode)
        return found

    def located(self, service, path):
        """容器里的这个文件在数据根的哪里；没有挂进去是 None。"""
        for target, (source, _) in self.mounts(service).items():
            if path.startswith(target + "/"):
                return source + path[len(target):]
        return None

    @staticmethod
    def template(name):
        """模板原文。以 @ 开头的值不加引号就不是合法 YAML，这一处先换成别的。"""
        return (HERE / name).read_text(encoding="utf-8").replace("@FLEET_LOG_STREAM@", "stream")

    def test_every_file_is_where_its_reader_looks(self):
        """命令行与配置里写到的文件，正好是 prepare 放好、又挂进这个容器的；一份都没有白放。"""
        reads = {service: re.findall(r"=(/[\w./-]+\.(?:ya?ml|hcl))(?=\"|$)", json.dumps(self.services[service].get("command", [])))
                 for service in self.SERVICES}
        prometheus = yaml_json(self.template("prometheus.yml"))
        reads["collector"].append(yaml_json(self.template("collector.yaml"))["extensions"]["bearertokenauth/inbound"]["filename"])
        reads["prometheus"] += [*prometheus["rule_files"], *prometheus["scrape_configs"][0]["http_headers"]["actuatorReq"]["files"],
                                *(job["authorization"]["credentials_file"] for job in prometheus["scrape_configs"] if "authorization" in job),
                                *(job["oauth2"]["client_secret_file"] for job in prometheus["scrape_configs"] if "oauth2" in job)]
        folder = self.services["grafana"]["environment"]["GF_PATHS_PROVISIONING"]
        boards = yaml_json(self.template("grafana/dashboards.yaml"))["providers"][0]["options"]["path"]
        reads["grafana"] += [*(f"{folder}/{kind}/fleet.yaml" for kind in ("datasources", "dashboards", "alerting")), boards + "/fleet.json"]
        self.assertEqual({*RENDERED, GATEWAY_TOKEN, ENGINE_SECRET},
                         {self.located(service, path) or f"{service} 里没有 {path}" for service, paths in reads.items() for path in paths})
        # 这一份不是 prepare 放的，是 init/tls/init.sh 签证书时放的公开材料。
        self.assertEqual({"public/bootstrap-ca.pem"}, {self.located("prometheus", job["oauth2"]["tls_config"]["ca_file"])
                                                      for job in prometheus["scrape_configs"] if "oauth2" in job})

    def test_containers_can_write_only_what_they_keep(self):
        for service, kept in {"collector": set(), "log-agent": {"log-agent/state"}, "jaeger": {"jaeger/data"}, "grafana": {"grafana/data"},
                              "prometheus": {"prometheus/data"}, "prometheus-agent": {"prometheus/certs"}}.items():
            with self.subTest(service=service):
                self.assertEqual(kept, {source for source, read_only in self.mounts(service).values() if not read_only})
                self.assertEqual((["ALL"], ["no-new-privileges:true"]),
                                 (self.services[service]["cap_drop"], self.services[service]["security_opt"]))
                if service != "prometheus-agent":  # 与 openbao-agent 一样，它的入口脚本要写自己的家目录
                    self.assertIs(True, self.services[service]["read_only"])

    def test_only_what_people_or_services_reach_from_outside_is_published(self):
        """Prometheus 没有登录，只给 Grafana 用；管理端口与证书的指标也只在这个网络里。"""
        self.assertEqual({"collector": "${MW_OTLP_PORT:-4318}:4318", "jaeger": "${MW_JAEGER_PORT:-16686}:16686",
                          "grafana": "${MW_GRAFANA_PORT:-3000}:3000"},
                         {service: port.partition(":-0.0.0.0}:")[2] for service in self.SERVICES
                          for port in self.services[service].get("ports", [])})

    def collectors(self):
        """两个采集器各自真正生效的配置。"""
        return {service: merged(yaml_json(self.template(name + ".yaml")), yaml_json(self.template(name + ".local.yaml")))
                for service, name in (("collector", "collector"), ("log-agent", "collector-agent"))}

    def test_a_service_without_a_shell_is_asked_from_its_neighbour(self):
        """Collector 的镜像里只有它自己一个程序。旁边的容器从同一个网络里问它，所以端点要听在所有网卡上，并且真的启用了。"""
        self.assertEqual({"collector", "log-agent"}, set(bootstrap.PROBES))
        for service, config in self.collectors().items():
            helper, command = bootstrap.PROBES[service]
            port = re.fullmatch(rf"http://{service}:(\d+)/", command[-1]).group(1)
            with self.subTest(service=service):
                self.assertEqual("0.0.0.0:" + port, config["extensions"]["health_check"]["endpoint"])
                self.assertEqual(set(config["extensions"]), set(config["service"]["extensions"]))
                self.assertNotIn("healthcheck", self.services[service])
                self.assertEqual(self.services[service]["profiles"], self.services[helper]["profiles"])
                self.assertEqual("wget", command[0])
                self.assertIn("wget", self.services[helper]["healthcheck"]["test"], "替它问的那个镜像里要有 wget")
        waiting = [name for name, service in self.services.items() if set(bootstrap.PROBES) & set(service.get("depends_on", {}))]
        self.assertEqual([], waiting, "Compose 看不出它们健康没有，等它们就永远等不到")

    def test_the_collectors_get_every_variable_they_read(self):
        """少给一个，它读成空串照样起来。"""
        for service, config in self.collectors().items():
            text = json.dumps({**config, "processors": {}})
            used = set(re.findall(r"\$\{env:(\w+)\}", text))
            given = self.services[service]["environment"]
            with self.subTest(service=service):
                self.assertTrue(used)
                self.assertEqual(set(), used - set(given))
        exporter = self.collectors()["collector"]["exporters"]["elasticsearch/runtime"]
        self.assertEqual(("", "${env:LOG_WRITER}", "${env:LOG_WRITER_PASSWORD}"), (exporter["api_key"], exporter["user"], exporter["password"]))
        init = self.services["elasticsearch-init"]["environment"]
        self.assertEqual(init["LOG_WRITER_PASSWORD"], self.services["collector"]["environment"]["LOG_WRITER_PASSWORD"])
        self.assertEqual("${MW_HOME_ENV}-log-writer", self.services["collector"]["environment"]["LOG_WRITER"])
        self.assertEqual("${MW_HOME_ENV}-log-reader", self.services["grafana"]["environment"]["LOG_READER"])

    def test_logs_written_before_the_agent_came_up_are_read_too(self):
        """现网初装跳过历史；这里的目录是空的，服务可能先写，从头读才不丢启动那一段。"""
        config = self.collectors()["log-agent"]
        self.assertEqual("beginning", config["receivers"]["filelog/runtime"]["start_at"])
        given = self.services["log-agent"]["environment"]
        mounts = self.mounts("log-agent")
        self.assertEqual((("service-logs", True), ("log-agent/state", False)), (mounts[given["FLEET_LOG_DIR"]], mounts[given["FLEET_LOG_STATE_DIR"]]))
        self.assertEqual("http://collector:4318", given["OTEL_EXPORTER_OTLP_ENDPOINT"])

    @staticmethod
    def seconds(text):
        """Collector 的时长写法（30s、5m）换成秒。"""
        return int(text[:-1]) * {"s": 1, "m": 60}[text[-1]]

    def central_collectors(self):
        """中央采集器的两份配置。现网只有共用的那一份，所以撑得过多久要写在那里，不能只写在新装的才有的 collector.local.yaml。"""
        return {"现网": yaml_json(self.template("collector.yaml")), "新装": self.collectors()["collector"]}

    def test_logs_outlive_a_short_absence_of_the_log_store(self):
        """日志库自己停五分钟以内（升级、重启它）不丢日志。按每次都等得最短来算：等待时间一半是定的，一半是随机的。"""
        for name, config in self.central_collectors().items():
            exporter, batch = config["exporters"]["elasticsearch/runtime"], config["processors"]["batch"]
            retry, longest = exporter["retry"], self.seconds(exporter["retry"]["max_interval"])
            with self.subTest(name=name):
                self.assertIs(True, retry["enabled"])
                self.assertGreaterEqual(sum(min(self.seconds(retry["initial_interval"]) * 2 ** turn, longest) / 2
                                            for turn in range(retry["max_retries"])), 300)
                self.assertGreaterEqual(exporter["sending_queue"]["queue_size"] * self.seconds(batch["timeout"]), 300)
                # 刚起来、账号的索引还没就绪时，对的凭据也会得到 401。
                self.assertEqual({401, 429, 502, 503, 504}, set(retry.get("retry_on_status", ())))
                # 它最多等主分片一分钟，再回 503。连上以后才超时的那一批不会重试，所以这边要等得比它久。
                self.assertGreater(self.seconds(exporter["timeout"]), 60)

    def test_traces_outlive_a_short_absence_of_jaeger(self):
        """Jaeger 自己停五分钟以内不丢链路：连不上、不回应都一直再试到那时候，队列装得下这段时间攒下的。"""
        for name, config in self.central_collectors().items():
            exporter, batch = config["exporters"]["otlp_http/jaeger"], config["processors"]["batch"]
            with self.subTest(name=name):
                self.assertIs(True, exporter["retry_on_failure"]["enabled"])
                self.assertGreaterEqual(self.seconds(exporter["retry_on_failure"]["max_elapsed_time"]), 300)
                self.assertGreaterEqual(exporter["sending_queue"]["queue_size"] * self.seconds(batch["timeout"]), 300)

    def test_the_log_agent_waits_instead_of_dropping(self):
        """采集器停着、不肯收的时候一直重试；队列满了就先不往下读，没读的都还在文件里。"""
        config = self.collectors()["log-agent"]
        exporter = config["exporters"]["otlp_http/central"]
        self.assertEqual((True, "0s"), (exporter["retry_on_failure"]["enabled"], exporter["retry_on_failure"]["max_elapsed_time"]))
        self.assertIs(True, exporter["sending_queue"]["block_on_overflow"])
        # 开了它，一条下游不收的坏日志会让整个文件一直卡在那里。
        self.assertNotIn("retry_on_failure", config["receivers"]["filelog/runtime"])

    # 只在启动时读一次的配置。Compose 只看编排变没变，看不出挂进去的文件换了内容。Prometheus 自己会重读，不在里面。
    READ_ONCE = {
        "collector": ("collector.yaml", "collector.local.yaml"), "log-agent": ("collector-agent.yaml", "collector-agent.local.yaml"),
        "jaeger": ("jaeger.yaml",), "prometheus-agent": ("prometheus-agent.hcl",),
        "grafana": ("grafana/datasources.yaml", "grafana/dashboards.yaml", "grafana/alerting.yaml"),
    }

    def test_a_new_version_of_a_configuration_recreates_its_container(self):
        for service, names in self.READ_ONCE.items():
            revision = hashlib.sha256(b"".join((HERE / name).read_bytes() for name in names)).hexdigest()[:16]
            with self.subTest(service=service):
                self.assertEqual(revision, self.services[service]["environment"]["FLEET_CONFIG_REVISION"],
                                 "配置改过了：把编排里的 FLEET_CONFIG_REVISION 换成新的指纹，升级后的 up 才会重建它")

    def test_what_changes_in_the_host_file_recreates_its_container(self):
        """渲染进文件、又只读一次的值，要同时出现在环境变量里。"""
        for service, variables in {"collector": {"MW_PROFILES", "MW_OTLP_TOKEN"}, "log-agent": {"MW_OTLP_TOKEN"}}.items():
            given = json.dumps(self.services[service]["environment"])
            with self.subTest(service=service):
                self.assertEqual(set(), {name for name in variables if "${" + name not in given})

    def test_prometheus_rereads_its_configuration_by_itself(self):
        command = self.services["prometheus"]["command"]
        self.assertIn("--config.auto-reload", command)
        self.assertNotIn("FLEET_CONFIG_REVISION", self.services["prometheus"]["environment"])

    def test_the_certificate_agent_fits_its_container(self):
        """配置里用到的变量、目录与凭据文件，编排与登记脚本都真的给；它写的三个文件就是 Prometheus 要读的。"""
        agent, config = self.services["prometheus-agent"], self.template("prometheus-agent.hcl")
        self.assertEqual({"MW_HOME_ENV"}, set(re.findall(r'env "(\w+)"', config)))
        self.assertLessEqual({"MW_HOME_ENV", "BAO_ADDR", "BAO_CACERT", "BAO_TLS_SERVER_NAME"}, set(agent["environment"]))
        for key in ("BAO_ADDR", "BAO_TLS_SERVER_NAME"):
            self.assertEqual(self.services["openbao-agent"]["environment"][key], agent["environment"][key])
        self.assertEqual(list(CREDENTIAL_FILES), re.findall(r'"/openbao/agent/(\w+)"', config))
        for path in [agent["environment"]["BAO_CACERT"], *re.findall(r'"(/[a-z][\w./-]+)"', config)]:
            with self.subTest(path=path):
                self.assertIsNotNone(self.located("prometheus-agent", path))
        written = set(re.findall(r'writeToFile "([^"]+)"', config))
        first = yaml_json(self.template("prometheus.yml"))["scrape_configs"][0]["tls_config"]
        self.assertEqual({first[key] for key in ("ca_file", "cert_file", "key_file")}, written)
        self.assertEqual({self.located("prometheus-agent", path) for path in written}, {self.located("prometheus", path) for path in written})
        for path in written:
            self.assertIn(path, " ".join(agent["healthcheck"]["test"]))

    def test_the_certificate_agent_asks_for_the_identity_it_was_enrolled_for(self):
        """策略 prometheus-issue 只许从 pki/issue/prometheus 签；登录不上、签不了都要退出，status 才看得出来。"""
        config = self.template("prometheus-agent.hcl")
        for part in ('pkiCert "pki/issue/prometheus"', '"common_name=prometheus.%s.internal"', '"uri_sans=spiffe://%s/prometheus"'):
            self.assertIn(part, config)
        for name in ("exit_on_err", "exit_on_retry_failure"):
            self.assertRegex(config, rf"(?m)^\s*{name}\s*=\s*true$")
        self.assertEqual({"service_healthy"}, {rule["condition"] for name, rule in self.services["prometheus"]["depends_on"].items()
                                               if name == "prometheus-agent"})

    def test_prometheus_reads_the_key_through_its_main_group(self):
        """私钥是 0640、归代理的组。有些 NAS 上附加组对绑进来的目录不管用，所以是主组。"""
        self.assertEqual("65534:1000", self.services["prometheus"]["user"])
        self.assertIn('"/etc/prometheus/certs/key.pem" "" "" "0640"', self.template("prometheus-agent.hcl"))

    def test_grafana_never_starts_with_the_password_everyone_knows(self):
        """不给它，admin 的口令就是 admin。"""
        self.assertEqual("${MW_GRAFANA_PASSWORD:-}", self.services["grafana"]["environment"]["GF_SECURITY_ADMIN_PASSWORD"])

    def test_grafana_needs_nothing_from_the_internet(self):
        given = self.services["grafana"]["environment"]
        self.assertEqual({"true"}, {given[key] for key in ("GF_PLUGINS_PREINSTALL_DISABLED",)})
        self.assertEqual({"false"}, {given.get(key) for key in (
            "GF_AUTH_ANONYMOUS_ENABLED", "GF_USERS_ALLOW_SIGN_UP", "GF_ANALYTICS_REPORTING_ENABLED",
            "GF_ANALYTICS_CHECK_FOR_UPDATES", "GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES")})
        used = set(re.findall(r"(?<!\$)\$([A-Z][A-Z0-9_]*)", self.template("grafana/datasources.yaml")))
        self.assertEqual({"GITHUB_ES_URL", "LOG_READER", "LOG_READER_PASSWORD"}, used)
        self.assertLessEqual(used, set(given))


class CheckScriptTests(InitScriptTests):
    """observability/check.sh：替身是一套只认脚本用到的那些接口的采集器、日志库、Jaeger、Grafana 与 Prometheus。"""

    SECRETS = {"ELASTIC_PASSWORD": "elastic-password", "LOG_READER_PASSWORD": "reader-password", "OTLP_TOKEN": "otlp-token",
               "GRAFANA_PASSWORD": "grafana-password"}
    METRICS = {'up{job="collector"}': "1", "count(tlscheck_time_left_seconds)": "3", 'up{job="fleet-litellm"}': "1",
               'up{job="fleet-rag-engine"}': "1", 'sum(up{job=~"fleet-.+",job!~"fleet-(litellm|rag-engine)"})': "2"}

    def setUp(self):
        super().setUp()
        self.work = self.root / "work"
        self.work.mkdir()
        self.stand_in("curl", r"""
            import re
            from urllib.parse import parse_qs, urlsplit
            values, index = {}, 1
            while index < len(sys.argv) - 1:
                if sys.argv[index] in ("-sS", "-G"):
                    index += 1
                else:
                    values[sys.argv[index]] = sys.argv[index + 1]
                    index += 2
            target = urlsplit(sys.argv[-1])
            login = Path(values["-K"]).read_text()

            def reply(code, document=None):
                Path(values["-o"]).write_text(json.dumps(document or {}))
                save()
                sys.stdout.write(str(code))
                sys.exit(0)

            def signed_in(user, password):
                return login == 'user = "%s:%s"\n' % (user, password)

            if target.hostname in state["missing"]:
                sys.stdout.write("000")
                sys.exit(6)
            if target.hostname == "collector":
                wrong = login != 'header = "Authorization: Bearer %s"\n' % state["token"]
                if {"wrong": wrong, "blank": not login, "none": False}[state["refuses"]]:
                    reply(401)
                body = json.loads(Path(values["--data-binary"][1:]).read_text())
                kind = target.path.rpartition("/")[2]
                for resource in body[{"logs": "resourceLogs", "traces": "resourceSpans"}[kind]]:
                    for scope in resource[{"logs": "scopeLogs", "traces": "scopeSpans"}[kind]]:
                        for item in scope[{"logs": "logRecords", "traces": "spans"}[kind]]:
                            kept = {field["key"]: field["value"]["stringValue"] for field in item["attributes"]
                                    if field["key"] in ("event", "trace_id", "http.request.method") or state["leaks"] == kind}
                            if state["loses"] != kind:
                                state[kind].append(dict(kept, trace=item.get("traceId", "")))
                reply(200, {"partialSuccess": {}})
            if target.hostname == "elasticsearch":
                if "--data-binary" in values and target.path == "/demo_a_runtime_log/_search" and signed_in("demo-a-log-reader", "reader-password"):
                    asked = json.loads(Path(values["--data-binary"][1:]).read_text())
                    state["asked"] = {key: value for item in asked["query"]["bool"]["filter"] for kind in item.values() for key, value in kind.items()}
                    reply(state["counts"], {"hits": {"hits": []}, "aggregations": {"services": {"value": state["writing"]}}})
                wanted = parse_qs(target.query).get("q", [":"])[0].partition(":")[2].strip('"')
                hits = [item for item in state["logs"] if item["event"] == wanted]
                if target.path == "/demo_a_runtime_log/_search" and signed_in("demo-a-log-reader", "reader-password"):
                    reply(200, {"hits": {"total": {"value": len(hits)}, "hits": [{"_source": item} for item in hits]}})
                if target.path == "/demo_a_runtime_log/_delete_by_query" and signed_in("elastic", "elastic-password"):
                    if not state["deletes"]:
                        reply(503)
                    state["logs"] = [item for item in state["logs"] if item not in hits]
                    reply(200, {"deleted": len(hits)})
                reply(403)
            if target.hostname == "jaeger":
                spans = [item for item in state["traces"] if target.path == "/api/v3/traces/" + item["trace"]]
                reply(200, {"result": {"resourceSpans": [{"name": "fleet-check"}, *spans]}}) if spans else reply(404)
            if target.hostname == "grafana":
                if not signed_in("admin", state["grafana"]):
                    reply(401)
                uid = re.fullmatch("/api/datasources/uid/([a-z-]+)/health", target.path).group(1)
                reply(state["answers"], {"status": "ERROR"}) if uid == state["broken"] else reply(200, {"message": "ok", "status": "OK"})
            if target.hostname == "prometheus" and target.path == "/api/v1/query":
                value = state["metrics"].get(values["--data-urlencode"].partition("=")[2])
                result = [{"metric": {}, "value": [1798636800.123, value]}] if value is not None else []
                reply(200, {"status": "success", "data": {"resultType": "vector", "result": result}})
            reply(405)
            """)
        self.healthy = {"token": self.SECRETS["OTLP_TOKEN"], "refuses": "wrong", "leaks": "", "loses": "", "logs": [], "traces": [],
                        "deletes": True, "grafana": self.SECRETS["GRAFANA_PASSWORD"], "broken": "", "answers": 400, "missing": [],
                        "metrics": self.METRICS, "writing": 2, "counts": 200}

    def check(self, profiles="all", **state):
        self.state = {**json.loads(json.dumps(self.healthy)), **state}
        self.forget_calls()
        result = self.run_script("observability/check.sh", {**self.SECRETS, "MW_HOME_ENV": "demo-a", "MW_PROFILES": profiles,
                                                            "FLEET_WORK_DIR": str(self.work), "FLEET_ATTEMPTS": "2"})
        self.assert_hidden(self.SECRETS.values(), result)
        return result

    def test_a_log_and_a_trace_are_found_again_and_the_log_is_removed(self):
        result = self.check()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], self.state["logs"])
        self.assertEqual(1, len(self.state["traces"]))
        last = result.stdout.splitlines()[-1]
        self.assertIn("9 个服务里抓得到指标的有 2 个", last)
        self.assertIn("3 张证书", last)

    def test_only_what_this_machine_has_is_asked_for(self):
        """没开对象存储就少一张证书；没开模型网关、没开引擎就不提它们的指标。"""
        metrics = {**self.METRICS, "count(tlscheck_time_left_seconds)": "2"}
        del metrics['up{job="fleet-litellm"}'], metrics['up{job="fleet-rag-engine"}']
        result = self.check("monitoring", metrics=metrics)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("引擎", result.stdout)
        self.assertNotEqual(0, self.check("monitoring,storage", metrics=metrics).returncode)

    def test_no_service_running_yet_is_not_a_failure(self):
        """中间件先装好，服务后起。"""
        for value in ("0", None):
            metrics = {**self.METRICS, 'sum(up{job=~"fleet-.+",job!~"fleet-(litellm|rag-engine)"})': value}
            result = self.check(metrics=metrics)
            with self.subTest(value=value):
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("抓得到指标的有 0 个", result.stdout)

    def test_the_engine_is_reported_and_may_come_later(self):
        """它和 9 个服务一样在服务目录里，可以晚起；但不算在那 9 个里。"""
        for value, expected in (("1", "RAG 引擎的指标抓得到"), ("0", "RAG 引擎的指标还抓不到"), (None, "RAG 引擎的指标还抓不到")):
            result = self.check(metrics={**self.METRICS, 'up{job="fleet-rag-engine"}': value})
            with self.subTest(value=value):
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn(expected, result.stdout.splitlines()[-1])
                self.assertIn("9 个服务里抓得到指标的有 2 个", result.stdout.splitlines()[-1])

    def test_services_whose_logs_do_not_arrive_are_hinted_at(self):
        """上面那条探针直接报给采集器，不经过“服务写文件、log-agent 去读”那一段。换了数据根、FLEET_LOG_DIR 没跟着改，只有这里看得
        出来。一小时里没写过日志的服务也是这样，所以只提醒，不算没通过。"""
        for writing in (3, 2, 1, 0):
            result = self.check(writing=writing)
            with self.subTest(writing=writing):
                self.assertEqual(0, result.returncode, result.stderr)
                last = result.stdout.splitlines()[-1]
                self.assertIn(f"9 个服务里抓得到指标的有 2 个，最近一小时有日志进库的有 {writing} 个", last)
                self.assertEqual(writing < 2, "FLEET_LOG_DIR" in last)
        self.assertEqual({"gte": "now-1h"}, self.state["asked"]["@timestamp"])
        self.assertEqual(sorted(FLEET_SERVICES), sorted(self.state["asked"]["Resource.service.name"]))

    def test_each_broken_piece_is_named(self):
        for change, reason in (
                ({"refuses": "none"}, "没有带令牌"),
                ({"refuses": "blank"}, "令牌不对"),  # 只看带没带，不看对不对
                ({"token": "another-token"}, "采集器没有收下"),
                ({"loses": "logs"}, "日志库里查不到"),
                ({"leaks": "logs"}, "不在名单里的字段"),
                ({"loses": "traces"}, "Jaeger 里查不到"),
                ({"leaks": "traces"}, "不在名单里的字段"),
                ({"missing": ["prometheus"]}, "README.identity.md"),
                ({"metrics": {**self.METRICS, 'up{job="collector"}': "0"}}, "抓不到采集器"),
                ({"metrics": {**self.METRICS, "count(tlscheck_time_left_seconds)": "2"}}, "3 张证书"),
                ({"metrics": {**self.METRICS, 'up{job="fleet-litellm"}': "0"}}, "模型网关"),
                ({"grafana": "changed-in-the-browser"}, "MW_GRAFANA_PASSWORD"),
                ({"broken": "fleet-prometheus"}, "fleet-prometheus"), ({"broken": "fleet-jaeger"}, "fleet-jaeger"),
                ({"broken": "fleet-elasticsearch"}, "fleet-elasticsearch"),
                ({"broken": "fleet-jaeger", "answers": 200}, "fleet-jaeger 不正常"),
                ({"counts": 403}, "数不出"),
                ({"deletes": False}, "删")):
            result = self.check(**change)
            with self.subTest(reason=reason, change=change):
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn(reason, result.stderr.splitlines()[-1])
                if change != {"deletes": False}:
                    self.assertEqual([], self.state["logs"], "探针没有删掉")

    def test_a_failure_only_gives_the_status(self):
        """响应体可能带着口令。"""
        result = self.check(broken="fleet-jaeger")
        self.assertIn("400", result.stderr)
        self.assertNotIn("ERROR", result.stderr)


if __name__ == "__main__":
    unittest.main()
