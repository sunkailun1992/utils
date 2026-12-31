#!/usr/bin/env python3
"""在一台装了 Docker 的服务器上起好整套中间件，再为每个环境备好数据库、消息账号与 Nacos 命名空间。

整个目录拷过去就能用，只要 Python 3.8 以上与 Docker（带 Compose 插件，2.3.0 以上）：

    bootstrap.py init --host-type linux --advertise-host <主机> --env <主环境> --data-root <绝对路径>
    bootstrap.py up
    bootstrap.py env-file --env <环境>
    bootstrap.py provision --env <环境>

服务器参数在 .env（MW_* 键），环境参数在 env/<环境>.env（GITHUB_* 键），都是 0600。输出只有名字、状态、键名与路径。
环境变量 FLEET_DOCKER 是调 Docker 的命令，给了就盖过 .env 的 MW_DOCKER。

退出码：0 成功；1 provision、check、images、down 执行中失败；2 参数或参数文件有问题；3 前置检查不过（Docker 与 Compose、时钟、
端口关系、离线镜像与 compose.yaml 的版本）；4 有服务没起来或不健康；5 实际镜像与 images.lock 不一致（只在 status）。
"""
import argparse
import calendar
import collections
import contextlib
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import posixpath
import re
import shlex
import subprocess
import sys
import tarfile
import time

from fleet_provision import (
    EXTERNAL_KEYS, GROUP_PLATFORMS, GROUPS, MAX_CLOCK_OFFSET_SECONDS, OWN_KEYS, SERVICE_GROUPS, ProvisionError,
    build_environment, check_taken_over,
    chosen_groups, derived_names, derived_values, environment_names, environment_text, masker, parse_environment, parse_settings, postgres_sql,
    provision_nacos, random_value, read_environment, report_lines, rocketmq_lines, rocketmq_state, without_closed_groups,
    write_private)
from lock_images import PLACEHOLDER, compose_images, image_ids, read_lock

DIRECTORY = Path(__file__).resolve().parent
OFFLINE = "compose.images.yaml"  # images load 生成，存在时跟在 compose.yaml 后面一起用
HOST_TYPES = ("linux", "nas")

# 由 compose.yaml 开头的 name: 定：2.3.0 起才认，更早的当成多余的键报错。其余写法（profiles、depends_on 的三种条件、
# ${键:?提示}、healthcheck、目录绑定、pid: service:）更早就有。用到更新的能力时这里要一起提高，
# ops/tests/test_bootstrap.py 盯着顶层的键与几种已知的新写法。
MINIMUM_COMPOSE = (2, 3, 0)

# 调 Docker 时只留这些环境变量：shell 里同名的 MW_* 会盖过 .env，COMPOSE_* 会改变行为。
INHERITED = ("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONFIG", "DOCKER_CONTEXT", "XDG_RUNTIME_DIR", "TMPDIR", "LANG", "LC_ALL")

POLL_SECONDS = 3
# 拉镜像断了，隔这么久接着拉，秒。老的 Docker 每一层自己会试 5 次；29 起缺省的镜像存储，连接断一次就放弃。
PULL_PAUSES = (5, 20)


def say(text):
    print(text, flush=True)


def private_text(path):
    """读一份私有文件；软链接、不是普通文件、别人可读都拒绝。"""
    if path.is_symlink() or not path.is_file():
        raise ProvisionError("{} 不存在，或不是普通文件".format(path))
    if path.stat().st_mode & 0o077:
        raise ProvisionError("{} 的权限必须是 0600".format(path))
    return path.read_text(encoding="utf-8")


# ---------------------------------------------------------------- 服务器参数文件 .env

_SERVER_KEY = re.compile(r"MW_[A-Z0-9_]+")
_GENERATE = re.compile(r"\s*\bgenerate:([A-Za-z0-9-]+)")
# 样例里标注的种类（含义写在样例开头） -> fleet_provision.random_value 的种类。
_KINDS = {"password": "password", "base64-32": "base64", "hex-32": "hex"}

Entry = collections.namedtuple("Entry", "comments key raw kind")


def _split_comment(raw):
    """把 键= 后面的内容拆成 (值的原样写法, 行尾注释)。注释从最前面或空白后面的 # 开始，引号里的不算。"""
    quoted = re.fullmatch(r"""\s*((["']).*?\2)\s*(#.*)?""", raw)
    if quoted:
        return quoted.group(1), quoted.group(3) or ""
    plain = re.fullmatch(r"(.*?)(?:(?:^|\s)(#.*))?", raw)
    return plain.group(1).strip(), plain.group(2) or ""


def _server_value(raw, where):
    """值的写法要让 Compose 读出同样的结果：不加引号与双引号里的 $ 会被插值，反斜杠会被转义，都不收。"""
    text, comment = _split_comment(raw)
    if comment and not text:
        raise ProvisionError(where + " 是空值又带行尾注释，Compose 可能把注释当成值：把注释挪到上一行")
    quote = text[:1] if text[:1] in ("'", '"') else ""
    value = text[1:-1] if quote and len(text) > 1 and text.endswith(quote) else text
    if "\\" in value or (quote != "'" and "$" in value) or (quote and quote in value):
        raise ProvisionError(where + " 的值含 $、反斜杠或引号：用单引号括起来，仍然不行就换一个值")
    return value


def parse_server_env(text, label=".env"):
    """解析服务器参数文件，返回 {键: 值}；只收 MW_* 键，免得 COMPOSE_* 之类混进来改变 Compose 的行为。"""
    values = collections.OrderedDict()
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, separator, raw = line.partition("=")
        if not separator or not _SERVER_KEY.fullmatch(key):
            raise ProvisionError("{} 第 {} 行不是 MW_* 键=值".format(label, number))
        values[key] = _server_value(raw, "{} 第 {} 行（{}）".format(label, number, key))
    return values


def example_entries(text, label):
    """样例逐键拆开：上方的说明与空行、键、值的原样写法、生成方式。

    generate:<种类> 可以写在同一行末尾，也可以写在紧挨着的上一行，都从说明里去掉；行尾注释一律挪到键的上一行。"""
    entries, comments = [], []
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            comments.append(line.strip())
            continue
        key, separator, raw = line.partition("=")
        if not separator or not _SERVER_KEY.fullmatch(key):
            raise ProvisionError("{} 第 {} 行不是 MW_* 键=值".format(label, number))
        value, remark = _split_comment(raw)
        nearby, kind = comments[-1:] + ([remark] if remark else []), ""
        del comments[-1:]
        for note in nearby:
            found = _GENERATE.search(note)
            if found:
                kind, note = found.group(1), _GENERATE.sub("", note)
            if not found or note.strip("# ，。；"):
                comments.append(note)
        if kind and kind not in _KINDS:
            raise ProvisionError("{} 第 {} 行（{}）的生成方式不认识：{}".format(label, number, key, kind))
        entries.append(Entry(comments, key, value, kind))
        comments = []
    if comments:
        entries.append(Entry(comments, "", "", ""))
    return entries


def _literal(key, value):
    if re.fullmatch(r"[A-Za-z0-9_@%+=:,./-]*", value):
        return value
    if "'" in value or "\\" in value or value.splitlines() != [value]:
        raise ProvisionError(key + " 的值含单引号、反斜杠或换行，写不进 .env")
    return "'" + value + "'"


def set_server_value(lines, key, value):
    """改 .env 的一个键：有就原地换那一行，没有就加到末尾。"""
    for index in range(len(lines) - 1, -1, -1):
        if lines[index].partition("=")[0] == key:
            lines[index] = key + "=" + _literal(key, value)
            return
    lines.append(key + "=" + _literal(key, value))


def grpc_port(values):
    """Nacos 的 gRPC 端口固定是主端口加 1000，客户端自己这样算，所以宿主机上的发布口也要照这个关系。"""
    port = values.get("MW_NACOS_PORT", "")
    return str(int(port) + 1000) if re.fullmatch(r"[0-9]{1,5}", port) else ""


def _is_host_name(value):
    return value != "localhost" and not re.fullmatch(r"[0-9.]+", value) \
        and bool(re.fullmatch(r"(?!-)[A-Za-z0-9-]{1,63}(?<!-)(?:\.(?!-)[A-Za-z0-9-]{1,63}(?<!-))*", value))


def check_host(value):
    """对外地址：别的机器和容器都要能用它连回来，所以不收回环地址；IPv6 字面量在各组件里写法不一，用主机名代替。"""
    try:
        address = ipaddress.ip_address(value)
    except ValueError:
        if _is_host_name(value):
            return value
    else:
        if address.version == 4 and not (address.is_loopback or address.is_unspecified or address.is_multicast):
            return value
    raise ProvisionError("对外地址要是主机名或 IPv4 地址，不带协议和端口，也不能是 localhost、127.*、0.0.0.0")


def check_public_host(values):
    """公开域名：登录页、管理后台、对象存储和它们的证书都用它，没给就用对外地址。"""
    name = values.get("MW_PUBLIC_HOST", "")
    if not name:
        return
    if not _is_host_name(name) or name != name.lower():  # 浏览器发来的一律是小写，Keycloak 逐字比对回调地址
        raise ProvisionError("公开域名（MW_PUBLIC_HOST）要是小写的域名，不带协议和端口，不能是 IP 地址")
    if values.get("MW_BIND_ADDRESS", "") not in ("", "0.0.0.0") and not values.get("MW_PUBLIC_HOST_ADDRESS"):
        raise ProvisionError("端口只开在 MW_BIND_ADDRESS 那一个地址上，容器走 Docker 网关连不到公开域名：给 MW_PUBLIC_HOST_ADDRESS "
                             "写上容器连它用的地址，一般就是同一个")


# 可选分组 -> 开了它就必须有值的私有键。compose.yaml 里可选的服务不写必填插值，缺了值会拿着空口令起来，所以在这里核对。
GROUP_KEYS = {
    "graph": ("MW_NEO4J_PASSWORD",),
    "storage": ("MW_RUSTFS_ROOT_PASSWORD", "MW_RUSTFS_APP_PASSWORD"),
    "monitoring": ("MW_ELASTICSEARCH_PASSWORD", "MW_ELASTICSEARCH_WRITER_PASSWORD", "MW_ELASTICSEARCH_READER_PASSWORD",
                   "MW_KIBANA_PASSWORD", "MW_GRAFANA_PASSWORD", "MW_OTLP_TOKEN", "MW_ACTUATOR_TOKEN"),
    "kibana": ("MW_KIBANA_PASSWORD", "MW_KIBANA_ENCRYPTION_SECRET"),
    "ai": ("MW_LITELLM_DB_PASSWORD", "MW_LITELLM_MASTER_SECRET", "MW_LITELLM_SALT_SECRET", "MW_LITELLM_UI_PASSWORD",
           "MW_LITELLM_AGENT_SECRET", "MW_LITELLM_RAG_VECTOR_SECRET", "MW_LITELLM_RAG_ENGINE_SECRET",
           "MW_LITELLM_CATALOG_SECRET", "MW_LITELLM_METRICS_SECRET"),
    "engine": ("MW_KEYCLOAK_PROMETHEUS_SECRET",),
}

# 可选分组 -> 要人填的私有键。空着也起得来，所以 up 只提醒：到用的时候才发现少了什么，就晚了。
GROUP_INPUTS = {"ai": ("MW_QWEN_API_KEY", "MW_DEEPSEEK_API_KEY")}

# 可选分组 -> 它发布的端口。没开的分组不占端口，查重复时略过。
GROUP_PORTS = {
    "vector": ("MW_QDRANT_PORT",),
    "console": ("MW_ROCKETMQ_DASHBOARD_PORT",),
    "graph": ("MW_NEO4J_HTTP_PORT", "MW_NEO4J_BOLT_PORT"),
    "storage": ("MW_RUSTFS_PORT",),
    "monitoring": ("MW_ELASTICSEARCH_PORT", "MW_OTLP_PORT", "MW_GRAFANA_PORT", "MW_JAEGER_PORT"),
    "kibana": ("MW_KIBANA_PORT",),
    "ai": ("MW_LITELLM_PORT",),
    "engine": ("MW_RAG_ENGINE_PORT",),
    "web": ("MW_WEB_PORT",),
}

# 要证书代理的服务自成一组：(compose.yaml 里的分组, 代理的名字, 跟着哪个可选分组，空串是一直跟着)。不由人写，登记过代理才
# 带上：没有凭据它们起不来，整套 up 会跟着失败。
IDENTITY_GROUPS = (("identity", "openbao", ""), ("monitoring-identity", "prometheus", "monitoring"))

# 代理没登记时少了什么。别的容器都健康，看不出来，所以 up 与 status 各说一遍。
WITHOUT_AGENT = {
    "openbao": "OpenBao 的监听证书只在跑 bootstrap.py up 时续签，每周至少跑一次",
    "prometheus": "Prometheus 没有起，指标没有人抓，告警规则也不会响",
    "rag-engine": "RAG 引擎对外的证书没有人签，rag 连不上它",
}

# 镜像里没有外壳、自己做不了健康检查的服务 -> (替它问的服务, 在那个容器里跑的命令)。替它问的那一个在同一个分组里，镜像带 wget。
_WGET = ("wget", "-q", "-T", "5", "-O", "/dev/null")
PROBES = {"collector": ("jaeger", (*_WGET, "http://collector:13133/")), "log-agent": ("jaeger", (*_WGET, "http://log-agent:13133/"))}


def enrolled(values, agent):
    """证书代理登记过没有。enroll_service.py 把凭据写齐以后才改成这个目录名，所以只看目录在不在。

    看不了（没有权限）时照常抛出去，不当成没登记：代理悄悄不起，要到监听证书过期那天才会发现。"""
    if not values.get("MW_DATA_ROOT"):
        return False  # images save 在没有 .env 的机器上也能跑
    try:
        os.stat(os.path.join(values["MW_DATA_ROOT"], "agents", agent))
    except (FileNotFoundError, NotADirectoryError):
        return False
    return True


def expected_agents(values):
    """这台机器上该有的证书代理：中间件自己的，加上容器在服务目录里的那些分组的。"""
    chosen = chosen_groups(values.get("MW_PROFILES", ""))
    return [agent for _, agent, follows in IDENTITY_GROUPS if not follows or follows in chosen] + [
        SERVICE_GROUPS[group] for group in chosen if SERVICE_GROUPS.get(group)]


def unregistered(values):
    """该有、却还没登记的证书代理，各说一句少了什么。"""
    return ["证书代理 {} 还没有登记：{}。怎么登记见 README.identity.md".format(agent, WITHOUT_AGENT[agent])
            for agent in expected_agents(values) if not enrolled(values, agent)]


def enabled_groups(values, identity=True):
    """这台机器要交给 Compose 的分组：人选的，加上登记过代理的；identity 为假时不带后一种。容器在服务目录里的不算。"""
    chosen = chosen_groups(values.get("MW_PROFILES", ""))
    return [group for group in chosen if group not in SERVICE_GROUPS] + [
        group for group, agent, follows in IDENTITY_GROUPS
        if identity and (not follows or follows in chosen) and enrolled(values, agent)]


def check_server(values):
    """必填键、可选分组和它们的私有值、端口关系。端口按前置检查报（3），其余按参数问题报（2）。"""
    missing = [key for key in ("MW_ADVERTISE_HOST", "MW_HOME_ENV", "MW_DATA_ROOT") if not values.get(key)]
    if missing:
        raise ProvisionError(".env 里这些键必须有值：" + "、".join(missing))
    check_host(values["MW_ADVERTISE_HOST"])
    check_public_host(values)
    environment_names(values["MW_HOME_ENV"])
    chosen = chosen_groups(values.get("MW_PROFILES", ""))
    for group in chosen:
        missing = [key for key in GROUP_KEYS.get(group, ()) if not values.get(key)]
        if missing:
            raise ProvisionError("开了可选分组 {}，.env 里却没有 {}：跑一次 bootstrap.py init 会补上".format(
                group, "、".join(missing)))
    if not re.fullmatch(r"/[^:]+", values["MW_DATA_ROOT"]):
        raise ProvisionError("MW_DATA_ROOT 要是绝对路径，不能是根目录，不能含冒号")
    ports, problems = collections.OrderedDict(), []
    unused = {key for group, keys in GROUP_PORTS.items() if group not in chosen for key in keys}
    for key, value in values.items():
        if key.endswith("_PORT") and value:
            if not re.fullmatch(r"[0-9]{1,5}", value) or not 1 <= int(value) <= 65535:
                problems.append(key + " 不是 1 到 65535 的端口号")
            elif key not in unused:
                ports.setdefault(int(value), []).append(key)
    problems += ["、".join(keys) + " 用了同一个端口" for keys in ports.values() if len(keys) > 1]
    if values.get("MW_NACOS_GRPC_PORT", "") != grpc_port(values):
        problems.append("MW_NACOS_GRPC_PORT 不等于 MW_NACOS_PORT 加 1000，跑一次 bootstrap.py up 会改好")
    if problems:
        raise ProvisionError("端口不对：" + "；".join(problems), 3)


def load_server(directory, refresh=False):
    """读 .env 并核对；refresh 时先把 MW_NACOS_GRPC_PORT 按 MW_NACOS_PORT 算好写回。"""
    path = directory / ".env"
    if not path.exists() and not path.is_symlink():
        raise ProvisionError("没有 {}：先跑 bootstrap.py init".format(path))
    text = private_text(path)
    values = parse_server_env(text)
    grpc = grpc_port(values)
    if refresh and grpc and values.get("MW_NACOS_GRPC_PORT") != grpc:
        lines = text.splitlines()
        set_server_value(lines, "MW_NACOS_GRPC_PORT", grpc)
        write_private(path, "\n".join(lines) + "\n")
        values["MW_NACOS_GRPC_PORT"] = grpc
        say(".env：MW_NACOS_GRPC_PORT 已按 MW_NACOS_PORT 重算")
    check_server(values)
    return values


def _agrees(key, current, value):
    """命令行给的值与 .env 里的是不是一回事；可选分组比展开以后的，不比写法。"""
    return current == value or (key == "MW_PROFILES" and chosen_groups(current) == chosen_groups(value))


def command_init(args, directory):
    path = directory / ".env"
    fresh = not path.exists() and not path.is_symlink()
    text = "" if fresh else private_text(path)
    current = parse_server_env(text)
    # .env 已经在时，命令行上没给的以它为准。
    given = collections.OrderedDict((key, value) for key, value in (
        ("MW_HOST_TYPE", args.host_type), ("MW_ADVERTISE_HOST", args.advertise_host), ("MW_PUBLIC_HOST", args.public_host),
        ("MW_HOME_ENV", args.env), ("MW_DATA_ROOT", args.data_root), ("MW_PROFILES", args.profiles)) if value is not None)
    if fresh:
        missing = [flag for flag, value in (("--host-type", args.host_type), ("--advertise-host", args.advertise_host),
                                            ("--env", args.env)) if value is None]
        if missing:
            raise ProvisionError("还没有 .env，第一次要给 " + "、".join(missing))
    kind = given.get("MW_HOST_TYPE") or current.get("MW_HOST_TYPE")
    if kind not in HOST_TYPES:
        raise ProvisionError(".env 的 MW_HOST_TYPE 不是 {}，加上 --host-type".format(" 或 ".join(HOST_TYPES)))
    different = [key for key, value in given.items() if current.get(key) and not _agrees(key, current[key], value)]
    if different:
        raise ProvisionError(".env 里 {} 已经是别的值，没有改动。要换就直接改 .env，再跑 up 与 env-file".format("、".join(different)))
    example = directory / "hosts" / (kind + ".env.example")
    entries = example_entries(example.read_text(encoding="utf-8"), example.name)

    lines, generated, added = text.splitlines(), [], []
    for entry in entries:
        if not entry.key:
            lines += entry.comments if fresh else []
            continue
        if entry.key in current and (current[entry.key] or not (entry.kind or entry.key in given)):
            continue  # 已有的值不动；样例里本来就允许空着的也不动
        if entry.key in given:
            raw = _literal(entry.key, given[entry.key])
        elif entry.kind and not entry.raw:
            raw = random_value(_KINDS[entry.kind])
            generated.append(entry.key)
        else:
            raw = entry.raw
        if entry.key in current:
            set_server_value(lines, entry.key, _server_value(raw, entry.key))
        else:
            lines += entry.comments + [entry.key + "=" + raw]
            added.append(entry.key)
    values = parse_server_env("\n".join(lines))
    for key, value in given.items():
        if not values.get(key) and value:  # 样例里没有这个键
            set_server_value(lines, key, value)
    if values.get("MW_NACOS_GRPC_PORT", "") != grpc_port(values):
        set_server_value(lines, "MW_NACOS_GRPC_PORT", grpc_port(values))
    content = "\n".join(lines) + "\n"
    values = parse_server_env(content)
    if not values.get("MW_DATA_ROOT"):
        raise ProvisionError("样例没有写数据根目录，加 --data-root <绝对路径>")
    check_server(values)
    changed = write_private(path, content)

    say(".env：{}".format("已生成" if fresh else "已补上缺的键" if changed else "已有，没有变化"))
    if added and not fresh:
        say("新增的键：{}。升级还要跟着调整什么，见 README.adjust.md".format("、".join(added)))
    if generated:
        say("随机生成的私有值：" + "、".join(generated))
    return 0


# ---------------------------------------------------------------- 调 Docker 与 Compose

Result = collections.namedtuple("Result", "code out err")  # code 为 None 表示超时
Row = collections.namedtuple("Row", "service kind state health good failed image")

# 不解析 docker compose ps 的 JSON：它的形状换过（2.21 起由数组变成一行一个），健康状态的写法也变过；docker inspect 一直没变。
_INSPECT = ('{"service":{{json (index .Config.Labels "com.docker.compose.service")}},'
            '"oneoff":{{json (index .Config.Labels "com.docker.compose.oneoff")}},'
            '"image":{{json .Image}},"restart":{{json .HostConfig.RestartPolicy.Name}},'
            '"state":{{json .State.Status}},"exit":{{json .State.ExitCode}},'
            '"health":{{if .State.Health}}{{json .State.Health.Status}}{{else}}""{{end}}}')


def _decoded(value):
    return value.decode("utf-8", "replace") if isinstance(value, bytes) else value or ""


def judge(service, container):
    """一个服务现在的样子。一次性任务（restart: "no"）要以 0 退出；常驻服务要在跑、有健康检查并且通过。"""
    if container is None:
        return Row(service, "", "没有容器", "", False, False, "")
    state, health, code, image = container["state"], container["health"], container["exit"], container["image"]
    if container["restart"] in ("", "no"):
        finished = state == "exited"
        text = ("已完成" if code == 0 else "失败，退出码 {}".format(code)) if finished else state
        return Row(service, "once", text, "", finished and code == 0, finished and code != 0, image)
    if state == "running" and not health:
        return Row(service, "service", "没有健康检查", "", False, True, image)
    return Row(service, "service", state, health, state == "running" and health == "healthy", False, image)


class Docker:
    """这台机器上的 Docker 与这个 Compose 项目。"""

    probes = PROBES

    def __init__(self, directory, values, offline=True, identity=True):
        self.directory = directory
        self.mask = masker(values)
        self.command = shlex.split(os.environ.get("FLEET_DOCKER") or values.get("MW_DOCKER") or "docker")
        self.compose = self.command + [
            "compose", "--project-name", values.get("MW_PROJECT") or "fleet-mw", "--project-directory", str(directory),
            "--env-file", str(directory / ".env"), "-f", str(directory / "compose.yaml")]
        if offline and (directory / OFFLINE).is_file():
            self.compose += ["-f", str(directory / OFFLINE)]
        for group in enabled_groups(values, identity):
            self.compose += ["--profile", group]

    def run(self, command, text=None, timeout=None, out=subprocess.PIPE):
        """跑一条命令；text 走标准输入，不进命令行。out 给一个打开的文件时，标准输出直接写进去。"""
        environment = {key: os.environ[key] for key in INHERITED if key in os.environ}
        try:
            process = subprocess.Popen(command, cwd=str(self.directory), env=environment,
                                       stdin=subprocess.DEVNULL if text is None else subprocess.PIPE, stdout=out,
                                       stderr=subprocess.PIPE, encoding="utf-8", errors="replace")
        except (FileNotFoundError, PermissionError):
            raise ProvisionError("跑不了 {}：装好 Docker，或把调它的命令写对（.env 的 MW_DOCKER，给了环境变量 FLEET_DOCKER 就用它）".format(
                command[0]), 3) from None
        try:
            output, error = process.communicate(text, timeout)
        except subprocess.TimeoutExpired as expired:
            # MW_DOCKER 带 sudo 时进程归 root，普通用户停不掉；不等它，由它自己结束。
            with contextlib.suppress(PermissionError):
                process.kill()
                process.wait()
            for stream in filter(None, (process.stdout, process.stderr)):
                stream.close()
            return Result(None, _decoded(expired.stdout), _decoded(expired.stderr))
        return Result(process.returncode, output, error)

    def last_line(self, text):
        lines = [line.strip() for line in self.mask(text).splitlines() if line.strip()]
        return lines[-1][:300] if lines else "没有输出"

    def must(self, command, what, timeout=None):
        """镜像与停容器一类的操作：失败就停，带上 Docker 说的最后一行。"""
        result = self.run(command, timeout=timeout)
        if result.code != 0:
            raise ProvisionError("{}没有成功：{}".format(what, self.last_line(result.err)), 1)
        return result.out

    def pulling(self, command, explained=lambda result: False):
        """跑一条要拉镜像的命令，没成功就隔一会儿再来：拉好的层不会重拉。explained 认得出原因不在拉镜像上的，不再试。返回最后一次的结果。"""
        for pause in PULL_PAUSES:
            result = self.run(command)
            if result.code == 0 or explained(result):
                return result
            say("  没有成功，{} 秒后再试：{}".format(pause, self.last_line(result.err)))
            time.sleep(pause)
        return self.run(command)

    def pull(self, reference, platform, what):
        """按平台拉一个镜像，拉不下来就停。"""
        result = self.pulling(self.command + ["pull", "--quiet", "--platform", platform, reference])
        if result.code != 0:
            raise ProvisionError("拉取 {} 没有成功：{}".format(what, self.last_line(result.err)), 1)

    def preflight(self):
        """核对 Compose 版本与守护进程，返回 (平台, 守护进程时钟减本机时钟的秒数)。"""
        result = self.run(self.command + ["compose", "version", "--short"], timeout=60)
        version = re.match(r"v?(\d+)\.(\d+)(?:\.(\d+))?", result.out.strip()) if result.code == 0 else None
        if not version:
            raise ProvisionError("用不了 docker compose（{}）：要装 Compose v2 插件，命令见 .env 的 MW_DOCKER".format(
                self.last_line(result.err)), 3)
        if tuple(int(part or 0) for part in version.groups()) < MINIMUM_COMPOSE:
            raise ProvisionError("Compose 要 {} 以上".format(".".join(map(str, MINIMUM_COMPOSE))), 3)
        before = time.time()
        result = self.run(self.command + ["info", "--format", "{{json .}}"], timeout=60)
        middle = (before + time.time()) / 2
        try:
            info = json.loads(result.out)
            clock = _timestamp(info["SystemTime"])
            platform = info["OSType"] + "/" + {"x86_64": "amd64", "aarch64": "arm64"}.get(info["Architecture"], info["Architecture"])
        except (ValueError, KeyError, TypeError):
            raise ProvisionError("连不上 Docker 守护进程：{}".format(self.last_line(result.err)), 3) from None
        return platform, clock - middle

    def services(self):
        """启用的服务名。Compose 会先把 compose.yaml 与 .env 合起来，缺必填键时在这里就停。"""
        result = self.run(self.compose + ["config", "--services"], timeout=60)
        if result.code != 0:
            raise ProvisionError("docker compose 读不了 compose.yaml 与 .env：" + self.last_line(result.err))
        return result.out.split()

    def rows(self, services):
        """每个服务现在的样子，顺序与 services 相同。"""
        found, containers = self.run(self.compose + ["ps", "--all", "--quiet"], timeout=60).out.split(), {}
        if found:
            result = self.run(self.command + ["inspect", "--type", "container", "--format", _INSPECT] + found, timeout=60)
            for line in result.out.splitlines():
                container = json.loads(line) if line.strip() else {"oneoff": "True"}
                if container["oneoff"] != "True":  # docker compose run 起的临时容器不算
                    containers[container["service"]] = container
        for service, (helper, command) in self.probes.items():
            container = containers.get(service)
            if container and container["state"] == "running" and not container["health"]:
                answer = self.run(self.compose + ["exec", "-T", helper, *command], timeout=30)
                container["health"] = "healthy" if answer.code == 0 else "没有应答"
        return [judge(service, containers.get(service)) for service in services]

    def started(self, service):
        """服务的容器是什么时候起来的，从 1970 年起的秒数；没在跑的返回 None。"""
        found = self.run(self.compose + ["ps", "--quiet", service], timeout=60).out.split()
        if not found:
            return None
        shown = self.run(self.command + ["inspect", "--type", "container", "--format", "{{.State.StartedAt}}", found[0]], timeout=60)
        return _timestamp(shown.out.strip()) if shown.code == 0 else None


def _timestamp(text):
    """RFC 3339 时刻转成秒；守护进程给的小数有 9 位，3.8 的 fromisoformat 读不了。"""
    match = re.fullmatch(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(\.\d+)?(?:Z|([+-])(\d\d):(\d\d))", text)
    if not match:
        raise ValueError(text)
    seconds = calendar.timegm(time.strptime(match.group(1), "%Y-%m-%dT%H:%M:%S")) + float(match.group(2) or 0)
    if match.group(3):
        offset = (int(match.group(4)) * 60 + int(match.group(5))) * 60
        seconds -= offset if match.group(3) == "+" else -offset
    return seconds


# ---------------------------------------------------------------- up、status、down

def check_offline(directory):
    """compose.images.yaml 会盖掉 compose.yaml 的镜像；升级版本后忘了重新导入，会悄悄跑旧版本。"""
    path = directory / OFFLINE
    if not path.is_file():
        return
    current = compose_images((directory / "compose.yaml").read_text(encoding="utf-8"))
    stale = [service for service, image in compose_images(path.read_text(encoding="utf-8")).items()
             if service not in current or current[service].name != image.name]
    if stale:
        raise ProvisionError("{} 里 {} 的镜像版本与 compose.yaml 不同：重新跑 images load，或删掉它改回在线拉取".format(
            OFFLINE, "、".join(stale)), 3)


def check_imported(directory, values, services):
    """新版多了服务，导入的那一批里就没有它的镜像：不拦住，up 会悄悄去网上拉，断网的机器要等很久才报连不上。"""
    path = directory / OFFLINE
    if not path.is_file():
        return
    imported = compose_images(path.read_text(encoding="utf-8"))
    current = compose_images((directory / "compose.yaml").read_text(encoding="utf-8"))
    missing = [service for service in services if service not in imported
               and not (current[service].variable and values.get(current[service].variable))]  # 换成自己的镜像的不用导入
    if missing:
        raise ProvisionError("{} 里没有 {} 的镜像：在能上网的机器上重新 images save，拷过来再 images load；或删掉它改回在线拉取".format(
            OFFLINE, "、".join(missing)), 3)


def start_timeout(values):
    text = values.get("MW_START_TIMEOUT_SECONDS") or ("1200" if values.get("MW_HOST_TYPE") == "nas" else "600")
    if not re.fullmatch(r"[1-9][0-9]{0,5}", text):
        raise ProvisionError("MW_START_TIMEOUT_SECONDS 要是正整数")
    return int(text)


# 只核对参数、往数据根里写文件的两个任务，动别的容器之前先单独跑一遍：建容器那一步会先停掉配置变了的旧容器，到那时才发现参数不对、
# 证书用不了，旧的已经停了，新的又等着这两个任务，起不来。
FIRST_TASKS = ("prepare", "tls-init")


def stop_if_renamed(docker, values):
    """RustFS 自己重读证书时，不收少了名字的（换了地址或域名、拿走了正式证书），会一直用着旧的：先停掉，让后面的 up 重新起。
    名字变没变由 init/tls/init.sh 记在一个文件里，变了才重写，所以比容器新就是还没换上。"""
    started, names = docker.started("rustfs"), Path(values["MW_DATA_ROOT"]) / "public" / "rustfs-names.txt"
    if started is None:
        return
    try:
        changed = names.stat().st_mtime > started
    except OSError:
        say("  看不到 {}：对象存储的证书要是换了名字，自己重启一次 rustfs".format(names))
        return
    if changed:
        say("  对象存储的证书换了名字，它自己重读时不收，先停一下再起")
        docker.must(docker.compose + ["stop", "rustfs"], "停对象存储 ")


def _describe(row):
    return "{}：{}".format(row.service, "，".join(part for part in (row.state, row.health) if part))


def command_up(args, directory):
    values = load_server(directory, refresh=True)
    timeout = args.timeout or start_timeout(values)
    check_offline(directory)
    docker = Docker(directory, values, identity=not args.skip_identity)
    platform, offset = docker.preflight()
    chosen = chosen_groups(values.get("MW_PROFILES", ""))
    unsupported = [group for group in chosen if GROUP_PLATFORMS.get(group, platform) != platform]
    if unsupported:
        raise ProvisionError("这台机器是 {}，可选分组 {} 只有 {} 的镜像：.env 的 MW_PROFILES 不要写它，写了 all 的改成逐个写".format(
            platform, "、".join(unsupported), GROUP_PLATFORMS[unsupported[0]]), 3)
    if abs(offset) >= MAX_CLOCK_OFFSET_SECONDS:
        raise ProvisionError("Docker 主机与本机的时钟差了 {} 秒，先校时：证书与令牌都按时间核对".format(int(abs(offset))), 3)
    services = docker.services()
    check_imported(directory, values, services)
    try:
        # 数据根由谁建就归谁，初始化产出也归他（init/tls/init.sh）；这里没权限建，就由 Docker 以 root 建。
        Path(values["MW_DATA_ROOT"]).mkdir(parents=True, exist_ok=True)
    except OSError:
        pass

    say("核对参数、备好证书（第一次要先下载一个镜像）")
    for task in FIRST_TASKS:
        def spoken(result, mark=task + "："):
            """写到标准错误里、以任务名开头的，是停下的原因或者要人留意的；别的行是 Compose 的进度。"""
            return [line for line in docker.mask(result.err).splitlines() if line.startswith(mark)]
        attempt = docker.pulling(docker.compose + ["run", "--rm", "-T", "--no-deps", task], spoken)
        said = spoken(attempt)
        if attempt.code != 0:
            reason = "；".join(said) or "{}：{}".format(task, docker.last_line(attempt.err))
            return _not_up(docker, reason + "。还没有动容器，正在跑的照旧", attempt, [])
        for line in said:
            say("  " + line)
    if "rustfs" in services:
        stop_if_renamed(docker, values)

    code = start(docker, services, timeout)
    if code:
        return code
    blank = [key for group in chosen for key in GROUP_INPUTS.get(group, ()) if not values.get(key)]
    if blank:
        say("这几家上游的密钥空着，它们的模型还用不了（以前登记过的照用）：{}。填进 .env 再 up 一次".format("、".join(blank)))
    if not args.skip_identity:
        for note in unregistered(values):
            say(note)
    return 0


def start(docker, services, timeout):
    """拉镜像、建容器、启动，等到常驻服务全部健康、一次性任务全部以 0 退出；返回退出码。ops/scripts/deploy_services.py 起 9 个服务也用它。"""
    say("拉镜像、建容器（第一次要下载镜像，不算在时限里）")
    attempt = docker.pulling(docker.compose + ["up", "--no-start", "--quiet-pull"])
    if attempt.code != 0:
        return _not_up(docker, "拉镜像或建容器没有成功", attempt, docker.rows(services))

    say("启动 {} 个服务，最多等 {} 秒".format(len(services), timeout))
    deadline, tries, shown, attempt = time.monotonic() + timeout, 0, set(), Result(None, "", "")
    while True:
        if attempt.code != 0:
            # 慢机器上依赖的健康检查次数可能先用完，Compose 就放弃了；时限内再叫它两次，它会接着往下起。
            tries += 1
            attempt = docker.run(docker.compose + ["up", "-d", "--quiet-pull"], timeout=max(1, deadline - time.monotonic()))
        rows = docker.rows(services)
        for row in rows:
            if (row.good or row.failed) and row not in shown:
                shown.add(row)
                say("  " + _describe(row))
        if attempt.code == 0 and all(row.good for row in rows):
            say("全部就绪")
            return 0
        if any(row.failed for row in rows):
            return _not_up(docker, "有服务失败", attempt, rows)
        if time.monotonic() >= deadline:
            return _not_up(docker, "{} 秒内没有全部就绪".format(timeout), attempt, rows)
        if attempt.code != 0 and tries >= 3:
            return _not_up(docker, "docker compose up 连续 {} 次没有成功：{}".format(tries, docker.last_line(attempt.err)), attempt, rows)
        time.sleep(POLL_SECONDS)


def _not_up(docker, reason, attempt, rows):
    """报出哪些服务没起来，日志留在私有文件里（遮掉参数文件的私有值），返回退出码 4。"""
    bad = [row for row in rows if not row.good]
    say("没有起来：" + reason)
    if any(text in attempt.err for text in ("address already in use", "port is already allocated")):
        say("  要用的端口被别的程序占着。停掉它，或者照 README.adjust.md 的“换 IP、端口或域名”换一个端口，再重跑")
    parts = ["== docker compose", attempt.out, attempt.err]
    for row in bad:
        text = _describe(row)
        if row.kind:
            logs = docker.run(docker.compose + ["logs", "--no-color", "--no-log-prefix", "--tail", "200", row.service], timeout=60)
            parts += ["== " + row.service, logs.out, logs.err]
            if row.failed and row.kind == "once":  # 一次性任务停下之前说的最后一句就是原因
                text += "：" + docker.last_line(logs.err or logs.out)
        say("  " + text)
    path = docker.directory / "last-up-failure.log"
    write_private(path, docker.mask("\n".join(parts) + "\n"))
    say("各服务的日志：{}".format(path))
    return 4


def command_status(args, directory):
    values = load_server(directory)
    check_offline(directory)
    docker = Docker(directory, values)
    platform, offset = docker.preflight()
    enabled = docker.services()
    check_imported(directory, values, enabled)
    rows = docker.rows(enabled)
    images = compose_images((directory / "compose.yaml").read_text(encoding="utf-8"))
    locked, loaded = read_lock(directory / "images.lock"), _loaded(directory)
    problems, services = [], []
    for row in rows:
        image, matches = images[row.service], None
        if not row.good:
            problems.append(_describe(row))
        if row.image and not (image.variable and values.get(image.variable)):  # 换成自己的镜像的不比对
            accepted = image_ids(locked, image.name, platform)
            matches = row.image in accepted or (loaded.get(image.name, {}).get("id") == row.image
                                                and loaded[image.name]["config"] in accepted)
            if not accepted:
                problems.append("{}：images.lock 里没有 {} 在 {} 上的记录，先跑 lock_images.py".format(row.service, image.name, platform))
            elif not matches:
                problems.append("{}：实际镜像与 images.lock 不一致".format(row.service))
        services.append(collections.OrderedDict((
            ("name", row.service), ("kind", row.kind), ("state", row.state), ("health", row.health), ("ok", row.good),
            ("image", image.name), ("image_locked", matches))))
    skewed = abs(offset) >= MAX_CLOCK_OFFSET_SECONDS
    if skewed:
        problems.append("Docker 主机与本机的时钟差了 {} 秒".format(int(abs(offset))))
    code = (4 if any(not row.good for row in rows) else 3 if skewed
            else 5 if any(service["image_locked"] is False for service in services) else 0)
    notes = unregistered(values)  # 只提醒，不算问题
    if args.json:
        say(json.dumps(collections.OrderedDict((
            ("ok", code == 0), ("platform", platform), ("clock_offset_seconds", round(offset, 1)), ("services", services),
            ("problems", problems), ("notes", notes))), ensure_ascii=False, indent=2))
        return code
    for row in rows:
        say(_describe(row))
    say("时钟差：{} 秒".format(round(offset, 1)))
    for problem in problems:
        say("问题：" + problem)
    for note in notes:
        say("提醒：" + note)
    say("正常" if code == 0 else "有 {} 处问题".format(len(problems)))
    return code


def command_down(args, directory):
    docker = Docker(directory, load_server(directory))
    docker.must(docker.compose + ["down"], "停容器", timeout=600)
    say("容器已停并移除；数据目录没有动")
    return 0


# ---------------------------------------------------------------- env-file、provision

def _same_database(path, name, number):
    """同一目录里别的环境用了同一个 Redis 逻辑库号时，返回那份文件的名字。"""
    for other in sorted(path.parent.glob("*.env")):
        if other.name == path.name or other.is_symlink() or not other.is_file():
            continue
        try:
            values = parse_environment(other.read_text(encoding="utf-8"))
        except (ProvisionError, OSError, UnicodeDecodeError):
            continue
        if values.get("GITHUB_NACOS_NAMESPACE", name) != name and values.get("GITHUB_REDIS_DATABASE") == number:
            return other.name
    return ""


def command_env_file(args, directory):
    environment_names(args.env)
    server = load_server(directory)
    path = Path(args.out) if args.out else directory / "env" / (args.env + ".env")
    text = private_text(path) if path.exists() or path.is_symlink() else None
    existing, kept = without_closed_groups(parse_environment(text, path.name) if text else {}, server)
    derived = derived_values(args.env, server)
    check_taken_over(existing, server, derived)
    settings = parse_settings(args.set, OWN_KEYS + EXTERNAL_KEYS)
    home = args.env == server["MW_HOME_ENV"]
    if not home and not (settings.get("GITHUB_REDIS_DATABASE") or existing.get("GITHUB_REDIS_DATABASE")):
        raise ProvisionError("{} 不是这台机器的主环境，要给它单独的 Redis 逻辑库号：--set GITHUB_REDIS_DATABASE=<号>".format(args.env))
    values, report = build_environment(args.env, existing, derived, settings, "0" if home else "")
    other = _same_database(path, args.env, values["GITHUB_REDIS_DATABASE"])
    if other:
        raise ProvisionError("GITHUB_REDIS_DATABASE 与 {} 相同，两个环境会读写同一份缓存；换一个号".format(other))
    changed = write_private(path, environment_text(args.env, values, text))
    for line in report_lines(path, text is None, changed, report, kept):
        say(line)
    return 0


def _in_container(docker, title, service, command, text, mask):
    # 以 root 执行：broker 镜像的缺省用户不是 root，init/ 的权限收得紧或在 NAS 上时，读不到绑进来的脚本。
    result = docker.run(docker.compose + ["exec", "--user", "0:0", "-T", service] + command, text=text, timeout=900)
    if result.code != 0:
        path = docker.directory / "last-provision-failure.log"
        write_private(path, mask(result.out + "\n" + result.err))
        raise ProvisionError("{} 没有成功（{}），细节：{}".format(
            title, "超时" if result.code is None else "退出码 {}".format(result.code), path), 1)
    for line in mask(result.out).splitlines():
        if line.strip():
            say("{}：{}".format(title, line.strip()))


def command_provision(args, directory):
    names = derived_names(args.env)
    server = load_server(directory)
    path = Path(args.env_file) if args.env_file else directory / "env" / (args.env + ".env")
    values = read_environment(path, args.env)
    # 拿着另一台机器或旧地址的参数文件，账号会建到这里、服务却连去别处。
    stale = [key for key, value in derived_values(args.env, server).items() if values.get(key, "") != value]
    if stale:
        raise ProvisionError("环境参数文件与 .env 对不上（{}），先跑 bootstrap.py env-file --env {}".format("、".join(stale), args.env))
    sql, state, mask = postgres_sql(args.env, values), rocketmq_lines(args.env, values), masker(server, values)
    if args.dry_run:
        for database in names["databases"]:
            say("会核对：数据库与同名角色 " + database)
        for row in rocketmq_state(args.env, values):
            say("会核对：RocketMQ " + " ".join(row[:2] if row[0] == "user" else row))
    else:
        docker = Docker(directory, server)
        _in_container(docker, "PostgreSQL", "postgres",
                      ["psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "postgres"], sql, mask)
        _in_container(docker, "RocketMQ", "rocketmq-broker", ["sh", "/fleet-init/rocketmq/apply.sh"], state, mask)
    changes = provision_nacos(args.env, values, dry_run=args.dry_run, say=lambda text: say("Nacos：" + mask(text)))
    say("{}：Nacos {}{} 处".format(args.env, "会改动 " if args.dry_run else "改动了 ", changes))
    return 0


# ---------------------------------------------------------------- check

# (可选分组, 叫什么, 核对它的命令)。核心服务的不写分组，总要核对。有初始化任务的借它再起一个临时容器，没有的在服务的容器里跑；
# 读绑进来的脚本要用 root。以 @ 开头的是这个目录里的脚本：容器没有挂它，就把内容当参数带进去。
CHECKS = (
    ("", "数据库", ("run", "--rm", "-T", "--no-deps", "--entrypoint", "sh", "postgres-init", "/fleet-init/postgres/check.sh")),
    ("", "Redis", ("exec", "-T", "redis", "sh", "-c", "@init/redis/check.sh")),
    ("", "消息队列", ("run", "--rm", "-T", "--no-deps", "--entrypoint", "sh", "rocketmq-init", "/fleet-init/rocketmq/check.sh")),
    ("vector", "向量库", ("exec", "-T", "qdrant", "bash", "-c", "@init/qdrant/check.sh")),
    ("console", "消息队列控制台", ("exec", "-T", "rocketmq-dashboard", "bash", "-c", "@init/console/check.sh")),
    ("graph", "图库", ("exec", "--user", "0:0", "-T", "neo4j", "sh", "/fleet-init/neo4j/check.sh")),
    ("storage", "对象存储", ("run", "--rm", "-T", "--no-deps", "rustfs-init", "check")),
    ("monitoring", "日志库", ("run", "--rm", "-T", "--no-deps", "elasticsearch-init", "check")),
    # 借它的镜像里的 curl，换掉入口跑另一个脚本。
    ("monitoring", "监控", ("run", "--rm", "-T", "--no-deps", "--entrypoint", "sh", "elasticsearch-init",
                            "/fleet-init/observability/check.sh")),
    ("ai", "模型网关", ("run", "--rm", "-T", "--no-deps", "litellm-init", "check")),
)


def command_check(args, directory):
    """容器健康只说明它活着。这里给核心服务与开了的分组各做一次真实读写，模型网关是把登记了的模型各真调一次，再确认越权的、
    没登录的都被拒绝；一项没过不挡后面的。Nacos、Keycloak、OpenBao 在安装的各步里真的写过、读回过，这里不重复。"""
    values = load_server(directory)
    check_offline(directory)
    chosen = {"", *chosen_groups(values.get("MW_PROFILES", ""))}
    docker, details = Docker(directory, values), []
    docker.preflight()
    for title, command in [(title, command) for group, title, command in CHECKS if group in chosen]:
        words = [(directory / word[1:]).read_text(encoding="utf-8") if word.startswith("@") else word for word in command]
        result = docker.run(docker.compose + words, timeout=300)
        if result.code == 0:
            say("{}：{}".format(title, docker.last_line(result.out)))
            continue
        say("{}：没有通过，{}".format(title, "300 秒没有做完" if result.code is None else docker.last_line(result.err)))
        details += ["== " + title, result.out, result.err]
    if not details:
        return 0
    path = directory / "last-check-failure.log"
    write_private(path, docker.mask("\n".join(details) + "\n"))
    say("细节：{}".format(path))
    return 1


# ---------------------------------------------------------------- 离线镜像

def _by_image(directory):
    """compose.yaml 里的镜像按 仓库:版本 归到一起：{名字: (摘要, [Image, …])}。"""
    found = collections.OrderedDict()
    for image in compose_images((directory / "compose.yaml").read_text(encoding="utf-8")).values():
        found.setdefault(image.name, (image.digest, []))[1].append(image)
    return found


def archive_name(name):
    return re.sub(r"[^A-Za-z0-9._-]+", "_", name) + ".tar"


def short_name(name):
    """docker.io/library/postgres:18.7 与 postgres:18.7 是同一个名字。"""
    return re.sub(r"^docker\.io/(library/)?", "", name)


def _member_key(name):
    """包里一个成员解开以后落在哪：./a、/a、b/../a 都是 a。"""
    return posixpath.normpath("/" + name).lstrip("/")


def _plain(value):
    """空串、空表、0、false 与没有这一项，在镜像配置和 Docker 的几种输出里是一回事：去掉了再比。"""
    if isinstance(value, dict):
        return {key: _plain(item) for key, item in value.items() if item not in (None, "", [], 0)} or None
    return value or None


# 清单、索引与镜像配置都是小 JSON；层可以有几个 G，不往内存里读。
_DOCUMENT_LIMIT = 8 * 1024 * 1024

# 镜像配置的 config 里定下“跑什么”的项；文件系统由 rootfs 里各层的摘要定。
_RUN_KEYS = ("User", "Env", "Entrypoint", "Cmd", "WorkingDir", "Healthcheck", "Shell", "StopSignal", "Volumes", "ExposedPorts",
             "Labels", "OnBuild")

# tags、configs：manifest.json 里的标签与它指向的镜像配置的摘要；config：那份镜像配置的内容。
# indexed、named：index.json 一路指到的镜像配置的摘要与它挂的名字；包里没有 index.json（Docker 25 以前）时 indexed 是 None。
_Archive = collections.namedtuple("_Archive", "tags configs config indexed named")


# index.json 里一个条目的注解。前两个是 containerd 导入时给镜像挂名字用的，第三个是构建证明指向它所证明的清单用的。
_NAME, _REF_NAME, _SUBJECT = "io.containerd.image.name", "org.opencontainers.image.ref.name", "io.containerd.manifest.subject"


def _entry_names(annotations):
    """index.json 的一个条目导入时会挂上的名字。containerd 的导入认 io.containerd.image.name，没有它时拿
    org.opencontainers.image.ref.name 当名字；以 io.containerd.image.name. 开头的附加名字也算上。"""
    names = [value for key, value in annotations.items() if key == _NAME or key.startswith(_NAME + ".")]
    if _NAME not in annotations and _REF_NAME in annotations:
        names.append(annotations[_REF_NAME])
    return {short_name(name) for name in names}


def _is_evidence(blob, descriptor, images):
    """index.json 的这个条目是不是包里镜像的构建证明。Docker 28 起 containerd 镜像存储带 --platform 存包时，会把镜像的
    构建证明跟在它后面：用 io.containerd.manifest.subject 指着那份镜像清单，不带名字，不写平台。

    只认这样的：指着的是这个包里核对到的镜像清单（images 的键），导入时挂不上名字，条目和它的配置都没写能跑的平台。
    按它做不了什么来认，不按它长什么样：各家构建工具的证明格式不一样。"""
    annotations, platform = descriptor.get("annotations") or {}, descriptor.get("platform") or {}
    if annotations.get(_SUBJECT) not in images or _entry_names(annotations):
        return False
    document = blob(descriptor["digest"])
    if document is None or "manifests" in document:
        return False
    reference = (document.get("config") or {}).get("digest")
    config = blob(reference) if reference else None
    declared = [platform] + ([config] if isinstance(config, dict) else [])
    return all(found.get(key) in (None, "", "unknown") for found in declared for key in ("os", "architecture"))


def _indexed_images(blob, descriptors, depth=0):
    """index.json 的这些条目一路指到的镜像：{清单的摘要: 镜像配置的摘要}。blob(摘要) 给出包里那份 JSON，包里没有时是 None。"""
    found = {}
    for descriptor in descriptors:
        platform = descriptor.get("platform") or {}
        if depth and platform.get("os") == "unknown" and platform.get("architecture") == "unknown":
            continue  # 多架构索引里的构建证明：没有哪台机器按这个平台起容器。index.json 自己的条目不跳过。
        document = blob(descriptor["digest"])
        if document is None:
            if not depth:
                raise KeyError(descriptor["digest"])  # index.json 直接指着的内容必须在包里
            continue  # 多架构索引里别的平台：存包时没有带上，导入后也用不了
        if "manifests" in document:
            if depth:
                raise ValueError(descriptor["digest"])  # docker save 最多套一层索引
            found.update(_indexed_images(blob, document["manifests"], depth + 1))
        else:
            found[descriptor["digest"]] = document["config"]["digest"]
    return found


def _archive_contents(path):
    """docker save 的包里有什么。摘要都按包里的内容重算，只读不解包。

    经典存储的 docker load 只看 manifest.json；containerd 镜像存储的（Docker 29 起全新安装的缺省）看 index.json。
    两份都读出来：只核对前一份，包就能让它指着锁定的镜像、让 index.json 指着别的。"""
    try:
        with tarfile.open(str(path)) as archive:
            members = collections.defaultdict(list)
            for member in archive.getmembers():
                members[_member_key(member.name)].append(member)

            def read(name):
                """包里这个位置上的文件，没有时是 None。同一个位置出现两次，或者路径上有不是目录的成员（比如链接），
                解开以后是哪一份由解包的实现定：不认。"""
                parts = _member_key(name).split("/")
                for depth in range(1, len(parts)):
                    if any(not member.isdir() for member in members.get("/".join(parts[:depth]), ())):
                        raise ValueError(name)
                found = members.get("/".join(parts))
                if not found:
                    return None
                if len(found) != 1 or not found[0].isfile() or found[0].size > _DOCUMENT_LIMIT:
                    raise ValueError(name)
                return archive.extractfile(found[0]).read()

            def blob(reference):
                """按摘要指着的一份 JSON，包里没有时是 None；内容与摘要对不上就不认。"""
                value = reference[len("sha256:"):] if reference.startswith("sha256:") else ""
                if not re.fullmatch(r"[0-9a-f]{64}", value):
                    raise ValueError(reference)
                data = read("blobs/sha256/" + value)
                if data is None:
                    return None
                if hashlib.sha256(data).hexdigest() != value:
                    raise ValueError(reference)
                return json.loads(data.decode("utf-8"))

            entries = json.loads(read("manifest.json").decode("utf-8"))
            tags = {tag for entry in entries for tag in entry.get("RepoTags") or ()}
            texts = [read(entry["Config"]) for entry in entries]
            configs = {"sha256:" + hashlib.sha256(text).hexdigest() for text in texts}
            config = json.loads(texts[0].decode("utf-8")) if len(entries) == 1 else None
            index, indexed, named = read("index.json"), None, set()
            if index is not None:
                top = json.loads(index.decode("utf-8"))["manifests"]

                def claims(entry):
                    return _SUBJECT in (entry.get("annotations") or {})
                images = _indexed_images(blob, [entry for entry in top if not claims(entry)])
                # 自称构建证明、其实不是的，照镜像核对：它的配置不会是锁定的那一份。
                images.update(_indexed_images(blob, [entry for entry in top if claims(entry) and not _is_evidence(blob, entry, images)]))
                indexed = set(images.values())
                named = set().union(*[_entry_names(entry.get("annotations") or {}) for entry in top])
            if not all(isinstance(tag, str) for tag in tags) or (config is not None and not (
                    isinstance(config["rootfs"]["diff_ids"], list) and isinstance(config.get("config") or {}, dict))):
                raise TypeError(path)
    except (OSError, EOFError, KeyError, TypeError, ValueError, AttributeError, tarfile.TarError):
        raise ProvisionError("{} 不是 docker save 出来的镜像包（缺文件、同一个位置有两份，或者内容与摘要对不上）".format(path), 1) from None
    if len(entries) != 1:
        # 包里带着第二个镜像时，标签可以指着没锁定的那一个：只认恰好一个镜像的包。
        raise ProvisionError("{} 里不是恰好一个镜像（有 {} 个）".format(path, len(entries)), 1)
    return _Archive(tags, configs, config, indexed, named)


def _index_agrees(contents, name, expected, locked):
    """index.json 指着的也只是这个镜像：目标平台的那份在里面，别的平台只能是 images.lock 登记过的，挂的名字只能是这一个。

    没有 index.json 的包不用看。containerd 镜像存储的 docker save 在 28 以前不能指定平台，会把本机存着的平台都存进去，
    所以登记过的别的平台可以带着。跟在镜像后面的构建证明不算镜像（见 _is_evidence），不在 indexed 里。"""
    if contents.indexed is None:
        return True
    allowed = {row["config"] for row in ((locked.get(name) or {}).get("platforms") or {}).values()}
    return expected in contents.indexed and contents.indexed <= allowed and contents.named <= {name}


def loaded_identity(docker, name, config):
    """docker load 之后再读一次这个标签下的镜像，返回它的镜像 ID；与包里核对过的镜像配置对不上就报错。

    两种镜像存储显示的镜像 ID 不一样（配置的摘要，或者清单、索引的摘要），跨存储导入时还会新生成清单，所以不比 ID，
    比内容：各层的摘要定下文件系统，平台与 config 里的各项定下跑什么。"""
    text = docker.must(docker.command + ["image", "inspect", "--format", "{{json .}}", name], "读回 {} ".format(name))
    try:
        shown = json.loads(text)
        ours, theirs = config.get("config") or {}, shown.get("Config") or {}
        different = [] if _plain(config["rootfs"]["diff_ids"]) == _plain((shown.get("RootFS") or {}).get("Layers")) else ["RootFS.Layers"]
        different += [key for key in ("Os", "Architecture") if _plain(config.get(key.lower())) != _plain(shown.get(key))]
        different += ["Config." + key for key in _RUN_KEYS if _plain(ours.get(key)) != _plain(theirs.get(key))]
        identity = shown["Id"]
    except (ValueError, KeyError, TypeError, AttributeError):
        raise ProvisionError("读回 {} 得到的不是镜像信息".format(name), 1) from None
    if different or not isinstance(identity, str) or not identity:
        raise ProvisionError("导入后 {} 这个标签下的镜像与包里核对过的不一样（{}）".format(name, "、".join(different) or "Id"), 1)
    return identity


def _locked_config(locked, name, platform):
    found = ((locked.get(name) or {}).get("platforms") or {}).get(platform)
    if not found:
        raise ProvisionError("images.lock 里没有 {} 在 {} 上的记录，先跑 lock_images.py".format(name, platform))
    return found["config"]


def _loaded(directory):
    """images load 记下的镜像 ID。containerd 存储导入后按新生成的清单算 ID，锁文件里查不到，靠这份对上。"""
    path = directory / "images" / "loaded.json"
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}


def command_images_list(args, directory):
    for name, (digest, images) in _by_image(directory).items():
        say("{}@{}（{}）".format(name, digest, "、".join(image.service for image in images)))
    return 0


def write_archive(docker, name, platform, archive):
    """docker save 一个标签下的镜像，返回包里有什么。"""
    # 新的 Docker 本机可能存着几个平台，要指明存哪个；28 以前没有这个开关，也只会存着一个。
    # 走标准输出，不用 --output：MW_DOCKER 带 sudo 时它写出的文件归 root，下面就读不了。
    for options in (["--platform", platform], []):
        with archive.open("wb") as stream:
            saved = docker.run(docker.command + ["save"] + options + [name], out=stream)
        if saved.code == 0:
            return _archive_contents(archive)
    raise ProvisionError("保存 {} 没有成功：{}".format(name, docker.last_line(saved.err)), 1)


def save_image(docker, name, digest, locked, platform, archive):
    """按摘要拉一个镜像、存成包，再核对存下来的就是锁定的那一个。ops/scripts/offline_images.py 存服务的镜像也用它。"""
    expected, pinned = _locked_config(locked, name, platform), name.rpartition(":")[0] + "@" + digest
    docker.pull(pinned, platform, name)
    # 按摘要拉下来的镜像没有标签，打上版本标签，导入后才能按名字用。
    docker.must(docker.command + ["tag", pinned, name], "给 {} 打标签".format(name))
    contents = write_archive(docker, name, platform, archive)
    if expected not in contents.configs:
        raise ProvisionError("{} 存下来的不是 images.lock 锁定的 {} 镜像".format(name, platform), 1)
    if not _index_agrees(contents, name, expected, locked):
        raise ProvisionError("{0} 存下来的包里，index.json 指着的不只是 images.lock 锁定的这一个镜像：本机还存着它没登记的平台，"
                             "或者同名的别的镜像。docker image rm {0} 后再存一次".format(name), 1)
    say("{}：已保存 {}".format(name, archive.name))


def checked_archive(archive, name, locked, platform):
    """核对一个包里恰好就是锁定的那个镜像，manifest.json 与 index.json 两份都看。返回 (镜像配置, 它的摘要)。"""
    expected, contents = _locked_config(locked, name, platform), _archive_contents(archive)
    if (contents.configs != {expected} or {short_name(tag) for tag in contents.tags} != {name}
            or not _index_agrees(contents, name, expected, locked)):
        raise ProvisionError("{} 的内容不是 images.lock 锁定的 {}（{}），没有导入".format(archive.name, name, platform), 1)
    return contents.config, expected


def command_images_save(args, directory):
    """在能上网的机器上把全部镜像存成包。没有 .env 也能跑。"""
    path = directory / ".env"
    docker = Docker(directory, parse_server_env(private_text(path)) if path.is_file() else {})
    platform, locked, out = args.platform or docker.preflight()[0], read_lock(directory / "images.lock"), Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    for name, (digest, _) in _by_image(directory).items():
        if digest in ("", PLACEHOLDER):
            raise ProvisionError("compose.yaml 里 {} 还没有锁定摘要，先跑 lock_images.py".format(name))
        save_image(docker, name, digest, locked, platform, out / archive_name(name))
    write_private(out / "images.lock", (directory / "images.lock").read_text(encoding="utf-8"), 0o644)
    say("{} 的镜像都在 {}，整个目录拷到目标机器，再跑 images load --from".format(platform, out))
    return 0


def command_images_load(args, directory):
    """在不能上网的机器上导入：缺哪些包一次说全，按 images.lock 核对过全部的包才开始 docker load，读回标签下的镜像确实是
    核对过的那一个，最后让 Compose 按标签用、不去拉取。"""
    values, source = load_server(directory), Path(args.source).resolve()
    docker = Docker(directory, values, offline=False)  # 旧的 compose.images.yaml 可能已经对不上，这里不用它
    platform, locked, enabled = docker.preflight()[0], read_lock(directory / "images.lock"), set(docker.services())
    present, missing = [], []
    for name, (_, images) in _by_image(directory).items():
        used = [image for image in images if not (image.variable and values.get(image.variable))]
        archive = source / archive_name(name)
        if archive.is_file():
            present.append((name, used, archive))
        elif any(image.service in enabled for image in used):
            missing.append(archive.name)
    if missing:
        raise ProvisionError("{} 里缺这几个包，一个都没有导入：{}".format(source, "、".join(missing)))
    loaded, override = collections.OrderedDict(), []
    checked = [(name, used, archive) + checked_archive(archive, name, locked, platform) for name, used, archive in present]
    for name, used, archive, config, expected in checked:
        docker.must(docker.command + ["load", "--input", str(archive)], "导入 {} ".format(name))
        try:
            loaded[name] = {"id": loaded_identity(docker, name, config), "config": expected}
        except ProvisionError as error:
            # 标签已经被 docker load 动过，却确认不了它指着核对过的镜像：关掉离线开关，up 就不会按标签用它。
            for stale in (directory / OFFLINE, directory / "images" / "loaded.json"):
                stale.unlink(missing_ok=True)
            raise ProvisionError("{}。已撤掉 {} 与 images/loaded.json，up 不会按标签用导入的镜像；docker image rm {} 后再导入一次，"
                                 "还是这样就不要用这份包".format(error, OFFLINE, name), error.code) from None
        override += [(image.service, name) for image in used]
        say("{}：已核对并导入".format(name))
    write_private(directory / "images" / "loaded.json", json.dumps(loaded, indent=2) + "\n")
    lines = ["# bootstrap.py images load 生成：这些镜像已按 images.lock 核对并导入，按版本标签用，不去拉取。",
             "# 要改回在线拉取，删掉这个文件再跑 up。", "services:"]
    for service, name in override:
        lines += ["  {}:".format(service), "    image: " + json.dumps(name), "    pull_policy: never"]
    write_private(directory / OFFLINE, "\n".join(lines) + "\n", 0o644)
    say("{} 已写好，up 会用导入的镜像".format(OFFLINE))
    return 0


# ---------------------------------------------------------------- 命令行

def _seconds(text):
    value = int(text)
    if value <= 0:
        raise ValueError(text)
    return value


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True, metavar="命令")

    init = commands.add_parser("init", help="生成 .env：随机生成私有值；已有的值不动，只补新增的键",
                               description="生成 .env。第一次要给前三个参数；.env 已经在时都可以省，以它为准，给了又不同就拒绝。")
    init.add_argument("--host-type", choices=HOST_TYPES)
    init.add_argument("--advertise-host", metavar="主机", help="服务与别的机器访问这台机器用的主机名或 IPv4 地址")
    init.add_argument("--public-host", metavar="域名", help="浏览器打开这台机器用的域名，不能是 IP；不给就和 --advertise-host 相同")
    init.add_argument("--env", metavar="主环境", help="这台机器的主环境名，OpenBao 的信任域跟它走")
    init.add_argument("--data-root", metavar="目录", help="数据根目录，绝对路径；不给就用样例里的")
    init.add_argument("--profiles", metavar="分组", help="启用的可选分组，逗号分隔：{}；all 是全部".format("、".join(GROUPS)))
    init.set_defaults(run=command_init)

    up = commands.add_parser("up", help="启动，等到常驻服务全部健康、一次性任务全部以 0 退出")
    up.add_argument("--timeout", type=_seconds, metavar="秒", help="缺省取 .env 的 MW_START_TIMEOUT_SECONDS")
    up.add_argument("--skip-identity", action="store_true", help="先不带登记过的证书代理，已经在跑的不动；重新登记它们之前用")
    up.set_defaults(run=command_up)

    status = commands.add_parser("status", help="各服务的状态、实际镜像与 images.lock 是否一致、时钟差")
    status.add_argument("--json", action="store_true")
    status.set_defaults(run=command_status)

    commands.add_parser("check", help="给核心服务与开了的分组各做一次真实读写（模型网关是真的调一次模型），再确认越权的都被拒绝；要先 up").set_defaults(
        run=command_check)

    env_file = commands.add_parser("env-file", help="生成或刷新一个环境的参数文件")
    env_file.add_argument("--env", required=True, metavar="环境名")
    env_file.add_argument("--out", metavar="文件", help="缺省 env/<环境名>.env")
    env_file.add_argument("--set", action="append", metavar="键=值", help="可重复；真实密钥直接写进文件，别放命令行")
    env_file.set_defaults(run=command_env_file)

    provision = commands.add_parser("provision", help="建库与角色、RocketMQ 主题与账号、Nacos 命名空间与应用账号；可重复执行")
    provision.add_argument("--env", required=True, metavar="环境名")
    provision.add_argument("--env-file", metavar="文件", help="缺省 env/<环境名>.env")
    provision.add_argument("--dry-run", action="store_true", help="不改动，只列出会核对或新建什么")
    provision.set_defaults(run=command_provision)

    images = commands.add_parser("images", help="离线镜像：列出、保存、导入").add_subparsers(
        dest="action", required=True, metavar="动作")
    images.add_parser("list", help="compose.yaml 用到的镜像").set_defaults(run=command_images_list)
    save = images.add_parser("save", help="在能上网的机器上存成包")
    save.add_argument("--out", required=True, metavar="目录")
    save.add_argument("--platform", metavar="平台", help="目标机器的平台，例如 linux/amd64；缺省与这台机器的 Docker 相同")
    save.set_defaults(run=command_images_save)
    load = images.add_parser("load", help="在目标机器上核对并导入")
    load.add_argument("--from", required=True, dest="source", metavar="目录")
    load.set_defaults(run=command_images_load)

    commands.add_parser("down", help="停掉并移除容器，不删数据").set_defaults(run=command_down)
    return parser


def main(arguments=None, directory=DIRECTORY):
    args = build_parser().parse_args(arguments)
    try:
        return args.run(args, directory)
    except ProvisionError as error:
        print("bootstrap.py：{}".format(error), file=sys.stderr)
        return error.code
    except OSError as error:
        print("bootstrap.py：读写不了 {}（{}）".format(error.filename, error.strerror), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
