#!/usr/bin/env python3
"""中间件从零演练的核对：只对真实起来的中间件跑，由 .github/workflows/middleware-rehearsal.yml 调用。

文件名不以 test 开头，`python3 -m unittest discover -s ops/tests` 不会收它；这里的判断逻辑由 test_rehearsal_checks.py
用假的 Docker 输出和本地 HTTP 服务验证。八个子命令都认 ops/scripts/fresh_environment.py 的工作目录，用谁装的就用谁跑：

  snapshot  记下第一遍之后的样子：常驻容器、一次性任务、产出文件的摘要、Nacos 每份配置的修改时刻
  compare   第二遍之后再记一次并比对，有变化就列出名字
  verify    应用账号逐份读回两个分组；写 FLEET_SECURITY 必须被拒（带两个正向对照）；不带令牌读不到
  renewal   把 OpenBao 的证书代理临时换成签几分钟证书的，看对外的证书自己换两次、OpenBao 没有重启，再换回来
  break-agent  把证书代理的凭据弄坏，看它反复重启、bootstrap.py status 报得出来；修复由调用方接着做
  observe   带着一个定好的链路号请求一次真起来的服务，再到 Jaeger、日志库与 Prometheus 里各找一遍
  outage    停掉日志库与 Jaeger 一会儿，这时重启一次服务，再起回来，看停着的时候的日志与链路有没有一条不少地补进去
  collect   失败时收集状态与各容器日志的末尾，先遮掉全部私有值再落盘

输出只有名字、状态与路径，不输出任何配置值。退出码：0 全部通过，1 有一项不过，2 命令行写错。
遮值与收集这一段 kellen-workspace 的端到端冒烟也用（它把 utils 检出在旁边直接导入），规则只有这一份。
"""
import argparse
import base64
import contextlib
import gzip
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
import bootstrap
from nacos_groups import DEFAULT_GROUP, FLEET_SECURITY, GROUPS
from start_service import private_environment

LOGIN = "/nacos/v3/auth/user/login"
CLIENT_CONFIG = "/nacos/v3/client/cs/config"
ADMIN_CONFIG = "/nacos/v3/admin/cs/config"
# broker 登记成功、授权拒绝这类日志只进容器里的文件，不进标准输出。
FILE_LOGS = {"rocketmq-broker": "/home/rocketmq/logs/rocketmqlogs/broker.log"}


class CheckFailed(RuntimeError):
    """有一项不过。说明里只有名字、状态与路径，不带任何值。"""


class Layout:
    """fresh_environment.py 的工作目录：参数文件、渲染结果、服务环境、数据根各在哪里。"""

    def __init__(self, work, environment):
        self.work = Path(work).resolve()
        self.environment = environment
        self.middleware = self.work / "middleware"
        self.parameters = self.middleware / ".env"
        self.environment_file = self.work / "env" / (environment + ".env")
        self.rendered = self.work / "rendered" / environment
        self.service_env = self.work / "service-env"
        self.public = self.work / "data" / "public"
        self.operator = self.work / "data" / "openbao" / "operator"
        self.identity = self.work / "identity"
        self.agents = self.work / "data" / "agents"


def compose_parameters(text):
    """中间件参数文件（Compose 的 .env）：键=值，值可带成对引号，未加引号时空白后的 # 是注释；不展开变量。"""
    values = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        else:
            value = re.split(r"\s#", value, maxsplit=1)[0].rstrip()
        values[key.strip()] = value
    return values


def required(values, key):
    if not values.get(key):
        raise CheckFailed("参数文件里缺少 " + key)
    return values[key]


# ---------- Docker ----------

class Docker:
    """按参数文件里的 MW_DOCKER 调 Docker。"""

    def __init__(self, command="docker"):
        self.command = shlex.split(command)

    def __call__(self, *arguments, merge=False):
        result = subprocess.run([*self.command, *arguments], stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT if merge else subprocess.PIPE,
                                text=True, encoding="utf-8", errors="replace")
        if result.returncode:
            # merge 用来取容器日志，内容可能有私有值，不进报错。
            detail = "" if merge else "：" + (result.stderr.strip().splitlines() or [""])[-1]
            raise CheckFailed(f"docker {arguments[0]} 失败（退出码 {result.returncode}）{detail}")
        return result.stdout


def container_state(inspected):
    """只取判断与排查要用的几项；inspect 里的环境变量与启动命令含私有值，不取。"""
    state = inspected["State"]
    health = state.get("Health") or {}
    return {
        "service": inspected["Config"]["Labels"]["com.docker.compose.service"],
        "id": inspected["Id"],
        "resident": inspected["HostConfig"]["RestartPolicy"]["Name"] not in ("", "no"),
        "status": state["Status"],
        "health": health.get("Status", ""),
        "healthOutput": (health.get("Log") or [{}])[-1].get("Output", ""),
        "exitCode": state["ExitCode"],
        "startedAt": state["StartedAt"],
        "restarts": inspected.get("RestartCount", 0),
        "oomKilled": state.get("OOMKilled", False),
    }


def container_states(docker, project):
    listed = docker("ps", "--all", "--quiet", "--no-trunc",
                    "--filter", "label=com.docker.compose.project=" + project,
                    "--filter", "label=com.docker.compose.oneoff=False").split()
    if not listed:
        raise CheckFailed(f"没有找到 Compose 项目 {project} 的容器")
    states = [container_state(item) for item in json.loads(docker("inspect", *listed))]
    return sorted(states, key=lambda state: state["service"])


def one_container(docker, project, service):
    state, = [state for state in container_states(docker, project) if state["service"] == service]
    return state


def container_snapshot(states):
    """常驻容器记 ID 与启动时刻，重建或重启都会变；一次性任务每次 up 都会再跑一遍，只看它是不是以 0 退出。"""
    snapshot = {}
    for state in states:
        if state["resident"]:
            snapshot[state["service"]] = {key: state[key] for key in ("id", "startedAt", "status")}
        else:
            snapshot[state["service"]] = {key: state[key] for key in ("exitCode", "status")}
    return snapshot


# ---------- Nacos ----------

class Nacos:
    """用到的几个 v3 接口。响应体不进报错：登录响应里有令牌，配置正文里有口令。"""

    def __init__(self, server, namespace):
        self.base = server if "://" in server else "http://" + server
        self.namespace = namespace
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def call(self, method, path, parameters, token=None):
        """返回 (HTTP 状态, 响应 JSON 对象)；响应不是 JSON 对象时给空对象。"""
        encoded = urllib.parse.urlencode(parameters)
        in_query = method in ("GET", "DELETE")
        request = urllib.request.Request(self.base + path + ("?" + encoded if in_query else ""),
                                         data=None if in_query else encoded.encode(), method=method)
        if token:
            request.add_header("Authorization", "Bearer " + token)
        try:
            with self.opener.open(request, timeout=15) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read()
        except (OSError, http.client.HTTPException) as error:
            raise CheckFailed(f"连不上 Nacos（{type(error).__name__}）") from None
        try:
            payload = json.loads(body)
        except ValueError:
            payload = None
        return status, payload if isinstance(payload, dict) else {}

    def _located(self, group, data_id, **more):
        return {"namespaceId": self.namespace, "groupName": group, "dataId": data_id, **more}

    def login(self, username, password):
        status, payload = self.call("POST", LOGIN, {"username": username, "password": password})
        token = payload.get("accessToken")
        if status != 200 or not token:
            raise CheckFailed(f"{username} 登录 Nacos 失败（HTTP {status}）")
        return token

    def read(self, group, data_id, token=None):
        """走服务用的客户端接口读一份，返回 (HTTP 状态, 正文)；没读到时正文是 None。"""
        status, payload = self.call("GET", CLIENT_CONFIG, self._located(group, data_id), token)
        data = payload.get("data")
        found = status == 200 and payload.get("code") == 0 and isinstance(data, dict)
        return status, data.get("content") if found else None

    def version(self, group, data_id, token):
        """管理接口给出的内容摘要与修改时刻；没有这份配置返回 None。"""
        status, payload = self.call("GET", ADMIN_CONFIG, self._located(group, data_id), token)
        data = payload.get("data")
        if status != 200 or payload.get("code") != 0 or not isinstance(data, dict):
            return None
        if not data.get("md5") or not data.get("modifyTime"):
            raise CheckFailed("Nacos 管理接口没有给出 md5 与 modifyTime，比不出有没有重写过")
        return {"md5": data["md5"], "modifyTime": str(data["modifyTime"])}

    def publish(self, group, data_id, content, token):
        """返回 (HTTP 状态, 是否写成)。"""
        status, payload = self.call("POST", ADMIN_CONFIG,
                                    self._located(group, data_id, content=content, type="yaml"), token)
        return status, status == 200 and payload.get("code") == 0 and payload.get("data") is True

    def delete(self, group, data_id, token):
        self.call("DELETE", ADMIN_CONFIG, self._located(group, data_id), token)


def connect(layout):
    values = private_environment(layout.environment_file)
    return Nacos(required(values, "GITHUB_NACOS_SERVER_ADDR"), layout.environment), values


def login_as(nacos, values, prefix):
    return nacos.login(required(values, prefix + "_USERNAME"), required(values, prefix + "_PASSWORD"))


# ---------- snapshot / compare ----------

def file_digests(layout):
    """产出文件的摘要，键是相对工作目录的路径。缺一类就报错：少比一类，“无变更”就不算数。"""
    digests = {}
    sources = [layout.parameters, layout.environment_file, layout.rendered, layout.service_env, layout.public]
    if os.geteuid() == 0:  # 用 root 装的才登记身份
        sources += [layout.identity, layout.agents]
    for source in sources:
        files = [source] if source.is_file() else sorted(path for path in source.rglob("*") if path.is_file())
        if not files:
            raise CheckFailed("没有找到这类产出：" + str(source.relative_to(layout.work)))
        for path in files:
            digests[str(path.relative_to(layout.work))] = hashlib.sha256(path.read_bytes()).hexdigest()
    return digests


def nacos_versions(nacos, token, layout):
    """每份已发布配置的摘要与修改时刻。第二遍只要重写过，哪怕内容一样，修改时刻也会变。"""
    versions = {}
    for group in GROUPS:
        for path in sorted((layout.rendered / group).iterdir()):
            version = nacos.version(group, path.name, token)
            if version is None:
                raise CheckFailed(f"Nacos 里没有 {group}/{path.name}")
            versions[f"{group}/{path.name}"] = version
    return versions


def take_snapshot(layout, docker, project):
    nacos, values = connect(layout)
    return {"容器": container_snapshot(container_states(docker, project)),
            "文件": file_digests(layout),
            "Nacos": nacos_versions(nacos, login_as(nacos, values, "GITHUB_NACOS_ADMIN"), layout)}


def changes(before, after):
    """两次快照之间变了的条目，只写名字与变了的字段，不写值。"""
    result = []
    for section in sorted(set(before) | set(after)):
        old, new = before.get(section, {}), after.get(section, {})
        for name in sorted(set(old) | set(new)):
            if name not in new:
                result.append(f"{section} {name}：没有了")
            elif name not in old:
                result.append(f"{section} {name}：新出现")
            elif old[name] != new[name]:
                fields = (sorted(key for key in set(old[name]) | set(new[name]) if old[name].get(key) != new[name].get(key))
                          if isinstance(old[name], dict) and isinstance(new[name], dict) else ["内容"])
                result.append(f"{section} {name}：变了（{'、'.join(fields)}）")
    return result


# ---------- verify ----------

def verify_readback(nacos, token, layout, templates=OPS / "nacos"):
    """两个分组逐份读回：文件名集合等于仓库里的模板，正文与渲染结果逐字节一致。返回份数。"""
    count = 0
    for group in GROUPS:
        expected = {path.name for path in (templates / group).iterdir()}
        rendered = {path.name: path.read_bytes().decode("utf-8") for path in (layout.rendered / group).iterdir()}
        if set(rendered) != expected:
            raise CheckFailed(f"{group} 的渲染结果与仓库模板不是同一组：" + "、".join(sorted(set(rendered) ^ expected)))
        wrong = [name for name in sorted(rendered) if nacos.read(group, name, token)[1] != rendered[name]]
        if wrong:
            raise CheckFailed(f"{group} 读回与渲染结果不一致：" + "、".join(wrong))
        count += len(rendered)
    return count


def verify_anonymous_read_is_rejected(nacos, layout):
    name = sorted(path.name for path in (layout.rendered / DEFAULT_GROUP).iterdir())[0]
    status, content = nacos.read(DEFAULT_GROUP, name)
    if content is not None or status not in (401, 403):
        raise CheckFailed(f"不带令牌读配置应该被拒，实际 HTTP {status}")


def verify_policy_group_is_read_only(nacos, app, admin):
    """应用账号写 FLEET_SECURITY 必须被拒。

    只看到 403 说明不了问题（接口、参数写错也可能是 403），所以带两个对照：同一个请求管理员写得进去；
    应用账号用同一个接口写得进自己的 DEFAULT_GROUP。写进去的探针最后由管理员删掉并确认没有残留。"""
    probe = f"fleet-rehearsal-{secrets.token_hex(6)}.yaml"
    content = "# 演练写入的探针，随即删除。\n"
    try:
        status, written = nacos.publish(FLEET_SECURITY, probe, content, app)
        if written:
            raise CheckFailed("应用账号写进了 FLEET_SECURITY 分组")
        if status != 403:
            raise CheckFailed(f"应用账号写 FLEET_SECURITY 应回 403，实际 HTTP {status}")
        if nacos.version(FLEET_SECURITY, probe, admin) is not None:
            raise CheckFailed("应用账号写 FLEET_SECURITY 回了 403，内容却写进去了")
        status, written = nacos.publish(FLEET_SECURITY, probe, content, admin)
        if not written or nacos.version(FLEET_SECURITY, probe, admin) is None:
            raise CheckFailed(f"同一个请求管理员也写不进或读不到 FLEET_SECURITY（HTTP {status}）：上面的 403 不能当证据")
        status, written = nacos.publish(DEFAULT_GROUP, probe, content, app)
        if not written:
            raise CheckFailed(f"应用账号写不进自己的 DEFAULT_GROUP（HTTP {status}）：上面的 403 不能当证据，先核对授权条目")
    finally:
        for group in GROUPS:
            nacos.delete(group, probe, admin)
    left = [group for group in GROUPS if nacos.version(group, probe, admin) is not None]
    if left:
        raise CheckFailed("探针没删干净：" + "、".join(left))


# ---------- renewal ----------

TEMPORARY_AGENT = "fleet-rehearsal-openbao-agent"
POLL_SECONDS = 5


def served_certificate(host, port):
    """OpenBao 现在对外用的那张证书的摘要。只看它换没换，不核对是谁签的。"""
    return hashlib.sha256(ssl.get_server_certificate((host, int(port)), timeout=10).encode()).hexdigest()


def wait_until_replaced(read, before, seconds, complaint):
    """等对外的证书换成另一张，返回新的摘要。重读证书的一瞬间连不上不算。"""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        time.sleep(POLL_SECONDS)
        with contextlib.suppress(OSError):
            after = read()
            if after != before:
                return after
    raise CheckFailed(complaint)


def watch_renewal(compose, docker, cache, read, openbao, lifetime=180):
    """常驻的代理隔二十几天才换一次证书，等不了：停掉它，用同一份配置起一个只签几分钟证书的。

    第一次换是它刚起来时签的，第二次是到期之前自己续的。代理留下的缓存每次都删掉，下一个起来才会当场去签。
    openbao 给出 OpenBao 是哪一次启动：重启也会换上新证书，前后要是同一次，才说明是重读的。"""
    before, started = read(), openbao()
    compose("stop", "openbao-agent")
    try:
        cache.unlink()
        compose("run", "--detach", "--no-deps", "--name", TEMPORARY_AGENT, "--env", f"LISTENER_TTL={lifetime}s", "openbao-agent")
        first = wait_until_replaced(read, before, 120, "临时的证书代理起来 120 秒，OpenBao 对外的证书没有换")
        before = wait_until_replaced(read, first, lifetime + 60, f"{lifetime} 秒的证书到期之前没有续签")
    finally:
        docker("rm", "--force", TEMPORARY_AGENT)
        cache.unlink(missing_ok=True)
        compose("start", "openbao-agent")
    wait_until_replaced(read, before, 120, "常驻的证书代理起来 120 秒，OpenBao 对外的证书没有换")
    if openbao() != started:
        raise CheckFailed("换证书的时候 OpenBao 重启过：它该重读证书，不该重启")


def renewal(layout, docker, project):
    server = bootstrap.load_server(layout.middleware)
    middleware = bootstrap.Docker(layout.middleware, server)

    def compose(*arguments):
        middleware.must(middleware.compose + list(arguments), f"docker compose {arguments[0]} ")
    watch_renewal(compose, docker, Path(server["MW_DATA_ROOT"]) / "openbao" / "tls" / "agent-cache.pem",
                  lambda: served_certificate(server["MW_ADVERTISE_HOST"], server.get("MW_OPENBAO_PORT") or "8200"),
                  lambda: [one_container(docker, project, "openbao")[key] for key in ("id", "startedAt", "restarts")])


# ---------- break-agent ----------

# OpenBao 缺省连着登录失败 5 次就锁定一个身份。代理每起来一次登录一次，失败得比这多，之后重新登记成功才证明没有被锁住。
FAILED_LOGINS = 6


def break_agent(layout, docker, project, status, seconds=300):
    """把 OpenBao 证书代理的凭据换成没用的：它要退出、被 Docker 反复拉起，bootstrap.py status 也要报得出来。"""
    (layout.agents / "openbao" / "secret_id").write_text(str(uuid.uuid4()), encoding="utf-8")  # 原地改写，属主与权限不变
    docker("restart", one_container(docker, project, "openbao-agent")["id"])
    first, deadline = one_container(docker, project, "openbao-agent")["restarts"], time.monotonic() + seconds
    while one_container(docker, project, "openbao-agent")["restarts"] - first < FAILED_LOGINS:
        if time.monotonic() >= deadline:
            raise CheckFailed(f"证书代理的凭据失效了，{seconds} 秒里却没有反复重启：看不出来它没在续签")
        time.sleep(POLL_SECONDS)
    if status() == 0:
        raise CheckFailed("证书代理一直在重启，bootstrap.py status 却说正常")


def middleware_status(layout):
    """bootstrap.py status 的退出码，0 是正常。"""
    return subprocess.run([sys.executable, str(layout.middleware / "bootstrap.py"), "status"], cwd=layout.middleware).returncode


# ---------- observe ----------

SERVICES_PROJECT = "fleet-services"
DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def read_json(address, login=None):
    """读不到、读到的不是 JSON 都给空对象：刚报上去的要过一会儿才查得到。"""
    request = urllib.request.Request(address)
    if login:
        request.add_header("Authorization", "Basic " + base64.b64encode(":".join(login).encode()).decode())
    try:
        with DIRECT.open(request, timeout=15) as response:
            return json.loads(response.read())
    except (OSError, http.client.HTTPException, ValueError):
        return {}


def wait_for(found, seconds, complaint):
    """等到 found() 给出真值。complaint 是没等到时说什么；要到那时才问得出来的，给一个函数。"""
    deadline = time.monotonic() + seconds
    while not found():
        if time.monotonic() >= deadline:
            raise CheckFailed(f"等了 {seconds} 秒，" + (complaint() if callable(complaint) else complaint))
        time.sleep(POLL_SECONDS)


def traced_services(layout, parameters, trace):
    """这个链路号，Jaeger 里由这个环境的哪些服务报过。"""
    found = read_json(f"http://{required(parameters, 'MW_ADVERTISE_HOST')}:{required(parameters, 'MW_JAEGER_PORT')}/api/v3/traces/{trace}")
    reported = [{item["key"]: item["value"].get("stringValue") for item in spans["resource"]["attributes"]}
                for spans in found.get("result", {}).get("resourceSpans", [])]
    return {item.get("service.name") for item in reported if item.get("deployment.environment.name") == layout.environment}


def count_logs(layout, parameters, query):
    """日志库里对得上的有几条；还查不了的时候是 0。"""
    login = layout.environment + "-log-reader", required(parameters, "MW_ELASTICSEARCH_READER_PASSWORD")
    stream = layout.environment.replace("-", "_") + "_runtime_log"
    found = read_json(f"http://{required(parameters, 'MW_ADVERTISE_HOST')}:{required(parameters, 'MW_ELASTICSEARCH_PORT')}/{stream}"
                      "/_search?size=0&q=" + urllib.parse.quote(query), login)
    return found.get("hits", {}).get("total", {}).get("value", 0)


# 在服务自己的容器里带着链路号请求它一次，打印状态码。引擎的镜像里没有 curl，用它的 Python。
ENGINE_REQUEST = """import sys, urllib.request
request = urllib.request.Request("http://127.0.0.1:8091/health", headers={"traceparent": sys.argv[1]})
print(urllib.request.urlopen(request, timeout=10).status)"""
REQUESTS = {
    "user": lambda parent: ("curl", "-ksS", "-m", "10", "-o", "/dev/null", "-w", "%{http_code}", "-H", "traceparent: " + parent,
                            "https://localhost:7500/actuator/health/readiness"),
    "rag-engine": lambda parent: ("python", "-c", ENGINE_REQUEST, parent),
}


def traced_request(docker, service):
    """带着一个定好的链路号请求服务一次，返回链路号。"""
    trace = secrets.token_hex(16)
    status = docker("exec", one_container(docker, SERVICES_PROJECT, service)["id"],
                    *REQUESTS[service](f"00-{trace}-{secrets.token_hex(8)}-01")).strip()
    if status != "200":
        raise CheckFailed(f"{service} 的就绪端点没有回 200（HTTP {status}）")
    return trace


def observe(layout, docker, project, parameters, service, seconds=180):
    """服务叠了 compose.monitoring.yaml 起来以后，带着定好的链路号请求它一次，再到三个地方各找一遍。"""
    trace = traced_request(docker, service)
    wanted = " AND ".join((f'Resource.service.name:"{service}"', f'Resource.deployment.environment.name:"{layout.environment}"',
                           "_exists_:Resource.service.version", 'NOT Resource.service.version:"unknown"'))
    prometheus = one_container(docker, project, "prometheus")["id"]  # 它不发布端口，在它自己的容器里问

    def asked(path):
        return json.loads(docker("exec", prometheus, "wget", "-q", "-T", "5", "-O", "-", "http://127.0.0.1:9090/api/v1/" + path))["data"]

    def scraped():
        return asked("query?query=" + urllib.parse.quote(f'up{{job="fleet-{service}"}} == 1'))["result"]

    def unscraped():
        """为什么抓不到，它不写进日志，只在目标列表里说。"""
        said = [target["lastError"] or target["health"] for target in asked(f"targets?state=active&scrapePool=fleet-{service}")["activeTargets"]]
        return f"Prometheus 抓不到 {service} 的指标：" + Redactor(private_only(parameters)).clean("；".join(said) or "它没有这个目标")

    for found, complaint in ((lambda: service in traced_services(layout, parameters, trace),
                              f"{service} 的那一次请求，Jaeger 里查不到，或者写的不是这个服务、这个环境"),
                             (lambda: count_logs(layout, parameters, wanted), f"日志库里没有 {service} 的日志，或者没有写明环境与版本"),
                             (scraped, unscraped)):
        wait_for(found, seconds, complaint)


# ---------- outage ----------

def logged_between(directory, service, first, last):
    """服务自己写的 JSON 日志里，时刻落在 [first, last) 的有几行；这中间换过日志文件的，旧的那份也算上。"""
    count = 0
    for path in directory.glob(service + ".json*"):
        with (gzip.open if path.suffix == ".gz" else open)(path, "rt", encoding="utf-8") as lines:
            for line in lines:
                with contextlib.suppress(ValueError, KeyError, TypeError):  # 正在写的那一行可能只有半截
                    count += first <= bootstrap._timestamp(json.loads(line)["@timestamp"]) < last
    return count


def outage(layout, docker, project, parameters, service="user", away=30, seconds=300):
    """日志库与 Jaeger 停一会儿，服务照常写日志、报链路：这时写的、报的，它们回来以后要一条不少。中间把服务重启一次，好让它一定有日志可写。
    返回写了几条日志。

    Jaeger 也要真的停掉，不能用 docker pause：定住时送过去的请求留在连接的缓冲里，放开以后它照样收得进去，采集器早就放弃了也看不出来。"""
    stores = {name: one_container(docker, project, name)["id"] for name in ("elasticsearch", "jaeger")}

    def healthy(owner, name):
        return lambda: one_container(docker, owner, name)["health"] == "healthy"

    try:
        docker("stop", *stores.values())
        trace = traced_request(docker, service)
        time.sleep(2 * POLL_SECONDS)  # 服务每隔几秒才报一批，等它报出去再重启
        first = int(time.time()) + 1
        docker("restart", one_container(docker, SERVICES_PROJECT, service)["id"])
        wait_for(healthy(SERVICES_PROJECT, service), seconds, f"{service} 重启以后没有健康")
        time.sleep(away)
        last = int(time.time())
    finally:
        docker("start", *stores.values())
    for name in stores:
        wait_for(healthy(project, name), seconds, f"{name} 起回来以后没有健康")
    written = logged_between(layout.work / "data" / "service-logs", service, first, last)
    if not written:
        raise CheckFailed(f"日志库停着的时候，{service} 一行日志都没有写，看不出会不会补")
    begin, end = (time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(moment)) for moment in (first, last))
    query = f'Resource.service.name:"{service}" AND @timestamp:[{begin} TO {end}}}'
    wait_for(lambda: count_logs(layout, parameters, query) >= written, seconds,
             f"日志库停着的时候 {service} 写了 {written} 条日志，它回来以后没有补齐")
    wait_for(lambda: service in traced_services(layout, parameters, trace), seconds,
             f"Jaeger 停着的时候 {service} 报的那条链路，它回来以后查不到")
    return written


# ---------- 遮值与收集 ----------

# 名字说明它是地址、端口、开关这类公开值才放行；不认识的键一律按私有值处理。
PUBLIC_NAMES = {"MW_HOST_TYPE", "MW_PROJECT", "MW_DOCKER", "MW_DATA_ROOT", "MW_HOME_ENV", "MW_TZ"}
PUBLIC_SUFFIXES = ("_HOST", "_PORT", "_ADDR", "_ADDRESS", "_URI", "_URL", "_ORIGINS", "_DOMAIN", "_REALM", "_NAMESPACE",
                   "_GROUP", "_USERNAME", "_CLIENT_ID", "_DATABASE", "_MODEL", "_KNOWLEDGE_BASE", "_ENABLED", "_PROBES",
                   "_PROFILES", "_MEMORY", "_IMAGE", "_SECONDS")
SECRET_NAMES = re.compile(r"PASSWORD|SECRET|TOKEN|_KEY|GRANT|LICENSE")
# 比这短的值不逐处替换：像 512m、true 这样的串到处都是，换掉日志就没法读了。私有值都是随机生成的长串。
MINIMUM_LENGTH = 8
# 不在参数文件里、运行中才产生的凭据按样子遮。私钥的标记拆开写，免得这份源码自己被密钥扫描报出来。
GENERIC = (
    (re.compile("-----BEGIN [A-Z ]*PRIVATE" + " KEY-----.*?-----END [A-Z ]*PRIVATE" + " KEY-----", re.S), "<已遮:私钥>"),
    (re.compile(r"\beyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]*"), "<已遮:JWT>"),
    (re.compile(r"(?<![\w.])(?:hvs|hvb|hvr|s|b|r)\.[A-Za-z0-9_-]{20,}"), "<已遮:OpenBao 令牌>"),
    (re.compile(r"\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}", re.I), r"\1 <已遮>"),
)


def is_public(name, value):
    """值里带 @ 的一律不算公开：可能是写了账号口令的地址。"""
    return "@" not in value and (name in PUBLIC_NAMES or name.endswith(PUBLIC_SUFFIXES))


def private_only(values):
    return {name: value for name, value in values.items() if value and not is_public(name, value)}


def variants(value):
    """同一个值在日志里可能的写法：原样、URL 编码、JSON 转义、Base64（去掉补位）。"""
    raw = value.encode()
    return {value, urllib.parse.quote(value, safe=""), urllib.parse.quote_plus(value),
            json.dumps(value)[1:-1], json.dumps(value, ensure_ascii=False)[1:-1],
            base64.b64encode(raw).decode().rstrip("="), base64.urlsafe_b64encode(raw).decode().rstrip("=")}


class Redactor:
    """把已知的私有值换成 <已遮:键名>，再按样子遮一遍运行中产生的凭据。"""

    def __init__(self, values):
        self.names = {}
        for name, value in values.items():
            if not value:
                continue
            if len(value) < MINIMUM_LENGTH:
                if SECRET_NAMES.search(name):
                    raise CheckFailed(f"{name} 的值太短，遮不干净，不收集日志")
                continue
            for variant in variants(value):
                self.names.setdefault(variant, name)
        # 长的在前：一个值是另一个值的开头时，先换长的，免得剩下半截。
        ordered = sorted(self.names, key=len, reverse=True)
        self.pattern = re.compile("|".join(re.escape(item) for item in ordered)) if ordered else None

    def clean(self, text):
        if self.pattern:
            text = self.pattern.sub(lambda match: f"<已遮:{self.names[match.group(0)]}>", text)
        for pattern, replacement in GENERIC:
            text = pattern.sub(replacement, text)
        return text


def leaf_values(name, text):
    """整个文件都当私有材料：JSON 取全部字符串，其余按空白切开。"""
    def strings(node):
        if isinstance(node, dict):
            return [item for value in node.values() for item in strings(value)]
        if isinstance(node, list):
            return [item for value in node for item in strings(value)]
        return [node] if isinstance(node, str) else []
    try:
        document = json.loads(text)
    except ValueError:
        document = None
    found = strings(document) if isinstance(document, (dict, list)) else text.split()
    return {f"{name}#{index}": value for index, value in enumerate(found) if len(value) >= MINIMUM_LENGTH}


def read_private_tree(location, prefix=None):
    """读属于 root 或容器用户的文件或目录，返回 {相对路径: 文本}。

    不存在返回空；存在却读不了就报错，不当作“没有”。不是 root 时经免密 sudo 读，执行器上有。"""
    if prefix is None:
        prefix = [] if os.geteuid() == 0 else ["sudo", "-n"]
    try:
        listing = subprocess.run([*prefix, "sh", "-c", 'if [ -e "$1" ]; then find "$1" -type f -print0; fi', "sh",
                                  str(location)], capture_output=True)
        if listing.returncode:
            raise CheckFailed(f"列不出 {location.name}")
        contents = {}
        for path in filter(None, listing.stdout.decode().split("\0")):
            read = subprocess.run([*prefix, "cat", "--", path], capture_output=True)
            if read.returncode:
                raise CheckFailed(f"读不了 {location.name} 里的 {Path(path).name}")
            contents[os.path.relpath(path, location.parent)] = read.stdout.decode("utf-8", errors="replace")
        return contents
    except FileNotFoundError:
        raise CheckFailed(f"没有 sudo，读不了 {location.name}") from None


def private_values(layout, extra=(), read_tree=read_private_tree):
    """遮值用的清单：两份参数文件里的私有值、OpenBao 的初始化产出、登记下来的身份凭据，再加 extra 里的文件或目录。

    还没走到生成那一步的文件可以没有；有却读不了就报错，宁可不收日志也不放出没遮干净的内容。"""
    values = {}
    if layout.parameters.exists():
        values.update(compose_parameters(layout.parameters.read_text(encoding="utf-8")))
    if layout.environment_file.exists():
        values.update(private_environment(layout.environment_file))
    private = private_only(values)
    for location in (layout.operator, layout.identity, layout.agents, *extra):
        for name, text in read_tree(Path(location)).items():
            private.update(leaf_values(name, text))
    return private


def write_collected(output, name, text):
    path = output / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return name


# 不写进日志、要问它自己的：Prometheus 的每个目标为什么抓不到。
ANSWERS = {"prometheus": ("targets", ("wget", "-q", "-T", "5", "-O", "-", "http://127.0.0.1:9090/api/v1/targets?state=active"))}


def collect_containers(output, redactor, docker, project, tail, file_logs=FILE_LOGS):
    """一个 Compose 项目的容器状态与各容器日志的末尾，遮过再写；一个容器取不到日志不影响别的。返回写了哪些文件。

    file_logs 是另有一份日志只写在容器文件里的服务：服务名对应容器里的路径。"""
    try:
        states = container_states(docker, project)
    except CheckFailed as error:
        return [write_collected(output, "containers.txt", f"{error}\n")]
    written = [write_collected(output, "containers.json",
                               redactor.clean(json.dumps(states, ensure_ascii=False, indent=2)) + "\n")]
    for state in states:
        sources = {state["service"]: ("logs", "--timestamps", "--tail", str(tail), state["id"])}
        if state["service"] in file_logs and state["status"] == "running":
            path = file_logs[state["service"]]
            sources[f"{state['service']}-{Path(path).stem}"] = ("exec", state["id"], "tail", "-n", str(tail), path)
        if state["service"] in ANSWERS and state["status"] == "running":
            what, question = ANSWERS[state["service"]]
            sources[f"{state['service']}-{what}"] = ("exec", state["id"], *question)
        for name, command in sources.items():
            try:
                log = docker(*command, merge=True)
            except CheckFailed as error:
                log = f"{error}\n"
            written.append(write_collected(output, f"logs/{name}.log", redactor.clean(log)))
    return written


def collect(layout, output, docker, project, tail, extra=(), read_tree=read_private_tree, also=()):
    """把中间件的状态与日志末尾写进 output；遮值清单读不全时只留一句说明。返回写了哪些文件。

    also 是另外要收的 Compose 项目，各放进自己名字的子目录。"""
    try:
        redactor = Redactor(private_values(layout, extra, read_tree))
    except (CheckFailed, ValueError, OSError) as error:
        return [write_collected(output, "not-collected.txt", f"没有收集日志：{error}\n")]
    written = []
    script = layout.middleware / "bootstrap.py"
    if script.is_file():
        status = subprocess.run([sys.executable, str(script), "status"], cwd=layout.middleware, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
        written.append(write_collected(output, "status.txt",
                                       redactor.clean(status.stdout) + f"退出码 {status.returncode}\n"))
    # 命令行工具没做成时控制台上只有一句，细节在这几份日志里。
    for log in (*sorted(layout.middleware.glob("last-*.log")), layout.environment_file.parent / "last-nacos-sync.log"):
        if log.is_file():
            written.append(write_collected(output, log.name, redactor.clean(log.read_text(encoding="utf-8", errors="replace"))))
    written += collect_containers(output, redactor, docker, project, tail)
    for other in also:
        written += [f"{other}/{name}" for name in collect_containers(output / other, redactor, docker, other, tail)]
    return written


# ---------- 命令行 ----------

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    for name, note in (("snapshot", "记下第一遍之后的样子"), ("compare", "与第一遍的快照比对"),
                       ("verify", "逐份读回并核对分组权限"), ("renewal", "看 OpenBao 的监听证书自己续签"),
                       ("break-agent", "弄坏证书代理的凭据，看报不报得出来"),
                       ("observe", "找回一个真起来的服务报的链路、日志与指标"),
                       ("outage", "停掉日志库与 Jaeger 一会儿，看这时的日志与链路有没有补进去"),
                       ("collect", "失败时收集遮过值的日志")):
        command = commands.add_parser(name, help=note)
        command.add_argument("--env", dest="environment", required=True, metavar="环境名")
        command.add_argument("--work-dir", type=Path, required=True, help="fresh_environment.py 的 --work-dir")
        if name == "snapshot":
            command.add_argument("--output", type=Path, required=True, help="快照写到哪个文件")
        if name == "compare":
            command.add_argument("--before", type=Path, required=True, help="第一遍的快照文件")
        if name == "observe":
            command.add_argument("--service", choices=sorted(REQUESTS), default="user", help="哪一个，缺省 user")
        if name == "collect":
            command.add_argument("--output", type=Path, required=True, help="写到哪个目录")
            command.add_argument("--tail", type=int, default=2000, help="每个容器取末尾多少行，缺省 2000")
            command.add_argument("--also", action="append", default=[], metavar="项目名", help="另外收哪个 Compose 项目的容器，可以给几次")
    args = parser.parse_args(argv)
    layout = Layout(args.work_dir, args.environment)
    try:
        parameters = (compose_parameters(layout.parameters.read_text(encoding="utf-8"))
                      if layout.parameters.is_file() else {})
        docker = Docker(parameters.get("MW_DOCKER") or "docker")
        project = parameters.get("MW_PROJECT") or "fleet-mw"
        if args.command == "snapshot":
            snapshot = take_snapshot(layout, docker, project)
            args.output.write_text(json.dumps(snapshot, ensure_ascii=False, sort_keys=True), encoding="utf-8")
            print("已记下 " + "、".join(f"{len(items)} 个{section}条目" for section, items in snapshot.items()))
        elif args.command == "compare":
            before = json.loads(args.before.read_text(encoding="utf-8"))
            different = changes(before, take_snapshot(layout, docker, project))
            if different:
                raise CheckFailed("第二遍有变更：\n  " + "\n  ".join(different))
            print("第二遍没有重建或重启常驻容器，没有改动产出文件，没有重写任何一份配置")
        elif args.command == "verify":
            nacos, values = connect(layout)
            app = login_as(nacos, values, "GITHUB_NACOS")
            admin = login_as(nacos, values, "GITHUB_NACOS_ADMIN")
            verify_anonymous_read_is_rejected(nacos, layout)
            print("不带令牌读配置被拒")
            verify_policy_group_is_read_only(nacos, app, admin)
            print("应用账号写 FLEET_SECURITY 被拒；同一个请求管理员能写，应用账号也能写自己的 DEFAULT_GROUP")
            print(f"应用账号逐份读回 {verify_readback(nacos, app, layout)} 份配置，与渲染结果逐字节一致")
        elif args.command == "renewal":
            renewal(layout, docker, project)
            print("几分钟的证书到期之前自己换过了，OpenBao 没有重启；常驻的证书代理已换回来")
        elif args.command == "break-agent":
            break_agent(layout, docker, project, lambda: middleware_status(layout))
            print("凭据失效的证书代理一直在重启，bootstrap.py status 报得出来")
        elif args.command == "observe":
            observe(layout, docker, project, parameters, args.service)
            print(f"{args.service} 的一次请求在 Jaeger 里按链路号查得到，它的日志写明了环境与版本，Prometheus 抓得到它的指标")
        elif args.command == "outage":
            written = outage(layout, docker, project, parameters)
            print(f"日志库与 Jaeger 停着的时候，user 写了 {written} 条日志、报了一条链路，它们回来以后都补进去了")
        else:
            for name in collect(layout, args.output, docker, project, args.tail, also=args.also):
                print("已收集 " + name)
    except (CheckFailed, ValueError, OSError) as error:
        print(f"没有通过：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
