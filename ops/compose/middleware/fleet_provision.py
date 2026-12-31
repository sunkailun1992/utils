"""置备一个环境：名字派生、环境参数文件、建库建角色、RocketMQ 期望状态、Nacos 命名空间与应用账号、服务进程的环境变量。

bootstrap.py（中间件主机上，只拷这个目录就能用）与 ops/scripts/provision_env.py（仓库检出里）共用，
所以只用标准库、不引用仓库里别的模块，Python 3.8 起可用。环境名规则与 ops/scripts/fleet_environment.py 相同，
环境参数文件的读法与 ops/scripts/start_service.py 相同，两处都由 ops/tests/test_fleet_provision.py 核对。

私有值只出现在写出的文件、SQL 与请求体里；报错与进度只写名字、状态、键名与路径。
"""
import base64
import collections
import email.utils
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import string
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request


class ProvisionError(ValueError):
    """给操作者看的固定说明，不含任何值。code 是命令行的退出码：1 执行中失败，2 参数或参数文件有问题，3 前置检查不过。"""

    def __init__(self, message, code=2):
        super().__init__(message)
        self.code = code


# ---------------------------------------------------------------- 名字

SERVICES = ("gateway", "user", "message", "report", "ai", "ai-agent", "ai-memory", "rag", "mcp")
# gateway 不连业务库；ai-agent 的库只放 Seata AT 的 undo_log。
DATABASE_SERVICES = tuple(service for service in SERVICES if service != "gateway")
# 灰度标签，与 ops/nacos/DEFAULT_GROUP/canary.yaml 的 tag 相同（由 test_fleet_provision.py 核对）。
CANARY_TAG = "gray"

# 同时要当 Nacos 命名空间 ID、SPIFFE 信任域、Keycloak 域名、DNS 标签与 k8s 命名空间，取这几样的交集。
_NAME = re.compile(r"[a-z](?:[a-z0-9-]{0,30}[a-z0-9])?")


def environment_names(name):
    """环境名的三种写法：原样、连字符换下划线、全大写加下划线。"""
    if not isinstance(name, str) or not _NAME.fullmatch(name):
        raise ProvisionError("环境名须以小写字母开头，只含小写字母、数字与连字符，不以连字符结尾，最长 32 个字符")
    underscore = name.replace("-", "_")
    return {"FLEET_ENV": name, "FLEET_ENV_UNDERSCORE": underscore, "FLEET_ENV_UPPER": underscore.upper()}


def database_name(name, service):
    """业务库名 <下划线写法>_<服务>；各服务的 JDBC 地址在 Nacos 模板里按同一写法拼。"""
    return environment_names(name)["FLEET_ENV_UNDERSCORE"] + "_" + service.replace("-", "_")


def derived_names(name):
    """该环境里各类资源的名字；几个环境共用一套中间件时靠这些名字分开。"""
    names = environment_names(name)
    underscore, upper = names["FLEET_ENV_UNDERSCORE"], names["FLEET_ENV_UPPER"]
    consumer_group = name + "-message-user-account-created"
    return collections.OrderedDict((
        ("environment", name),
        ("nacosNamespace", name),
        ("nacosUser", name + "-app"),
        ("nacosRole", name + "-app"),
        ("trustDomain", name),
        ("keycloakRealm", name),
        ("databases", [database_name(name, service) for service in DATABASE_SERVICES]),
        ("dubboGroup", upper + "_DUBBO"),
        ("rocketmqTopics", [name + "-user-account-created"]),
        ("rocketmqProducerGroups", [name + "-user-producer"]),
        # 正常实例一个，灰度实例一个（组名后缀由 utils 的 MqLaneSelector 加）。
        ("rocketmqConsumerGroups", [consumer_group, consumer_group + "-canary-" + CANARY_TAG]),
        ("rocketmqUsers", [name + "-user", name + "-message"]),
        ("seataTxGroup", underscore + "_tx_group"),
        ("qdrantCollection", underscore + "_rag"),
        ("requestLogIndex", underscore + "_request_log"),
    ))


# ---------------------------------------------------------------- 中间件的可选分组

# 服务器参数文件的 MW_PROFILES 里能写的，bootstrap.py 按这个顺序交给 Compose。
GROUPS = ("vector", "console", "graph", "storage", "monitoring", "kibana", "ai", "engine", "web")
# 其中容器在服务目录（ops/compose/services）里的：分组 -> 它的证书代理登记成哪个名字，空串是没有代理。中间件的编排里没有它们，
# 不交给它的 Compose。
SERVICE_GROUPS = {"engine": "rag-engine", "web": ""}
# 分组 -> 它离不开的分组。
GROUP_NEEDS = {"kibana": ("monitoring",), "engine": ("vector", "graph", "ai")}
# 分组 -> 只有哪个平台的镜像。没列出来的，amd64 与 arm64 都有。
GROUP_PLATFORMS = {"engine": "linux/amd64"}


def chosen_groups(text):
    """把 MW_PROFILES 的写法展开，all 是全部。认不出的在这里报错：Compose 对它一声不吭，只起核心服务。"""
    names = {name.strip() for name in text.split(",")} - {""}
    unknown = sorted(names - set(GROUPS) - {"all"})
    if unknown:
        raise ProvisionError("不认识的可选分组：{}。MW_PROFILES 能写 {}，用逗号分隔，或者写 all 表示全部".format(
            "、".join(unknown), "、".join(GROUPS)))
    chosen = [group for group in GROUPS if "all" in names or group in names]
    for group in chosen:
        missing = [name for name in GROUP_NEEDS.get(group, ()) if name not in chosen]
        if missing:
            raise ProvisionError("可选分组 {} 要和 {} 一起开".format(group, "、".join(missing)))
    return chosen


# ---------------------------------------------------------------- 浏览器用的地址

def public_host(server):
    """浏览器打开这台机器用的主机名：Keycloak、对象存储与管理后台的地址都用它。没另外给，就是服务用的那个对外地址。"""
    return server.get("MW_PUBLIC_HOST") or server.get("MW_ADVERTISE_HOST", "")


def gateway_address(host):
    """没开分组 web 时，浏览器直接打开网关的地址；一键安装第一次替人填的就是它。浏览器发来的主机名一律是小写，Keycloak 逐字比对。"""
    return "http://{}:7100".format(host.lower())


# ---------------------------------------------------------------- 环境参数文件的逐键表
# 三类键（README 有同一张表）：派生键每次刷新；环境自己的账号与私有值首次生成、之后保留；外部输入首次写缺省、之后保留。
# ops/nacos/** 模板里的 ${GITHUB_*} 占位符都要在这三张表里，由 test_fleet_provision.py 核对。

# (键, 怎么由服务器参数文件拼出来, 没有服务器参数文件时的缺省, 说明)。{MW_*} 是服务器参数文件里的键，{E} 是环境名，
# {PUBLIC_HOST} 是浏览器用的主机名，见 public_host。
DERIVED = (
    ("GITHUB_NACOS_SERVER_ADDR", "{MW_ADVERTISE_HOST}:{MW_NACOS_PORT}", "",
     "Nacos 的 SDK 地址，主机:端口，不带协议；gRPC 端口固定是它加 1000"),
    ("GITHUB_NACOS_NAMESPACE", "{E}", "", "这份文件属于哪个环境，也就是 Nacos 命名空间 ID"),
    ("GITHUB_NACOS_ADMIN_USERNAME", "nacos", "nacos", "Nacos 管理员；只给运维脚本，不进任何服务"),
    ("GITHUB_NACOS_ADMIN_PASSWORD", "{MW_NACOS_ADMIN_PASSWORD}", "", "Nacos 管理员口令"),
    ("GITHUB_POSTGRESQL_HOST", "{MW_ADVERTISE_HOST}", "", "PostgreSQL 主机"),
    ("GITHUB_POSTGRESQL_PORT", "{MW_POSTGRES_PORT}", "5432", "PostgreSQL 端口"),
    ("GITHUB_REDIS_HOST", "{MW_ADVERTISE_HOST}", "", "Redis 主机"),
    ("GITHUB_REDIS_PORT", "{MW_REDIS_PORT}", "6379", "Redis 端口"),
    ("GITHUB_REDIS_PASSWORD", "{MW_REDIS_PASSWORD}", "", "Redis 口令；整个实例一个，各环境靠逻辑库号分开"),
    ("GITHUB_SEATA_HOST", "{MW_ADVERTISE_HOST}", "", "Seata Server 主机"),
    ("GITHUB_SEATA_PORT", "{MW_SEATA_PORT}", "7091", "Seata Server 给客户端连的端口"),
    ("GITHUB_ROCKETMQ_HOST", "{MW_ADVERTISE_HOST}", "", "RocketMQ NameServer 主机"),
    ("GITHUB_ROCKETMQ_PORT", "{MW_ROCKETMQ_NAMESRV_PORT}", "9876", "RocketMQ NameServer 端口"),
    ("GITHUB_QDRANT_HOST", "{MW_ADVERTISE_HOST}", "", "Qdrant 主机；没启用这个可选分组时也要有值，模板要用它拼地址"),
    ("GITHUB_QDRANT_PORT", "{MW_QDRANT_PORT}", "6333", "Qdrant 的 HTTP 端口"),
    ("GITHUB_KEYCLOAK_ISSUER_URI", "https://{PUBLIC_HOST}:{MW_KEYCLOAK_PORT}/realms/{E}", "",
     "Keycloak 签发地址；换地址后已签出去的令牌全部失效"),
    ("GITHUB_OPENBAO_URI", "https://{MW_ADVERTISE_HOST}:{MW_OPENBAO_PORT}", "", "OpenBao 的 https 基址"),
    ("GITHUB_RUSTFS_URL", "https://{PUBLIC_HOST}:{MW_RUSTFS_PORT}", "",
     "对象存储 RustFS 的地址，存储控制台许填它；没开分组 storage 就是空的"),
    ("GITHUB_AI_MODEL_CATALOG_URL", "http://{MW_ADVERTISE_HOST}:{MW_LITELLM_PORT}", "",
     "模型网关的地址，后台的模型目录从它读；没开分组 ai 就是空的"),
    ("GITHUB_AI_MODEL_CATALOG_KEY", "sk-{MW_LITELLM_CATALOG_SECRET}", "",
     "读模型目录的访问密钥，别的都做不了；只进 ai 的进程环境"),
    ("GITHUB_AI_MODEL_CONSOLE_URL", "http://{MW_ADVERTISE_HOST}:{MW_LITELLM_PORT}/ui", "",
     "模型网关网页界面的地址，后台的模型目录里点得过去"),
    ("GITHUB_OTLP_URL", "http://{MW_ADVERTISE_HOST}:{MW_OTLP_PORT}", "",
     "采集器的地址，服务把链路报到这里；没开分组 monitoring 就是空的"),
    ("GITHUB_OTLP_TOKEN", "{MW_OTLP_TOKEN}", "", "往采集器报链路时带的令牌；只进服务的进程环境"),
    ("GITHUB_NEO4J_URL", "bolt://{MW_ADVERTISE_HOST}:{MW_NEO4J_BOLT_PORT}", "",
     "图库的地址，RAG 引擎连它；没开分组 engine 就是空的"),
    ("GITHUB_NEO4J_PASSWORD", "{MW_NEO4J_PASSWORD}", "", "图库的口令，账号是 neo4j；只给 RAG 引擎"),
    ("GITHUB_RAG_ENGINE_MODEL_KEY", "sk-{MW_LITELLM_RAG_ENGINE_SECRET}", "", "RAG 引擎调模型网关的访问密钥；只给 RAG 引擎"),
    ("GITHUB_ADMIN_WEB_URL", "https://{PUBLIC_HOST}:{MW_WEB_PORT}", "", "管理后台的地址，浏览器打开它；没开分组 web 就是空的"),
)
# 跟着可选分组走的派生键：没开那个分组就是空的，也不提醒去填。
DERIVED_GROUPS = {"GITHUB_RUSTFS_URL": "storage", "GITHUB_AI_MODEL_CATALOG_URL": "ai", "GITHUB_AI_MODEL_CATALOG_KEY": "ai",
                  "GITHUB_AI_MODEL_CONSOLE_URL": "ai", "GITHUB_OTLP_URL": "monitoring", "GITHUB_OTLP_TOKEN": "monitoring",
                  "GITHUB_NEO4J_URL": "engine", "GITHUB_NEO4J_PASSWORD": "engine", "GITHUB_RAG_ENGINE_MODEL_KEY": "engine",
                  "GITHUB_ADMIN_WEB_URL": "web"}

# 可选分组 -> 开了它就由它给、不再由人填或随机生成的：(键, 怎么拼出来)。关掉以后照原来的来。
# {MW_*} 是服务器参数文件里的键，{GITHUB_*} 是跟着这个分组走的派生键。访问密钥与模型名要和 init/litellm/init.py 登记的对得上。
SUPPLIED = {"ai": (
    ("GITHUB_DEEPSEEK_API_KEY", "sk-{MW_LITELLM_AGENT_SECRET}"),
    ("GITHUB_DEEPSEEK_BASE_URL", "{GITHUB_AI_MODEL_CATALOG_URL}/v1"),
    ("GITHUB_DEEPSEEK_MODEL", "deepseek-v4-flash"),
    ("GITHUB_QWEN_API_KEY", "sk-{MW_LITELLM_AGENT_SECRET}"),
    ("GITHUB_QWEN_BASE_URL", "{GITHUB_AI_MODEL_CATALOG_URL}/v1"),
    ("GITHUB_QWEN_CHAT_MODEL", "qwen-plus"),
    ("GITHUB_RAG_QWEN_API_KEY", "sk-{MW_LITELLM_RAG_VECTOR_SECRET}"),
    ("GITHUB_RAG_QWEN_BASE_URL", "{GITHUB_AI_MODEL_CATALOG_URL}/v1"),
), "monitoring": (
    # 两头要一样：服务从 Nacos 的 actuator.yaml 拿到它来核对，Prometheus 抓指标时带着它。
    ("GITHUB_ACTUATOR_TOKEN", "{MW_ACTUATOR_TOKEN}"),
), "engine": (
    ("GITHUB_RAG_ENGINE_URL", "https://{MW_ADVERTISE_HOST}:{MW_RAG_ENGINE_PORT}"),
    # 引擎检索时稠密、稀疏两种向量都用，所以 rag 写入时两种都要写。
    ("GITHUB_RAG_HYBRID_WRITE_ENABLED", "true"),
    # 两头要一样：Prometheus 拿它向 Keycloak 取令牌，再去抓引擎。
    ("GITHUB_KEYCLOAK_PROMETHEUS_CLIENT_SECRET", "{MW_KEYCLOAK_PROMETHEUS_SECRET}"),
), "web": (
    # 浏览器只打开管理后台，接口与登录由它转给网关：网关对外的地址、允许的来源都是它。
    ("GITHUB_GATEWAY_PUBLIC_URL", "{GITHUB_ADMIN_WEB_URL}"),
    ("GITHUB_ADMIN_WEB_ORIGINS", "{GITHUB_ADMIN_WEB_URL}"),
)}
# 其中人填过就不能丢的 -> 开了分组以后，改填到服务器参数文件的哪个键。空串是没有地方可抄：要接着用手填的，就别开那个分组。
TAKEN_OVER = {"GITHUB_DEEPSEEK_API_KEY": "MW_DEEPSEEK_API_KEY", "GITHUB_DEEPSEEK_BASE_URL": "MW_DEEPSEEK_BASE_URL",
              "GITHUB_QWEN_API_KEY": "MW_QWEN_API_KEY", "GITHUB_QWEN_BASE_URL": "MW_QWEN_BASE_URL",
              "GITHUB_RAG_QWEN_API_KEY": "MW_QWEN_API_KEY", "GITHUB_RAG_QWEN_BASE_URL": "MW_QWEN_BASE_URL",
              "GITHUB_ACTUATOR_TOKEN": "MW_ACTUATOR_TOKEN", "GITHUB_RAG_ENGINE_URL": "",
              "GITHUB_GATEWAY_PUBLIC_URL": "", "GITHUB_ADMIN_WEB_ORIGINS": ""}

# (键, 怎么来, 说明)。name:<写法> 是账号名，{E} 环境名、{U} 下划线写法；random:<种类> 见 random_value。
OWN = (
    ("GITHUB_NACOS_USERNAME", "name:{E}-app", "Nacos 应用账号；读写本命名空间，对 FLEET_SECURITY 分组只读"),
    ("GITHUB_NACOS_PASSWORD", "random:password",
     "Nacos 应用账号口令；服务引导配置里带着这个环境的缺省口令时，要改成那个值"),
) + tuple(row for service in DATABASE_SERVICES for row in (
    ("GITHUB_POSTGRESQL_{}_USERNAME".format(service.replace("-", "_").upper()),
     "name:{U}_" + service.replace("-", "_"), service + " 的业务库角色，与库同名"),
    ("GITHUB_POSTGRESQL_{}_PASSWORD".format(service.replace("-", "_").upper()),
     "random:password", service + " 的业务库口令"),
)) + (
    ("GITHUB_ROCKETMQ_USER_ACCESS_KEY", "name:{E}-user", "user 的 RocketMQ 账号，只许发送"),
    ("GITHUB_ROCKETMQ_USER_SECRET_KEY", "random:password", "user 的 RocketMQ 口令"),
    ("GITHUB_ROCKETMQ_MESSAGE_ACCESS_KEY", "name:{E}-message", "message 的 RocketMQ 账号，只许订阅"),
    ("GITHUB_ROCKETMQ_MESSAGE_SECRET_KEY", "random:password", "message 的 RocketMQ 口令"),
    ("GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET", "random:password", "客户端 github-gateway 的密钥；只进 gateway 的进程环境"),
    ("GITHUB_KEYCLOAK_AI_CLIENT_SECRET", "random:password", "客户端 github-ai 的密钥；只进 ai 的进程环境"),
    ("GITHUB_KEYCLOAK_RAG_CLIENT_SECRET", "random:password", "客户端 github-rag 的密钥；只进 rag 的进程环境"),
    ("GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET", "random:password",
     "客户端 github-user-admin 的密钥；只进 user 的进程环境"),
    ("GITHUB_KEYCLOAK_PROMETHEUS_CLIENT_SECRET", "random:password",
     "客户端 github-prometheus 的密钥；只给 Keycloak 的 Terraform，不进服务。开了分组 engine 由它给"),
    ("GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET", "random:password",
     "客户端 github-openbao 的密钥；只给 Keycloak 与 OpenBao 的 Terraform，不进服务"),
    ("GITHUB_PERSONAL_CANARY_SIGNING_KEY", "random:base64url",
     "灰度路由凭据的签名密钥，32 字节的 base64url；9 个服务共用，渲染 DEFAULT_GROUP 必须有"),
    ("GITHUB_AI_STORAGE_ENCRYPTION_KEY", "random:base64",
     "存储控制台拿它加密存进数据库的存储凭据；只进 ai 的进程环境。换掉它，存过的凭据就解不开了"),
    ("GITHUB_RAG_OCR_KEY", "random:password", "RAG 引擎调文字识别（OCR）那个容器用的密钥；只给它们两个"),
)

# (键, 首次写入的值, 空着要不要提醒, 说明)
EXTERNAL = (
    ("GITHUB_GATEWAY_PUBLIC_URL", "", True,
     "网关对调用方公开的基址，http(s)://主机:端口；登录回调、mcp 与 ai-agent 登记的调用地址由它拼出。开了分组 web 由它给"),
    ("GITHUB_ADMIN_WEB_ORIGINS", "", True,
     "管理台的浏览器来源，写全协议、主机、端口，多个用逗号分隔，不能用通配符。开了分组 web 由它给"),
    ("GITHUB_REDIS_DATABASE", "", True, "Redis 逻辑库号；几个环境共用一个实例时各用不同的号"),
    ("GITHUB_MYBATIS_GRANT", "", True,
     "mybatis-mate 授权人；与授权码没给全时 service-env 让服务排除它的自动配置，增强能力不可用"),
    ("GITHUB_MYBATIS_LICENSE", "", True, "mybatis-mate 授权码"),
    ("GITHUB_GOOGLE_API_KEY", "", True, "Google 模型密钥，不经过模型网关；只进 ai-agent 的进程环境，不进 Nacos"),
    ("GITHUB_DEEPSEEK_API_KEY", "", True, "DeepSeek 密钥；只进 ai-agent 的进程环境，不进 Nacos。开了分组 ai 由它给"),
    ("GITHUB_QWEN_API_KEY", "", True, "通义千问密钥；只进 ai-agent 的进程环境，不进 Nacos。开了分组 ai 由它给"),
    ("GITHUB_RAG_QWEN_API_KEY", "", True, "嵌入模型密钥；只进 rag 的进程环境，不进 Nacos。开了分组 ai 由它给"),
    ("GITHUB_GOOGLE_CHAT_MODEL", "gemini-3.1-flash-lite", False, "Google 聊天模型 ID"),
    ("GITHUB_DEEPSEEK_MODEL", "deepseek-chat", False, "DeepSeek 模型 ID。开了分组 ai 由它给"),
    ("GITHUB_QWEN_CHAT_MODEL", "qwen-plus", False, "通义千问聊天模型 ID。开了分组 ai 由它给"),
    ("GITHUB_GOOGLE_BASE_URL", "", False, "Google 原生接口基址；空值用官方入口"),
    ("GITHUB_DEEPSEEK_BASE_URL", "https://api.deepseek.com", False, "DeepSeek 接口基址。开了分组 ai 由它给；走别的模型网关时改"),
    ("GITHUB_QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1", False,
     "通义千问的 OpenAI 兼容接口基址。开了分组 ai 由它给；走别的模型网关时改"),
    ("GITHUB_RAG_QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1", False,
     "嵌入模型的 OpenAI 兼容接口基址。开了分组 ai 由它给；走别的模型网关时改"),
    ("GITHUB_RAG_ENGINE_URL", "", False, "RAG 的 Python 引擎根地址；空值表示没有引擎。开了分组 engine 由它给"),
    ("GITHUB_RAG_DEFAULT_KNOWLEDGE_BASE", "general-knowledge", False, "缺省知识库编码"),
    ("GITHUB_RAG_HYBRID_WRITE_ENABLED", "false", False, "双写稠密与稀疏向量。开了分组 engine 由它给"),
    ("GITHUB_AI_STORAGE_ALLOWED_ORIGINS", "", False,
     "存储控制台另外许填的 S3 兼容存储地址，写全协议、主机、端口，多个用逗号分隔；本套 RustFS 的不用写，会自己加上"),
    ("GITHUB_ACTUATOR_TOKEN", "", False, "管理端点的运维令牌；空值关闭令牌入口。开了分组 monitoring 由它给"),
    ("GITHUB_SWAGGER_ENABLED", "false", False, "接口文档开关"),
    ("GITHUB_FLEET_HTTP_ANONYMOUS_PROBES", "false", False,
     "存活、就绪探针不带客户端证书也放行；9 个服务跑在容器里（Compose 或 Kubernetes）的环境要设 true"),
    ("GITHUB_CANARY_SERVICES", "", False, "有灰度实例的服务名，逗号分隔；空值等于没有灰度"),
    ("GITHUB_CANARY_USERS", "", False, "走灰度的登录名，逗号分隔；空值表示没有指定的人"),
    ("GITHUB_CANARY_PERCENT", "0", False, "名单以外的登录用户走灰度的百分比，0–100 的整数"),
)

DERIVED_KEYS = tuple(row[0] for row in DERIVED)
OWN_KEYS = tuple(row[0] for row in OWN)
EXTERNAL_KEYS = tuple(row[0] for row in EXTERNAL)
FIRST = {row[0]: row[1] for row in EXTERNAL}
KNOWN_KEYS = DERIVED_KEYS + OWN_KEYS + EXTERNAL_KEYS
NOTES = {row[0]: row[-1] for row in DERIVED + OWN + EXTERNAL}

# 只在服务进程里解析的私有值，按服务给；渲染 Nacos 时保留占位符。对应 render_nacos.py 的 RUNTIME_ONLY。
RUNTIME_KEYS = collections.OrderedDict((
    ("gateway", ("GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET",)),
    ("user", ("GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET",)),
    ("ai", ("GITHUB_KEYCLOAK_AI_CLIENT_SECRET",)),
    ("ai-agent", ("GITHUB_GOOGLE_API_KEY", "GITHUB_DEEPSEEK_API_KEY", "GITHUB_QWEN_API_KEY")),
    ("rag", ("GITHUB_KEYCLOAK_RAG_CLIENT_SECRET", "GITHUB_RAG_QWEN_API_KEY")),
))
# 服务不经 Nacos、自己从进程环境读的：服务 -> (变量名, 逐键表里的键，几个键的值用逗号拼起来)。空的不写，服务按没配处理。
PROCESS_VARIABLES = {
    "ai": (("AI_STORAGE_KEK_B64", ("GITHUB_AI_STORAGE_ENCRYPTION_KEY",)),
           ("AI_STORAGE_ALLOWED_ORIGINS", ("GITHUB_RUSTFS_URL", "GITHUB_AI_STORAGE_ALLOWED_ORIGINS")),
           # 这三个 ai 要么都有、要么都没有，它们跟着同一个分组走。
           ("AI_MODELCONTROLPLANE_APIBASEURL", ("GITHUB_AI_MODEL_CATALOG_URL",)),
           ("AI_MODELCONTROLPLANE_APIKEY", ("GITHUB_AI_MODEL_CATALOG_KEY",)),
           ("AI_MODELCONTROLPLANE_CONSOLEBASEURL", ("GITHUB_AI_MODEL_CONSOLE_URL",))),
}
# ai-agent 没有 Google 的密钥，启动就抛错。没填时给它这个用不了的，别家的模型照常用。
NO_GOOGLE_KEY = "not-configured"

# mybatis-mate 的自动配置在没有授权时启动即抛错（please purchase activation code），带 utils 的 8 个服务都起不来。
# 授权人与授权码没给全的环境，让服务排除这个自动配置；现在没有代码用它的增强能力，排除以后行为不变。
MYBATIS_MATE_KEYS = ("GITHUB_MYBATIS_GRANT", "GITHUB_MYBATIS_LICENSE")
MYBATIS_MATE_AUTOCONFIGURATION = "mybatis.mate.autoconfigure.MpmAutoConfiguration"


# ---------------------------------------------------------------- 随机值、遮值、私有文件

_ALPHABET = string.ascii_letters + string.digits


def random_value(kind):
    """生成一个私有值。口令只用字母数字：要进 SQL、命令行参数、连接串与 YAML，省掉各处的转义。"""
    if kind == "password":
        return "".join(secrets.choice(_ALPHABET) for _ in range(32))
    if kind == "base64":  # 标准 Base64，原文 32 字节，正好是 Nacos 令牌密钥要求的下限。
        return base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    if kind == "base64url":  # 32 字节，去掉填充，43 个字符。
        return base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")
    if kind == "hex":
        return secrets.token_hex(32)
    raise ProvisionError("不认识的生成方式：" + kind)


# ACCESS_KEY 是账号名，不遮。
_SECRET_NAME = re.compile(r"(?:PASSWORD|SECRET|TOKEN|(?<!ACCESS_)KEY|IDENTITY_VALUE|GRANT|LICENSE)$")


def masker(*mappings):
    """返回一个函数：把这些参数表里私有键的值从文字里换成 ***，给子命令的输出用。"""
    values = {value for mapping in mappings for key, value in mapping.items() if value and _SECRET_NAME.search(key)}
    ordered = sorted(values, key=len, reverse=True)

    def mask(text):
        for value in ordered:
            text = text.replace(value, "***")
        return text
    return mask


def write_private(path, text, mode=0o600):
    """写私有文件：同目录临时文件写好再换名，中断不会留半份；内容没变就不动。返回有没有改。"""
    path = Path(path)
    if path.is_symlink():
        raise ProvisionError("不写软链接：{}".format(path))
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    data = text.encode("utf-8")
    if path.is_file() and path.read_bytes() == data:
        if path.stat().st_mode & 0o777 != mode:
            path.chmod(mode)
        return False
    descriptor, temporary = tempfile.mkstemp(prefix="." + path.name + ".", dir=str(path.parent))
    try:
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, mode)
        os.replace(temporary, str(path))
    except BaseException:
        if os.path.exists(temporary):
            os.unlink(temporary)
        raise
    return True


# ---------------------------------------------------------------- 环境参数文件的读写

_KEY = re.compile(r"GITHUB_[A-Za-z0-9_]+")


def parse_environment(text, label="环境参数文件"):
    """解析环境参数文件，规则与 start_service.py 的 private_environment 相同：值是单个 shell 单词，不展开、不执行。"""
    values = collections.OrderedDict()
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, separator, raw = line.partition("=")
        if not separator or not _KEY.fullmatch(key):
            raise ProvisionError("{} 第 {} 行不是 GITHUB_* 键=值".format(label, number))
        try:
            words = shlex.split(raw)
        except ValueError:
            raise ProvisionError("{} 第 {} 行（{}）的引号不成对".format(label, number, key)) from None
        if len(words) > 1:
            raise ProvisionError("{} 第 {} 行（{}）的值含空格，要用引号括起来".format(label, number, key))
        values[key] = words[0] if words else ""
    return values


def read_environment(path, name=None):
    """读环境参数文件；给了 name 就核对它属于这个环境，免得拿一个环境的账号去动另一个环境。"""
    path = Path(path)
    if path.is_symlink() or not path.is_file():
        raise ProvisionError("环境参数文件不存在，或不是普通文件：{}".format(path))
    if path.stat().st_mode & 0o077:
        raise ProvisionError("环境参数文件的权限必须是 0600：{}".format(path))
    values = parse_environment(path.read_text(encoding="utf-8"), path.name)
    if name is not None:
        environment_names(name)
        if any(key.startswith("GITHUB_NACOS_DEV_") for key in values):
            raise ProvisionError("环境参数文件还留着 GITHUB_NACOS_DEV_* 旧键：{}".format(path))
        if values.get("GITHUB_NACOS_NAMESPACE") != name:
            raise ProvisionError("环境参数文件的 GITHUB_NACOS_NAMESPACE 不是 {}：{}".format(name, path))
    return values


def _quoted(key, value):
    # splitlines 认的换行都不许有：文件按行读，多出来的半行会变成另一个键或直接报错。
    if value and value.splitlines() != [value]:
        raise ProvisionError(key + " 的值里不能有换行")
    return shlex.quote(value) if value else ""


_SECTIONS = (
    ("派生键：每次执行都按服务器参数文件刷新，手改会被盖掉；换 IP、换端口改服务器参数文件", DERIVED_KEYS),
    ("环境自己的账号与私有值：首次生成，之后保留；清空一个值再执行一次就重新生成", OWN_KEYS),
    ("外部输入：首次写空值或缺省值，之后保留；直接在这里填", EXTERNAL_KEYS),
)


def environment_text(name, values, existing=None):
    """环境参数文件的正文。已有文件只改值变了的那几行、把缺的键补到末尾，注释、顺序与表外的键都不动。"""
    if existing is None:
        lines = ["# 环境 {} 的参数文件：render_nacos.py、sync_nacos.py、provision_env.py 与 Terraform 的入口脚本都读它。".format(name),
                 "# 含私有值，权限 0600，不进 Git。值按 shell 单词解析，带空格或特殊字符时用引号。"]
    else:
        lines = existing.splitlines()
    present = set()
    for index, line in enumerate(lines):
        key = line.partition("=")[0]
        if line.lstrip().startswith("#") or key not in values:
            continue
        present.add(key)
        if parse_environment(line)[key] != values[key]:
            lines[index] = key + "=" + _quoted(key, values[key])
    for title, keys in _SECTIONS:
        missing = [key for key in keys if key in values and key not in present]
        if missing:
            lines += ["", "# ---- " + title]
            for key in missing:
                lines += ["# " + NOTES[key], key + "=" + _quoted(key, values[key])]
    return "\n".join(lines) + "\n"


def parse_settings(items, allowed=KNOWN_KEYS):
    """解析 --set 键=值；只认逐键表里的键，免得写错的键名悄悄留在文件里。报错不带值。"""
    settings = collections.OrderedDict()
    for item in items or ():
        key, separator, value = item.partition("=")
        if not separator or not _KEY.fullmatch(key):
            raise ProvisionError("--set 要写成 GITHUB_键=值")
        if key == "GITHUB_NACOS_NAMESPACE":
            raise ProvisionError("GITHUB_NACOS_NAMESPACE 就是 --env，不能用 --set 改")
        if key not in KNOWN_KEYS:
            raise ProvisionError("--set 的键不在逐键表里：" + key)
        if key not in allowed:
            raise ProvisionError("{} 是派生键，按服务器参数文件刷新；要改就改 .env 里对应的 MW_* 键".format(key))
        _quoted(key, value)
        settings[key] = value
    return settings


def derived_values(name, server):
    """按服务器参数文件（MW_* 的字典）算出派生键，连同开着的可选分组给的那些；没开的分组，它的派生键是空的。"""
    environment_names(name)
    chosen = chosen_groups(server.get("MW_PROFILES", ""))
    templates = collections.OrderedDict(
        (key, template if DERIVED_GROUPS.get(key) in (None, *chosen) else "") for key, template, _, _ in DERIVED)
    supplied = [row for group in chosen for row in SUPPLIED.get(group, ())]
    wanted = re.findall(r"\{(MW_[A-Z0-9_]+)\}", " ".join([*templates.values(), *(template for _, template in supplied)]))
    missing = [key for key in sorted(set(wanted)) if not server.get(key)]
    if missing:
        raise ProvisionError("服务器参数文件里这些键没有值：" + "、".join(missing))
    context = dict(server, E=name, PUBLIC_HOST=public_host(server))
    values = collections.OrderedDict((key, template.format_map(context)) for key, template in templates.items())
    # 浏览器发来的地址，主机名一律小写、不带缺省端口；网关核对来源、Keycloak 核对回调都是逐字比对。
    values["GITHUB_ADMIN_WEB_URL"] = re.sub(r":443$", "", values["GITHUB_ADMIN_WEB_URL"].lower())
    context.update(values)
    values.update((key, template.format_map(context)) for key, template in supplied)
    return values


def _was_open(group, existing):
    """上次刷新这份环境参数文件时，这个分组开着：跟着它走的派生键有值。"""
    return any(existing.get(key) for key, owner in DERIVED_GROUPS.items() if owner == group)


def without_closed_groups(existing, server):
    """分组关掉以后，把它给过的从 existing 里去掉，让它们回到缺省或重新生成。返回 (剩下的, 当成人填的留着的键)。

    不去掉，服务还指着没在跑的组件，新填的上游密钥也会发到那里去。地址按上次刷新时的认：关分组和换主机、换端口可以是同一次。"""
    chosen, rest, kept = chosen_groups(server.get("MW_PROFILES", "")), collections.OrderedDict(existing), []
    # .env 里已经删掉的键按空的算，那一项就认不出来，留着。
    context = collections.defaultdict(str, {**server, **existing})
    for group, rows in SUPPLIED.items():
        if group in chosen or not _was_open(group, existing):
            continue
        for key, template in rows:
            value = existing.get(key)
            if value == template.format_map(context):
                del rest[key]
            elif value and value != FIRST.get(key):
                kept.append(key)
    return rest, kept


def check_taken_over(existing, server, derived):
    """分组刚打开时，手填的上游密钥、接口地址、网关地址与运维令牌会换成它给的（在 derived 里）。和服务器参数文件里的不一样就停下：
    直接换掉，手填的就没了。"""
    # 一键安装替人填的网关地址不算手填的，1.4.0 及以前填的照着主机名的大小写。主机按上次刷新时的认：开分组和换主机可以是同一次。
    filled_in = gateway_address(existing.get("GITHUB_POSTGRESQL_HOST", ""))
    for group in chosen_groups(server.get("MW_PROFILES", "")):
        if _was_open(group, existing):  # 文件里的已经是它给的
            continue
        typed = [key for key, _ in SUPPLIED.get(group, ())
                 if key in TAKEN_OVER and (existing.get(key) or "").lower() not in ("", FIRST[key].lower(), filled_in)]
        replaced = [key for key in typed if not TAKEN_OVER[key] and existing[key] != derived[key]]
        if replaced:
            raise ProvisionError("分组 {0} 刚打开，环境参数文件里手填的 {1} 会换成这台机器上的。要接着用手填的，就从 .env 的 MW_PROFILES 里"
                                 "去掉 {0}（写的是 all 就改成逐个写）；要换，就先在环境参数文件里清空它。然后重跑".format(group, "、".join(replaced)))
        waiting = ["{}（{}）".format(key, TAKEN_OVER[key]) for key in typed
                   if TAKEN_OVER[key] and existing[key] != server.get(TAKEN_OVER[key])]
        if waiting:
            raise ProvisionError("分组 {} 刚打开，环境参数文件里手填的这几项会换成它给的，可是和 .env 里对应的键（括号里的）不一样：{}。"
                                 "还要用的抄到 .env，不要的在环境参数文件里清空，再重跑".format(group, "、".join(waiting)))


def check_origins(values):
    """存储控制台另外许填的地址，规则与 ai 的 StorageValidation.origin 相同：写错一个，ai 整个起不来。"""
    key = "GITHUB_AI_STORAGE_ALLOWED_ORIGINS"
    for item in filter(None, map(str.strip, values.get(key, "").split(","))):
        try:
            parts = urllib.parse.urlsplit(item)
            port = parts.port
        except ValueError:  # 端口不是数字，或者超过 65535
            port = 0
        if port == 0 or parts.scheme not in ("http", "https") or not parts.hostname or parts.path not in ("", "/") \
                or "@" in parts.netloc or parts.query or parts.fragment:
            raise ProvisionError(key + " 要写成 http(s)://主机[:端口]，不带路径，多个用逗号分隔")


def manual_values(name, existing):
    """中间件不归这份 Compose 管时的派生键：由操作者填，文件里已有的保留，没有的写标准端口或空值。"""
    environment_names(name)
    values = collections.OrderedDict((key, existing.get(key, "") or fallback) for key, _, fallback, _ in DERIVED)
    values["GITHUB_NACOS_NAMESPACE"] = name
    return values


def shared_values(name, source):
    """共用另一个环境的中间件：派生键从它的环境参数文件抄，命名空间与 Keycloak 域换成新环境的。"""
    environment_names(name)
    origin = source.get("GITHUB_NACOS_NAMESPACE", "")
    if not origin or origin == name:
        raise ProvisionError("--share-infra-from 要给另一个环境的参数文件，并且它写明了自己的 GITHUB_NACOS_NAMESPACE")
    values = manual_values(name, source)
    issuer = values["GITHUB_KEYCLOAK_ISSUER_URI"]
    # 对方的签发地址不是约定写法就换不出新环境的，留空让操作者填，不带着别的环境的域往下走。
    values["GITHUB_KEYCLOAK_ISSUER_URI"] = issuer[:-len(origin)] + name if issuer.endswith("/realms/" + origin) else ""
    values["GITHUB_ADMIN_WEB_URL"] = ""  # 管理后台一个环境一个，不是共用的中间件
    return values


Report = collections.namedtuple("Report", "refreshed generated needed blank")


def build_environment(name, existing, derived, settings=None, redis_database=""):
    """合出环境参数文件的全部值，返回 (值, Report)；Report 里只有键名。

    existing 是原文件的值（首次为空字典）；derived 整组覆盖派生键，可选分组给的那些也在里面；settings 是 --set；
    redis_database 是首次写入的逻辑库号，由调用方按“这个实例是不是只有这一个环境用”决定。
    """
    names, settings = environment_names(name), settings or {}
    if existing and existing.get("GITHUB_NACOS_NAMESPACE") != name:
        raise ProvisionError("原来的环境参数文件不属于 {}（看它的 GITHUB_NACOS_NAMESPACE），没有改动".format(name))
    for key in settings:
        if key in derived and key not in DERIVED_KEYS:
            raise ProvisionError("{} 由开着的可选分组给，不能用 --set 改；要自己填，就从 .env 的 MW_PROFILES 里去掉那个分组".format(key))
    values, generated = collections.OrderedDict(), []
    for key in DERIVED_KEYS:
        values[key] = settings.get(key, derived.get(key, ""))
    for key, how, _ in OWN:
        value = derived.get(key) or settings.get(key) or existing.get(key)
        if not value:
            kind, _, detail = how.partition(":")
            if kind == "name":
                value = detail.format(E=name, U=names["FLEET_ENV_UNDERSCORE"])
            else:
                value = random_value(detail)
                generated.append(key)
        values[key] = value
    for key, first, _, _ in EXTERNAL:
        values[key] = derived.get(key, settings.get(key, existing.get(
            key, redis_database if key == "GITHUB_REDIS_DATABASE" else first)))
    if values["GITHUB_REDIS_DATABASE"] and not re.fullmatch(r"[0-9]{1,4}", values["GITHUB_REDIS_DATABASE"]):
        raise ProvisionError("GITHUB_REDIS_DATABASE 要是整数")
    check_origins(values)
    reminded = {row[0] for row in EXTERNAL if row[2]} | set(DERIVED_KEYS) - {"GITHUB_REDIS_PASSWORD"} - set(DERIVED_GROUPS)
    empty = [key for key in KNOWN_KEYS if not values[key]]
    return values, Report(
        refreshed=[key for key in KNOWN_KEYS
                   if (key in DERIVED_KEYS or key in derived) and key in existing and existing[key] != values[key]],
        generated=generated,
        needed=[key for key in empty if key in reminded],
        blank=[key for key in empty if key not in reminded])


def report_lines(path, fresh, changed, report, kept=()):
    """生成或刷新环境参数文件之后给操作者的说明，只有键名。kept 是关掉的分组给过、现在留着没动的。"""
    lines = ["环境参数文件 {}：{}".format(path, "已生成" if fresh else "已更新" if changed else "没有变化")]
    for title, keys in (("关掉的分组以前给的，现在的值和它给的不一样，当成你自己填的留着，不是的话清空", kept),
                        ("按服务器参数刷新的派生键", report.refreshed),
                        ("新生成的私有值", report.generated),
                        ("还空着、要你填的（直接改文件，真实密钥别放命令行；逐键说明见 README.adjust.md）", report.needed),
                        ("空着也能用的", report.blank)):
        if keys:
            lines.append("  {}：{}".format(title, "、".join(keys)))
    return lines


def required(values, key):
    """取一个必须有值的键。"""
    value = values.get(key, "")
    if not value:
        raise ProvisionError("环境参数文件里 {} 没有值".format(key))
    return value


# ---------------------------------------------------------------- PostgreSQL

def _literal(value):
    return "'" + value.replace("'", "''") + "'"


def _identifier(value):
    return '"' + value.replace('"', '""') + '"'


def postgres_sql(name, values):
    """建 8 个业务库与各自角色的 SQL：经标准输入交给 psql（超级用户，连 postgres 库），可重复执行。

    只建空库，不建表、不建扩展：表结构由各服务首次启动时的 Flyway 建，库里先有东西会让它拒绝迁移。
    收回 PUBLIC 的连接权限，角色只能连自己的库。口令在 SQL 正文里，所以先关掉这个会话的语句日志。
    """
    lines = ["\\set ON_ERROR_STOP on", "\\set QUIET on",
             "SET standard_conforming_strings = on;",
             "SET log_statement = 'none';",
             "SET log_min_duration_statement = -1;",
             "SET log_min_error_statement = 'panic';"]
    for service in DATABASE_SERVICES:
        prefix = "GITHUB_POSTGRESQL_" + service.replace("-", "_").upper()
        database, role = database_name(name, service), required(values, prefix + "_USERNAME")
        password = required(values, prefix + "_PASSWORD")
        lines += [
            "SELECT format('CREATE ROLE %I LOGIN', {0}) WHERE NOT EXISTS "
            "(SELECT 1 FROM pg_roles WHERE rolname = {0})\\gexec".format(_literal(role)),
            "ALTER ROLE {} WITH LOGIN PASSWORD {};".format(_identifier(role), _literal(password)),
            # template0 没有任何本地加进 template1 的东西，保证是空库。
            "SELECT format('CREATE DATABASE %I OWNER %I TEMPLATE template0 ENCODING ''UTF8''', {0}, {1}) WHERE NOT EXISTS "
            "(SELECT 1 FROM pg_database WHERE datname = {0})\\gexec".format(_literal(database), _literal(role)),
            "REVOKE ALL ON DATABASE {} FROM PUBLIC;".format(_identifier(database)),
            "\\echo database {} ready".format(database),
        ]
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------- RocketMQ

def rocketmq_state(name, values):
    """该环境的 RocketMQ 期望状态，一行一条，字段用空格分开：topic、group、user（带口令）、acl。

    只有一条消息链路：user 发“账号已创建”，message 订阅（模板 user-spring.yaml、message-spring.yaml）。
    消费组有两个，正常实例与灰度实例各用一个；授权按前缀给，两个都覆盖得到。
    """
    names = derived_names(name)
    topic = names["rocketmqTopics"][0]
    producer = required(values, "GITHUB_ROCKETMQ_USER_ACCESS_KEY")
    consumer = required(values, "GITHUB_ROCKETMQ_MESSAGE_ACCESS_KEY")
    state = [("topic", topic)] + [("group", group) for group in names["rocketmqConsumerGroups"]] + [
        ("user", producer, required(values, "GITHUB_ROCKETMQ_USER_SECRET_KEY")),
        ("user", consumer, required(values, "GITHUB_ROCKETMQ_MESSAGE_SECRET_KEY")),
        ("acl", producer, "Topic:" + topic, "Pub"),
        ("acl", consumer, "Topic:" + topic, "Sub,Get"),
        ("acl", consumer, "Group:" + name + "-message-*", "Sub"),
    ]
    if any(re.search(r"\s", field) for row in state for field in row):
        raise ProvisionError("RocketMQ 的账号与口令不能含空白字符（GITHUB_ROCKETMQ_*_ACCESS_KEY、_SECRET_KEY）")
    return state


def rocketmq_lines(name, values):
    """期望状态的文字形式，交给 broker 容器里的 /fleet-init/rocketmq/apply.sh。"""
    return "".join(" ".join(row) + "\n" for row in rocketmq_state(name, values))


def rocketmq_commands(name, values):
    """同一份期望状态写成 mqadmin 命令行，给不归这份 Compose 管的 RocketMQ 用。

    命令与参数照 RocketMQ 5.5.0 的 tools 源码：createUser 遇到已有账号会报错，所以后面总跟一条 updateUser；
    updateAcl 有则合并、无则新建。mqadmin 出错也以 0 退出，执行后要看输出并用 listUser、listAcl 读回。
    """
    address = "{}:{}".format(required(values, "GITHUB_ROCKETMQ_HOST"), required(values, "GITHUB_ROCKETMQ_PORT"))
    lines = ["# 在装了 RocketMQ 5.5 工具、conf/tools.yml 里有管理员账号的地方执行（工作目录是 RocketMQ 的 bin）。",
             "# 账号已存在时 createUser 会报 The user is existed，属正常，口令由下一条 updateUser 改成一致。",
             "# mqadmin 出错也可能以 0 退出：执行完看输出，再用 listUser、listAcl 读回。",
             'NAMESRV="${{NAMESRV:-{}}}"'.format(address),
             'CLUSTER="${CLUSTER:-DefaultCluster}"']
    target = '-n "$NAMESRV" -c "$CLUSTER"'
    for row in rocketmq_state(name, values):
        fields = [shlex.quote(field) for field in row[1:]]
        if row[0] == "topic":
            lines.append("sh mqadmin updateTopic {} -t {}".format(target, fields[0]))
        elif row[0] == "group":
            lines.append("sh mqadmin updateSubGroup {} -g {}".format(target, fields[0]))
        elif row[0] == "user":
            lines.append("sh mqadmin createUser {} -u {} -p {} -t Normal".format(target, *fields))
            lines.append("sh mqadmin updateUser {} -u {} -p {}".format(target, *fields))
        else:
            lines.append("sh mqadmin updateAcl {} -s {} -r {} -a {} -d Allow".format(
                target, shlex.quote("User:" + row[1]), *fields[1:]))
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------- Nacos

MAX_CLOCK_OFFSET_SECONDS = 30
_RESPONSE_LIMIT = 4 * 1024 * 1024
# 用户、角色与授权在服务端有缓存，每 15 秒重载一次（AbstractCachedUserService、AbstractCachedRoleService）。
_LOGIN_WAIT_SECONDS = 40


def nacos_permissions(name):
    """应用账号的授权：(资源, 动作)。资源写法 <命名空间>:<分组>:<类型>/<名字>，多条取并集。

    整个命名空间给读：配置监听按“命名空间:*:config/*”查权限，缺了收不到变更。写只给用得到的分组，
    FLEET_SECURITY 不在里面，所以服务改不了约束它自己的安全策略。AI Registry 的资源固定算在 DEFAULT_GROUP。
    依据：Nacos 3.3.0 源码的权限匹配与 ConfigGrpcResourceParser、NamingGrpcResourceParser、AiGrpcResourceParser。
    """
    upper = environment_names(name)["FLEET_ENV_UPPER"]
    return (
        (name + ":*:*", "r"),
        (name + ":DEFAULT_GROUP:*", "rw"),        # 服务注册、常规配置、AI Registry
        (name + ":" + upper + "_DUBBO:*", "rw"),  # Dubbo 的注册分组
        (name + ":mapping:*", "rw"),              # Dubbo 自动写的接口到应用映射
        (name + ":dubbo:*", "rw"),                # Dubbo 自动写的元数据
    )


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, newurl):
        return None  # 登录表单与令牌不转发到别的地址


def clock_offset(date_header):
    """对方时钟减本机时钟，秒；响应头缺失或看不懂时返回 None。HTTP 的 Date 只精确到秒。"""
    try:
        return email.utils.parsedate_to_datetime(date_header).timestamp() - time.time()
    except (TypeError, ValueError, IndexError):
        return None


class NacosAdmin:
    """Nacos 3.3.0 的管理接口，只用置备要的几个。报错只写方法、路径与状态码，不带响应原文。

    命名空间：https://nacos.io/en/docs/v3.2/manual/admin/admin-api/ 的 1.15、1.18；
    用户、角色、权限：3.3.0 源码 nacos-default-auth-plugin 的 UserControllerV3、RoleControllerV3、PermissionControllerV3
    （前缀 /v3/auth/user、/v3/auth/role、/v3/auth/permission），官方页面没有写参数。
    """

    def __init__(self, address, username, password, timeout=10, opener=None):
        parsed = urllib.parse.urlsplit(address if "://" in address else "http://" + address)
        if (parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.password
                or parsed.query or parsed.fragment or parsed.path.rstrip("/") not in ("", "/nacos") or "," in parsed.netloc):
            raise ProvisionError("GITHUB_NACOS_SERVER_ADDR 要是单个 主机:端口")
        self.base = "{}://{}/nacos".format(parsed.scheme, parsed.netloc)
        self.timeout = timeout
        # 直接连，不把口令交给环境里配的代理。
        self.opener = opener or urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())
        self.token = self.login(username, password)
        if self.token is None:
            raise ProvisionError("Nacos 管理员登录被拒（GITHUB_NACOS_ADMIN_USERNAME、GITHUB_NACOS_ADMIN_PASSWORD）", 1)

    def _request(self, method, path, query=None, form=None, token=None):
        url = self.base + path + ("?" + urllib.parse.urlencode(query) if query else "")
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        body = None
        if form is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded; charset=UTF-8"
            body = urllib.parse.urlencode(form).encode("ascii")
        request = urllib.request.Request(url, data=body, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=self.timeout) as response:
                status, date, raw = response.status, response.headers.get("Date"), response.read(_RESPONSE_LIMIT)
        except urllib.error.HTTPError as error:
            status, date, raw = error.code, error.headers.get("Date") if error.headers else None, b""
            error.close()
        except (OSError, http.client.HTTPException):
            raise ProvisionError("连不上 Nacos（{} {}）；地址看环境参数文件的 GITHUB_NACOS_SERVER_ADDR".format(method, path),
                                 1) from None
        offset = clock_offset(date)
        if offset is not None and abs(offset) >= MAX_CLOCK_OFFSET_SECONDS:
            raise ProvisionError("本机与 Nacos 主机的时钟差了 {} 秒，先校时：令牌与证书都按时间核对".format(int(abs(offset))), 3)
        try:
            payload = json.loads(raw.decode("utf-8")) if raw else {}
        except ValueError:
            payload = {}
        return status, payload if isinstance(payload, dict) else {}

    def _call(self, method, path, query=None, form=None):
        status, payload = self._request(method, path, query, form, self.token)
        if status != 200 or payload.get("code") != 0:
            raise ProvisionError("Nacos 接口 {} {} 没有成功（HTTP {}，业务码 {}）".format(
                method, path, status, payload.get("code", "无")), 1)
        return payload.get("data")

    def _items(self, path, **query):
        data = self._call("GET", path, dict(pageNo=1, pageSize=100, search="accurate", **query))
        items = data.get("pageItems") if isinstance(data, dict) else None
        return [item for item in items or [] if isinstance(item, dict)]

    def login(self, username, password):
        """登录，返回令牌；账号不存在或口令不对返回 None。

        这个请求不能带管理员令牌：服务端见到 Authorization 就只认令牌，不看表单里的口令，什么口令都会“登录成功”。"""
        status, payload = self._request("POST", "/v3/auth/user/login", form={"username": username, "password": password})
        if status in (401, 403):
            return None
        token = payload.get("accessToken")
        if status != 200 or not isinstance(token, str) or not re.fullmatch(r"[!-~]+", token):
            raise ProvisionError("Nacos 登录没有成功（HTTP {}）".format(status), 1)
        return token

    def ensure_environment(self, name, username, password, dry_run=False, say=print, sleep=time.sleep):
        """命名空间、应用账号、角色绑定、授权四样：先列后补，已有的不动。返回补了几样（预演时是会补几样）。"""
        changes = 0
        verb = "会" if dry_run else "已"
        namespaces = self._call("GET", "/v3/admin/core/namespace/list") or []
        if any(item.get("namespace") == name for item in namespaces if isinstance(item, dict)):
            say("命名空间 {}：已有".format(name))
        else:
            changes += 1
            if not dry_run:
                self._call("POST", "/v3/admin/core/namespace",
                           form={"namespaceId": name, "namespaceName": name, "namespaceDesc": "environment " + name})
            say("命名空间 {}：{}新建".format(name, verb))

        exists = any(item.get("username") == username for item in self._items("/v3/auth/user/list", username=username))
        if exists and self.login(username, password) is not None:
            say("应用账号 {}：已有，口令一致".format(username))
        else:
            changes += 1
            if not dry_run:
                if exists:
                    self._call("PUT", "/v3/auth/user", form={"username": username, "newPassword": password})
                else:
                    self._call("POST", "/v3/auth/user", form={"username": username, "password": password})
                deadline = time.monotonic() + _LOGIN_WAIT_SECONDS
                while self.login(username, password) is None:
                    if time.monotonic() >= deadline:
                        raise ProvisionError("应用账号 {} 改好后 {} 秒仍登录不上".format(username, _LOGIN_WAIT_SECONDS), 1)
                    sleep(2)
            say("应用账号 {}：{}{}".format(username, verb, "改成参数文件里的口令" if exists else "新建"))

        role = name + "-app"
        if any(item.get("role") == role and item.get("username") == username
               for item in self._items("/v3/auth/role/list", username=username)):
            say("角色 {}：已绑定".format(role))
        else:
            changes += 1
            if not dry_run:
                self._call("POST", "/v3/auth/role", form={"role": role, "username": username})
            say("角色 {}：{}绑定到 {}".format(role, verb, username))

        granted = {(item.get("resource"), item.get("action"))
                   for item in self._items("/v3/auth/permission/list", role=role) if item.get("role") == role}
        wanted = nacos_permissions(name)
        for resource, action in wanted:
            if (resource, action) in granted:
                say("授权 {} {}：已有".format(resource, action))
                continue
            changes += 1
            if not dry_run:
                self._call("POST", "/v3/auth/permission", form={"role": role, "resource": resource, "action": action})
            say("授权 {} {}：{}添加".format(resource, action, verb))
        for resource, action in sorted(granted - set(wanted), key=str):
            say("注意：{} 另有授权 {} {}，不在约定里，没有动；含写权限的要人工核对".format(role, resource, action))
        return changes


def provision_nacos(name, values, dry_run=False, say=print, opener=None):
    """建（或核对）这个环境的 Nacos 命名空间、应用账号、角色与授权。"""
    client = NacosAdmin(required(values, "GITHUB_NACOS_SERVER_ADDR"), required(values, "GITHUB_NACOS_ADMIN_USERNAME"),
                        required(values, "GITHUB_NACOS_ADMIN_PASSWORD"), opener=opener)
    return client.ensure_environment(name, required(values, "GITHUB_NACOS_USERNAME"),
                                     required(values, "GITHUB_NACOS_PASSWORD"), dry_run=dry_run, say=say)


# ---------------------------------------------------------------- 服务进程的环境变量

# 这里不写 APP_ENV：正常实例与灰度实例读同一份环境变量，是哪一种由 compose.yaml 与 chart 按实例写。
IDENTITY_DIRECTORY = "/identity"


def certificates(pem, label):
    """取出 PEM 里各张证书的 DER；夹带私钥就拒绝。"""
    if "PRIVATE KEY" in pem:
        raise ProvisionError(label + " 里有私钥，只能放证书")
    blocks = re.findall(r"-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", pem, re.S)
    try:
        found = [base64.b64decode("".join(block.split()), validate=True) for block in blocks]
    except ValueError:
        found = []
    if not found or not all(found):
        raise ProvisionError(label + " 不是 PEM 证书")
    return found


def bundle_fingerprint(pem):
    """信任包的指纹：唯一一张根证书 DER 的 SHA-256，小写十六进制，服务启动时按它核对信任包。"""
    found = certificates(pem, "信任包")
    if len(found) != 1:
        raise ProvisionError("信任包必须恰好一张根证书")
    return hashlib.sha256(found[0]).hexdigest()


def _compose_line(key, value):
    """Compose 的 env_file 写法：不加引号与双引号都会做插值，所以特殊字符一律用单引号（单引号里按字面）。"""
    if re.fullmatch(r"[A-Za-z0-9_@%+=:,./-]*", value):
        return key + "=" + value
    if "'" in value or "\\" in value or value.splitlines() != [value]:
        raise ProvisionError(key + " 的值含单引号、反斜杠或换行，Compose 的 env_file 表达不了，请换一个值")
    return "{}='{}'".format(key, value)


def _yaml_text(value):
    # JSON 字符串就是合法的 YAML 双引号标量，不会被读成布尔、数字或注释。
    return json.dumps(value, ensure_ascii=False)


def _nacos_bootstrap(name, values):
    """服务连 Nacos 的四个引导值；空串不会让服务报错，只会连到本机或 public，所以在这里拦住。"""
    return (required(values, "GITHUB_NACOS_SERVER_ADDR"), name,
            required(values, "GITHUB_NACOS_USERNAME"), required(values, "GITHUB_NACOS_PASSWORD"))


def excluded_autoconfigurations(values):
    """这个环境要让服务排除的 Spring Boot 自动配置：类的全名，逗号分隔；没有就是空串。"""
    return "" if all(values.get(key) for key in MYBATIS_MATE_KEYS) else MYBATIS_MATE_AUTOCONFIGURATION


def service_variables(service, values):
    """只给这一个服务的进程变量：[(变量名, 值)]。占位符没有值也写出来：它没有缺省，进程里缺了，服务直接起不来。"""
    check_origins(values)
    google, qwen = values.get("GITHUB_GOOGLE_API_KEY"), values.get("GITHUB_QWEN_API_KEY")
    fallback = {} if google else {"GITHUB_GOOGLE_API_KEY": NO_GOOGLE_KEY}
    own = [(variable, ",".join(values[key] for key in keys if values.get(key)))
           for variable, keys in PROCESS_VARIABLES.get(service, ())]
    if service == "ai" and qwen and not google:
        # 只在后台还没选过缺省的对话模型时用。ai 自己的缺省是 Google，新装好的环境一对话就失败。
        own.append(("AI_AGENTCLIENT_DEFAULTPROVIDER", "qwen"))
    return [(key, values.get(key) or fallback.get(key, "")) for key in RUNTIME_KEYS.get(service, ())] + [row for row in own if row[1]]


def _otlp_headers(values):
    """往采集器报链路时带的认证头，变量名是 OTel 定的，写成“键=值”。值要按 URL 编码写：Java 的导出器读的时候把 + 当成空格。"""
    return "OTEL_EXPORTER_OTLP_HEADERS", "Authorization=" + urllib.parse.quote("Bearer " + required(values, "GITHUB_OTLP_TOKEN"), safe="")


# 可选分组 -> 只有它的叠加文件（compose.<分组>.yaml）才读的那几份。关掉分组以后，provision_env.py 照这张表删掉留下的。
GROUP_FILES = {"monitoring": ("monitoring.env",), "engine": ("rag-engine.env", "rag-ocr.env", "rag-engine-agent.env")}


def _engine_files(name, values):
    """RAG 引擎、OCR、引擎的证书代理各一份，只有它们自己要的地址与密钥；时限、并发这些写在 compose.engine.yaml 里。"""
    issuer, gateway = required(values, "GITHUB_KEYCLOAK_ISSUER_URI"), required(values, "GITHUB_AI_MODEL_CATALOG_URL")
    engine = [
        ("RAG_ENGINE_KEYCLOAK_ISSUER", issuer),
        ("RAG_ENGINE_JWKS_URL", issuer + "/protocol/openid-connect/certs"),
        ("RAG_ENGINE_QDRANT_URL", "http://{}:{}".format(required(values, "GITHUB_QDRANT_HOST"), required(values, "GITHUB_QDRANT_PORT"))),
        ("RAG_ENGINE_COLLECTION", derived_names(name)["qdrantCollection"]),
        ("RAG_ENGINE_QWEN_BASE_URL", gateway + "/v1"),
        ("RAG_ENGINE_QWEN_API_KEY", required(values, "GITHUB_RAG_ENGINE_MODEL_KEY")),
        ("RAG_ENGINE_RERANK_ENDPOINT", gateway + "/v1/rerank"),
        ("RAG_ENGINE_NEO4J_URL", required(values, "GITHUB_NEO4J_URL")),
        ("RAG_ENGINE_NEO4J_PASSWORD", required(values, "GITHUB_NEO4J_PASSWORD")),
        ("RAG_ENGINE_OCR_API_KEY", required(values, "GITHUB_RAG_OCR_KEY")),
        ("RAG_ENGINE_OBSERVABILITY_ENVIRONMENT", name),
    ]
    if values.get("GITHUB_OTLP_URL"):
        engine += [("RAG_ENGINE_OBSERVABILITY_ENABLED", "true"),
                   ("RAG_ENGINE_OTLP_TRACES_ENDPOINT", values["GITHUB_OTLP_URL"] + "/v1/traces"), _otlp_headers(values)]
    ocr = [("RAG_OCR_API_KEY", required(values, "GITHUB_RAG_OCR_KEY"))]
    agent = [("BAO_ADDR", required(values, "GITHUB_OPENBAO_URI")), ("BAO_TLS_SERVER_NAME", "openbao.{}.internal".format(name)),
             ("RAG_ENGINE_TRUST_DOMAIN", name)]
    return zip(GROUP_FILES["engine"], (engine, ocr, agent))


def compose_service_files(name, values, bundle, extra_ca=None):
    """服务器上的 Compose 用：common.env 加 9 个 <服务>.env，再加开着的分组各自的（GROUP_FILES）。返回 {文件名: 正文}，
    管理员账号不在里面。

    OpenBao 的地址不写进来：服务从 Nacos 的地址表取，换地址时只改一处。"""
    address, namespace, username, password = _nacos_bootstrap(name, values)
    common = [
        ("GITHUB_NACOS_SERVER_ADDR", address),
        ("GITHUB_NACOS_NAMESPACE", namespace),
        ("GITHUB_NACOS_GROUP", "DEFAULT_GROUP"),
        ("GITHUB_NACOS_USERNAME", username),
        ("GITHUB_NACOS_PASSWORD", password),
        ("FLEET_SECURITY_IDENTITY_DIRECTORY", IDENTITY_DIRECTORY),
        ("FLEET_SECURITY_IDENTITY_BUNDLE_SHA256", bundle_fingerprint(bundle)),
        ("FLEET_SECURITY_IDENTITY_OPENBAO_BOOTSTRAP", "approle"),
        ("MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED", "true"),
    ]
    if extra_ca is not None:
        certificates(extra_ca, "额外 CA")
        common.append(("USE_SYSTEM_CA_CERTS", "1"))
    excluded = excluded_autoconfigurations(values)
    if excluded:
        common.append(("SPRING_AUTOCONFIGURE_EXCLUDE", excluded))
    files = [("common.env", common)] + [(service + ".env", service_variables(service, values)) for service in SERVICES]
    if values.get("GITHUB_OTLP_URL"):
        files.append(("monitoring.env", (("OTEL_EXPORTER_OTLP_ENDPOINT", values["GITHUB_OTLP_URL"]), _otlp_headers(values),
                                         ("OTEL_RESOURCE_ATTRIBUTES", "deployment.environment.name=" + name))))
    if values.get("GITHUB_RAG_ENGINE_MODEL_KEY"):  # 引擎的地址是人填的话，它不在这台机器上，用不着
        files += _engine_files(name, values)
    header = "# provision_env.py service-env 生成，含私有值，不进 Git；改环境参数文件后重新生成，不手改。\n"
    return collections.OrderedDict(
        (file, header + "".join(_compose_line(key, value) + "\n" for key, value in rows)) for file, rows in files)


def k8s_service_files(name, values, bundle, extra_ca=None):
    """集群用：secrets.yaml（交给 kubectl apply）与 values.yaml（交给 helm -f）。values.yaml 里没有私有值。"""
    address, namespace, username, password = _nacos_bootstrap(name, values)
    fingerprint = bundle_fingerprint(bundle)
    if extra_ca is not None:
        certificates(extra_ca, "额外 CA")
    contents = collections.OrderedDict()
    contents["fleet-nacos"] = [("username", username), ("password", password)]
    for service in RUNTIME_KEYS:
        contents["fleet-" + service] = service_variables(service, values)
    collector = values.get("GITHUB_OTLP_URL")
    if collector:
        contents["fleet-otel"] = [_otlp_headers(values)]
    documents = ["apiVersion: v1\nkind: Secret\nmetadata:\n  name: {}\ntype: Opaque\nstringData:\n".format(secret)
                 + "".join("  {}: {}\n".format(key, _yaml_text(value)) for key, value in rows)
                 for secret, rows in contents.items()]
    manifest = "# provision_env.py service-env 生成，含私有值，不进 Git；命名空间由 kubectl -n 给。\n" + "---\n".join(documents)
    chart = [
        "# provision_env.py service-env 生成：来自环境的那些 values，没有私有值；镜像与资源另给一份。",
        "environment: " + _yaml_text(name),
        "nacos:",
        "  serverAddr: " + _yaml_text(address),
        "  namespace: " + _yaml_text(namespace),
        "  group: " + _yaml_text("DEFAULT_GROUP"),
        "  existingSecret: " + _yaml_text("fleet-nacos"),
        "identity:",
        "  trustBundle: " + _yaml_text(bundle),
        "  trustBundleSha256: " + _yaml_text(fingerprint),
        "  openbao:",
        "    uri: " + _yaml_text(required(values, "GITHUB_OPENBAO_URI")),
        "    mount: " + _yaml_text("kubernetes"),
        "    audience: " + _yaml_text("openbao"),
        "extraCa:",
        "  pem: " + _yaml_text(extra_ca or ""),
    ]
    excluded = excluded_autoconfigurations(values)
    if excluded:
        chart.append("autoconfigureExclude: " + _yaml_text(excluded))
    if collector:
        chart += ["defaults:", "  otel:", "    enabled: true", "    endpoint: " + _yaml_text(collector),
                  "    existingSecret: " + _yaml_text("fleet-otel")]
    chart.append("services:")
    for service in RUNTIME_KEYS:
        chart += ["  {}:".format(service), "    existingSecret: " + _yaml_text("fleet-" + service)]
    return collections.OrderedDict((("secrets.yaml", manifest), ("values.yaml", "\n".join(chart) + "\n")))
