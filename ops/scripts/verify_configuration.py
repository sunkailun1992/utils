#!/usr/bin/env python3
"""检查 GitHub 环境隔离边界、配置覆盖和代码所需数据表。只读，不连接远端。"""
import re
import argparse
import json
import subprocess
import sys
import urllib.parse
from pathlib import Path
from migration_inventory import SERVICES as DATABASE_SERVICES, migration_inventory
from render_nacos import yaml_documents, yaml_json
from nacos_groups import DEFAULT_GROUP, GROUPS
from fleet_environment import DEFAULT_ENVIRONMENT, apply_environment_name, read_template

ROOT = Path(__file__).resolve().parents[3]
SERVICES = ("gateway", "user", "message", "report", "ai", "ai-agent", "ai-memory", "rag", "mcp")
NACOS = Path(__file__).resolve().parents[1] / "nacos"
CONFIG = NACOS / DEFAULT_GROUP
LOCAL_CANARY_DATA_ID = "local-canary.yaml"
LOCAL_CANARY_IMPORT = f"nacos:{LOCAL_CANARY_DATA_ID}?refreshEnabled=false"
LOCAL_CANARY_RPC_SOURCES = {
    "ai-memory": {"[com.kellen.rpc.memory.MemoryRetrievalRpcService]": ["ai-agent"]},
    "rag": {"[com.kellen.rpc.rag.RagRetrievalRpcService]": ["ai"]},
    "user": {
        "[com.kellen.rpc.user.UserRpcService]": ["message"],
        # 各服务的资源服务器向 user 取业务上下文（第5阶段起替代旧的令牌校验 RPC）。
        "[com.kellen.security.oauth2.SecurityContextRpcService]": ["ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report"],
        # 凭事务令牌取签名的业务上下文（第三期），调用方同上。
        "[com.kellen.security.oauth2.UserContextRpcService]": ["ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report"],
    },
}

# 与受审计的两级Collector使用同一字段合同，仍对完整树/类型作精确匹配。
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "observability"))
from privacy_contract import LOG_FIELDS

APPROVED_STRUCTURED_INCLUDE = ",".join((
    "@timestamp", "log", "log.level", "service", "service.name", "service.version", "service.environment", *LOG_FIELDS))


def import_target(item):
    """导入项的（分组，dataId）。不写 group 的是 DEFAULT_GROUP；只认 DEFAULT_GROUP 与唯一的跨分组特例 FLEET_SECURITY。"""
    match = re.fullmatch(r"(?:optional:)?nacos:([^?]+)(?:\?(.*))?", item)
    assert match, "只接受显式 Nacos dataId 导入"
    group = urllib.parse.parse_qs(match[2] or "").get("group", [DEFAULT_GROUP])[-1]
    assert group in GROUPS, "只允许 DEFAULT_GROUP 与 FLEET_SECURITY 分组：" + group
    return group, match[1]


def import_dataid(item):
    return import_target(item)[1]


def check_local_canary_profile(service, environment, documents):
    bootstrap = documents[0]
    imports = bootstrap["spring"]["config"]["import"]
    if environment != "dev":
        assert len(documents) == 1 and LOCAL_CANARY_DATA_ID not in map(import_dataid, imports), service
        return
    assert len(documents) == 2 and imports[-1] == LOCAL_CANARY_IMPORT, service
    override = documents[1]
    assert "config" not in override["spring"], service
    discovery = override["spring"]["cloud"]["nacos"]["discovery"]
    canary = override["traffic"]["governance"]["canary"]
    if service == "gateway":
        assert discovery == {"register-enabled": False}, service
        assert canary == {
            "enabled": "${local-canary.ready:false}",
            "routes": {backend: {"kellen-local": backend + "-canary-kellen-local"}
                       for backend in SERVICES if backend != "gateway"},
        }, service
        return
    assert discovery["service"] == "${spring.application.name}-canary-${local-canary.tag:kellen-local}", service
    assert discovery["register-enabled"] == "${local-canary.ready:false}", service
    assert discovery["metadata"] == {
        "[traffic.lane]": "${traffic.governance.instance.lane:canary}",
        "[canary.tag]": "${local-canary.tag:kellen-local}",
    }, service
    assert canary["require-grant"] is True, service
    assert canary.get("rpc-sources", {}) == LOCAL_CANARY_RPC_SOURCES.get(service, {}), service
    if service in LOCAL_CANARY_RPC_SOURCES:
        assert override["dubbo"]["provider"] == {
            "tag": "${local-canary.tag:kellen-local}", "export": "${local-canary.ready:false}",
        }, service
    else:
        assert "dubbo" not in override, service
    if service == "ai":
        assert override["ai"]["bootstrap"]["seed-demo-content"] is False, service
        # 服务身份第二期起 ai 经内部 HTTP 客户端直连 ai-agent（灰度不回落），不再经本机网关转交，也就没有灰度网关地址。
        assert "agent-client" not in override["ai"], service
    if service == "ai-agent":
        assert override["ai"]["agent"]["registry"]["enabled"] is False, service
        assert override["ai"]["prompts"]["sync"]["enabled"] is False, service
    if service == "mcp":
        assert override["mcp"]["server"]["registry"]["enabled"] is False, service
        assert override["mcp"]["agent"]["registry"]["enabled"] is False, service


def check_local_canary_template(source):
    value = yaml_json(source)
    assert value == {
        "local-canary": {"tag": "${APP_CANARY_TAG:kellen-local}", "ready": True},
        "traffic": {"governance": {
            "instance": {"lane": "canary"},
            "canary": {"enabled": True, "service": "${spring.application.name}",
                       "http-tag": "${local-canary.tag}",
                       "signing-key": "${GITHUB_PERSONAL_CANARY_SIGNING_KEY}"},
        }},
    }, "个人灰度模板含未核准的共享注册、鉴权或签名设置"
    # Python 比较会把数字 1 当作 True，另外检查布尔类型。
    assert value["local-canary"]["ready"] is True
    assert value["traffic"]["governance"]["canary"]["enabled"] is True


# 第5阶段退役的键：认证改由 Keycloak 资源服务器、客户端凭证与令牌交换负责后，下列键（含其下级键）已无读取方，模板不得再出现。
RETIRED_KEYS = {
    "security-auth.yaml": ("security.auth",),
    "ai-spring.yaml": ("ai.agent-client.auth", "ai.agent-registry"),
    "ai-agent-spring.yaml": ("ai.agent.security",),
    "mcp-spring.yaml": ("mcp.oauth",),
    "rag-spring.yaml": ("rag.engine.api-key",),
    "user-spring.yaml": ("oauth",),
    # 第二期起各服务读共用的 fleet.security.trust-domain；rpc 下的旧键已从 Nacos 删掉（第三期计划取舍 18）。
    "fleet-security-policy.yaml": ("fleet.security.rpc.trust-domain",),
}


# 连 Nacos 的地址、命名空间、账号、口令写在三个 profile 的引导配置里当缺省值（维护者 2026-12-25 定）：拉下代码就能启动，
# 不靠开发机上的私有文件。四项都写成 ${变量:缺省值}，同名变量可以覆盖——服务器、容器与 Kubernetes 用进程环境变量，
# 开发机也可以用私有引导文件。每个 profile 只连自己的环境；账号是这个环境的应用账号 <环境名>-app，
# Nacos 管理员账号 nacos 不许当缺省值（CWE-1392）。
PROFILE_ENVIRONMENTS = {"dev": "github-dev", "test": "github-test", "prod": "github-prod"}
PROFILE_ENVIRONMENT_LITERAL = re.compile(r"(?<![a-z0-9])github[-_](?:dev|test|prod)(?![a-z0-9])", re.I)
BOOTSTRAP_PLACEHOLDER = re.compile(r"\$\{([A-Z][A-Z0-9_]*)(?::([^${}\s]*))?\}")
BOOTSTRAP_ADDRESS = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?:\d{1,5}")
# 环境还没建、没有口令可写的 profile：口令可以不带缺省值，由部署给，缺了启动失败。
PASSWORD_DEFAULT_OPTIONAL = frozenset({"prod"})
PASSWORD_DEFAULT_MIN_LENGTH = 16


def bootstrap_default(custom, key, variable, file):
    """custom.<key> 必须整个是 ${<变量>} 或 ${<变量>:<缺省值>}，让同名变量能覆盖；返回缺省值，没写就是 None。"""
    value = custom.get(key)
    match = BOOTSTRAP_PLACEHOLDER.fullmatch(value) if isinstance(value, str) else None
    assert match and match.group(1) == variable, f"{file}：custom.{key} 必须写成 ${{{variable}:<缺省值>}}"
    return match.group(2)


def check_nacos_credentials(value, profile, file):
    """返回 (账号缺省值, 口令缺省值)。报错只点名文件与键，不带出口令。"""
    custom = value["custom"]
    account = PROFILE_ENVIRONMENTS[profile] + "-app"
    username = bootstrap_default(custom, "nacos-username", "GITHUB_NACOS_USERNAME", file)
    assert username == account, f"{file}：custom.nacos-username 的缺省值必须是 {account}（本环境的应用账号，不是管理员）"
    password = bootstrap_default(custom, "nacos-password", "GITHUB_NACOS_PASSWORD", file)
    if password is None:
        assert profile in PASSWORD_DEFAULT_OPTIONAL, f"{file}：custom.nacos-password 要带本环境应用账号的口令当缺省值"
    else:
        assert len(password) >= PASSWORD_DEFAULT_MIN_LENGTH and password.lower() != "nacos", \
            f"{file}：custom.nacos-password 的缺省值是空的、太短或是默认口令"
    nacos = value["spring"]["cloud"]["nacos"]
    for kind in ("config", "discovery"):
        assert nacos[kind].get("username") == "${custom.nacos-username}", f"{file}：spring.cloud.nacos.{kind}.username"
        assert nacos[kind].get("password") == "${custom.nacos-password}", f"{file}：spring.cloud.nacos.{kind}.password"
    return username, password


def check_nacos_address(value, file):
    """返回地址缺省值（host:port）。"""
    address = bootstrap_default(value["custom"], "nacos-ip", "GITHUB_NACOS_SERVER_ADDR", file)
    assert address and BOOTSTRAP_ADDRESS.fullmatch(address), f"{file}：custom.nacos-ip 的缺省值要写成 host:port"
    return address


def check_nacos_namespace(value, text, profile, file):
    environment = PROFILE_ENVIRONMENTS[profile]
    namespace = bootstrap_default(value["custom"], "namespace", "GITHUB_NACOS_NAMESPACE", file)
    assert namespace == environment, f"{file}：custom.namespace 的缺省值必须是 {environment}，{profile} profile 只连自己的环境"
    assert "GITHUB_NACOS_DEV_" not in text, f"{file}：不再读 GITHUB_NACOS_DEV_* 旧变量"
    named = {match.group(0).lower().replace("_", "-") for match in PROFILE_ENVIRONMENT_LITERAL.finditer(text)}
    assert named <= {environment}, f"{file}：引导配置里只写本 profile 自己的环境名，出现了 {'、'.join(sorted(named - {environment}))}"


def check_bootstrap_defaults_consistent(defaults):
    """defaults：profile → 服务 → (地址, 账号, 口令) 缺省值。同一个 profile 的各服务连同一个 Nacos、同一个账号，
    缺省值必须逐项相同：换地址或口令时漏改的服务会被点名。报错不带出值。"""
    for profile, services in sorted(defaults.items()):
        for index, name in enumerate(("Nacos 地址", "账号", "口令")):
            groups = {}
            for service, values in sorted(services.items()):
                groups.setdefault(values[index], []).append(service)
            if len(groups) > 1:
                minority = sorted(service for members in sorted(groups.values(), key=len)[:-1] for service in members)
                raise AssertionError(f"application-{profile}.yml：{name}的缺省值不一致，与多数服务不同的是 {'、'.join(minority)}")


def check_resource_server_audiences(config):
    # 配了签发方（资源服务器）的模板必须显式写受众：漏写时 utils 2.0.6 起回落到 github-api，但不能依赖缺省值。
    missing = []
    for data_id, text in sorted(config.items()):
        document = yaml_json(text)
        jwt = document if isinstance(document, dict) else {}
        for part in ("spring", "security", "oauth2", "resourceserver", "jwt"):
            jwt = jwt.get(part) if isinstance(jwt, dict) else None
        if isinstance(jwt, dict) and jwt.get("issuer-uri") and not jwt.get("audiences"):
            missing.append(data_id)
    assert not missing, f"配了 issuer-uri 的模板没有写受众 audiences：{', '.join(missing)}"


def check_retired_keys(config):
    found = []
    for data_id, paths in RETIRED_KEYS.items():
        document = yaml_json(config[data_id])
        for path in paths:
            node = document
            for part in path.split("."):
                node = node.get(part) if isinstance(node, dict) else None
            if node is not None:
                found.append(f"{data_id}:{path}")
    assert not found, f"模板仍含已退役的键：{', '.join(found)}"


def check_catalog(config, catalog, retired, consumers, groups=None):
    """groups 是 dataId → 模板所在分组目录；没给的按 DEFAULT_GROUP。条目不写 group 的按清单顶层的 DEFAULT_GROUP。"""
    groups = groups or {}
    assert catalog["namespace"] == retired["namespace"] == DEFAULT_ENVIRONMENT
    assert catalog["group"] == retired["group"] == "DEFAULT_GROUP"
    entries = {entry["dataId"]: entry for entry in catalog["entries"]}
    assert len(entries) == len(catalog["entries"]), "catalog 存在重复 dataId"
    assert set(entries) == set(config) == set(consumers), "模板、catalog 与实际导入未对齐"
    old = {entry["dataId"] for entry in retired["retired"]}
    assert len(old) == len(retired["retired"]) and not old & set(entries), "旧项重复或仍在模板目录"
    for item in retired["retired"]:
        assert item["replacement"] is None or item["replacement"] in entries, "旧项替代配置缺失"
    for name, entry in entries.items():
        text = config[name]
        group = entry.get("group", catalog["group"])
        assert group in GROUPS and groups.get(name, DEFAULT_GROUP) == group, name + " 的分组不允许或与模板目录不一致"
        assert set(entry["consumers"]) == consumers[name], name + " 消费者说明未同步"
        assert entry["description"].strip() and entry["category"].strip(), name + " 缺少分类或说明"
        assert f"# dataId：{name} | group：{group} | namespace：{DEFAULT_ENVIRONMENT}" in text, name
        assert f"# 配置分类：{entry['category']}" in text, name
        purpose = re.search(r"^# 用途：(.+)$", text, re.M)
        assert purpose and entry["description"].startswith(purpose[1].rstrip("。")), name + " 说明与注释未同步"
        assert f"# 导入服务：{'、'.join(entry['consumers'])}。" in text, name


def check_model_credential_scope(config, catalog, retired):
    """历史共享模型项已退役，不得重新发布；Google 参数由 Agent 显式持有。"""
    legacy = "ai-model-secrets.yaml"
    assert legacy not in config and legacy not in {item["dataId"] for item in catalog["entries"]}, "历史共享模型不得重新进入活跃模板或 catalog"
    assert legacy in {item["dataId"] for item in retired["retired"] if item["replacement"] is None}, "历史共享模型须登记为无替代的退役项"
    agent = yaml_json(config["ai-agent-spring.yaml"])
    google = agent["spring"]["ai"]["google"]["genai"]
    assert google["api-key"] == "${GITHUB_GOOGLE_API_KEY}", "Agent Google 凭据须由本服务私有占位符提供"
    assert google["chat"]["model"] == "${GITHUB_GOOGLE_CHAT_MODEL:gemini-3.1-flash-lite}", "Agent Google 模型占位符或默认值改变"
    assert "options" not in google["chat"], "Spring AI 2.0 弃用 chat.options.*，改用 chat.model"
    assert agent["ai"]["agent"]["google"]["base-url"] == "${custom.model-google-base-url}", "Agent Google 原生基址须引用共享地址表"
    addresses = yaml_json(config[ADDRESS_TABLE])["custom"]
    assert addresses["model-google-base-url"] == "${GITHUB_GOOGLE_BASE_URL:}", "Agent Google 原生基址必须可选且默认空值"


def check_storage_credential_scope(config, catalog, retired):
    active = {entry["dataId"] for entry in catalog["entries"]}
    removed = {entry["dataId"] for entry in retired["retired"]}
    assert "storage.yaml" not in config and "storage.yaml" not in active, "历史存储连接不得重新进入活动 Nacos"
    assert "storage.yaml" in removed, "历史存储配置须登记为退役项"
    assert "oss" not in yaml_json(config["ai-spring.yaml"]).get("ai", {}), "AI 存储策略由控制台数据库维护"


TRUST_DOMAIN = re.compile(r"[a-z0-9._-]+")
SERVICE_NAME = re.compile(r"[A-Za-z0-9._-]+")
MODES = ("off", "permissive", "strict")
RESERVED_HTTP_ROUTES = ("management", "default")
# 匿名探针开关在模板里的写法：缺省关。模板各环境共用，哪个环境要开（Kubernetes 的 kubelet 探针不带客户端证书）由它自己的
# 私有环境文件给 GITHUB_FLEET_HTTP_ANONYMOUS_PROBES=true，渲染后是带引号的 "true"，服务绑定时转成布尔。
ANONYMOUS_PROBES = "${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES:false}"
# 用户上下文（第三期）：策略表一行标 user-context: required 才要求事务令牌；scope 不写就是 fleet.rpc（它包含 fleet.context）。
USER_CONTEXT_REQUIRED = "required"
SCOPE_RPC = "fleet.rpc"
SCOPE_CONTEXT = "fleet.context"
TXN_SCOPES = (SCOPE_RPC, SCOPE_CONTEXT)
# 旧的业务上下文接口（resolve）：用户上下文模式不是 strict 时资源服务器还要调它，策略表必须留着这一行（终审 Important 3）。
RESOLVE_INTERFACE = "[com.kellen.security.oauth2.SecurityContextRpcService]"
# user 的令牌服务：两个端点在 /internal/tts/** 下，策略表 HTTP 部分的 user-tts 路由只给登记的申请方与 dev-tools。
TTS_ROUTE = "user-tts"
TTS_PATHS = ["/internal/tts/**"]
TTS_EXTRA_CALLERS = ("dev-tools",)
# utils FleetOAuth2Properties 的缺省放行路径：Spring Boot 绑定列表时整体替换，服务追加时要连同这四项写全。
DEFAULT_PERMIT_PATHS = ("/actuator/health/**", "/v3/api-docs/**", "/swagger-ui/**", "/error")


def dig(value, *path):
    for part in path:
        value = value.get(part) if isinstance(value, dict) else None
    return value


IDENTITY_SECTION = {"openbao": {"uri": "${custom.openbao-uri}"}}


def check_fleet_security_policy(policy):
    """服务身份与用户上下文策略：共用信任域；RPC、内部 HTTP 与用户上下文的模式；RPC 部分的提供方与调用方、内部 HTTP 部分的调用方
    （都要能与信任域构成合法 SPIFFE ID）；RPC 每行的用户上下文三列；HTTP 路由名唯一且不占保留名、路径模式。用户上下文模式不是 off 时，
    RPC 与 HTTP 的模式都必须是 strict；不是 strict 时（没有这一节按 off），RPC 白名单里必须有旧接口 SecurityContextRpcService 那一行。

    与 utils 运行时的校验同一口径（RpcSecurityPolicySource、HttpSecurityPolicy#validate、UserContextModes、SpiffeId）；
    重复的路由名在解析 YAML 时已被拒绝。
    """
    security = policy["fleet"]["security"]
    trust_domain = security.get("trust-domain")
    assert isinstance(trust_domain, str) and TRUST_DOMAIN.fullmatch(trust_domain), "fleet.security.trust-domain 缺失或不合法"

    # 私有目录、信任包与指纹、取证方式都由部署方给进程环境变量：它们是信任根，不能让能写 Nacos 的人换掉
    assert "identity" not in security or security["identity"] == IDENTITY_SECTION, \
        "fleet.security.identity 只许放 openbao.uri，并引用共享地址表的 custom.openbao-uri"

    def mode_of(part):
        section = security.get(part)
        if section is None:
            return None
        mode = section.get("mode")
        assert isinstance(mode, str) and mode in MODES, \
            f"fleet.security.{part}.mode 必须是带引号的 {'/'.join(MODES)}：{mode!r}"
        return mode

    def service(name, where):
        assert isinstance(name, str) and SERVICE_NAME.fullmatch(name) and name not in (".", ".."), \
            f"fleet.security.{where} 不是合法的服务身份：{name!r}"

    rpc_mode, http_mode, user_context_mode = mode_of("rpc"), mode_of("http"), mode_of("user-context")
    # 同 UserContextModes：不是 off 时同一次配置快照里 RPC 与 HTTP 都必须是 strict（模板只能核对配置的模式，实际模式另受启动模式约束）
    assert user_context_mode in (None, "off") or rpc_mode == http_mode == "strict", \
        f"fleet.security.user-context.mode 是 {user_context_mode} 时，rpc.mode 与 http.mode 都必须是 strict"
    # off 下资源服务器认证走旧接口 resolve，permissive 的技术故障也退回它；表里没有的接口消费方直接拒绝发起，所以不是 strict 时
    # 这一行必须在（第三期任务 18 第 5 步在 strict 下删掉了它）。RPC 是 off 时没有接口白名单，不核
    if user_context_mode != "strict" and rpc_mode not in (None, "off"):
        resolve = (dig(security, "rpc", "services") or {}).get(RESOLVE_INTERFACE)
        assert isinstance(resolve, dict) and resolve.get("provider") == "user", \
            f"fleet.security.user-context.mode 是 {user_context_mode or "off（没写）"} 时，rpc.services 必须有 " \
            f"{RESOLVE_INTERFACE}（provider: user）：off 下资源服务器认证走它，permissive 的技术故障也退回它"
    for name, rule in (dig(security, "rpc", "services") or {}).items():
        where = f"rpc.services.{name}"
        service(rule.get("provider"), f"{where}.provider")
        for caller in rule.get("callers") or []:
            service(caller, f"{where}.callers")
        check_user_context_columns(where, rule)
    http = security.get("http")
    if http is None:
        return
    for key in ("management-callers", "default-callers"):
        for caller in http.get(key, []):
            service(caller, f"http.{key}")
    if "anonymous-probes" in http:
        # 运行时按布尔绑定（HttpSecurityPolicy#bind）。收三种写法：手写的布尔值、渲染器写回的 "true"/"false"（占位符标量渲染后带引号，
        # 与 swagger.enabled 等一样）、模板里缺省关的占位符。yes、数字、缺省开的占位符都不收，免得开关被悄悄打开或绑定失败。
        probes = http["anonymous-probes"]
        assert isinstance(probes, bool) or probes in ("true", "false", ANONYMOUS_PROBES), \
            f"fleet.security.http.anonymous-probes 只能是 true 或 false，模板里写成 {ANONYMOUS_PROBES}：{probes!r}"
    for name, route in (http.get("routes") or {}).items():
        assert name not in RESERVED_HTTP_ROUTES, f"fleet.security.http.routes.{name} 占用了保留的路由名 {name}"
        service(route.get("service"), f"http.routes.{name}.service")
        paths = route.get("paths") or []
        assert paths and all(isinstance(path, str) and path.startswith("/") for path in paths), \
            f"fleet.security.http.routes.{name}.paths 必须是非空的、以 / 开头的路径模式"
        for caller in route.get("callers", []):
            service(caller, f"http.routes.{name}.callers")


def check_anonymous_probes_template(policy):
    """模板里的匿名探针开关只能是缺省关的占位符：写死 true 会让每个环境都放行没有证书的探针，写死 false 则哪个环境都开不了。"""
    probes = dig(policy, "fleet", "security", "http", "anonymous-probes")
    assert probes == ANONYMOUS_PROBES and not isinstance(probes, bool), \
        f"fleet.security.http.anonymous-probes 在模板里必须写成 {ANONYMOUS_PROBES}：{probes!r}"


def check_user_context_columns(where, rule):
    """策略表一行的用户上下文三列（同 RpcSecurityPolicySource#validateUserContext）：user-context 只认 required，拼错的值不能悄悄
    变成“不要求”；scope 与 methods 只在 required 的行有意义；scope 只许两种范围；列出的方法都要有权限码。"""
    user_context = rule.get("user-context")
    blank = user_context is None or (isinstance(user_context, str) and not user_context.strip())
    assert blank or user_context == USER_CONTEXT_REQUIRED, \
        f"fleet.security.{where}.user-context 只认 {USER_CONTEXT_REQUIRED}：{user_context!r}"
    if blank:
        assert rule.get("scope") is None and not rule.get("methods"), \
            f"fleet.security.{where} 写了 scope 或 methods，但没有标 user-context: {USER_CONTEXT_REQUIRED}"
        return
    scope = rule.get("scope")
    assert scope is None or scope in TXN_SCOPES, f"fleet.security.{where}.scope 只许 {' 或 '.join(TXN_SCOPES)}：{scope!r}"
    for method, method_rule in (rule.get("methods") or {}).items():
        authority = method_rule.get("authority") if isinstance(method_rule, dict) else None
        assert isinstance(method, str) and method.strip() and isinstance(authority, str) and authority.strip(), \
            f"fleet.security.{where}.methods 里的 {method!r} 缺少 authority"


def requester_scopes(policy):
    """按策略表推出每个申请方要的范围（第三期计划取舍 7）：是某个要求用户上下文、范围 fleet.rpc 的接口的调用方就要 fleet.rpc，
    只调 fleet.context 接口的要 fleet.context。"""
    scopes = {}
    for rule in (dig(policy, "fleet", "security", "rpc", "services") or {}).values():
        if rule.get("user-context") != USER_CONTEXT_REQUIRED:
            continue
        scope = rule.get("scope") or SCOPE_RPC
        for caller in rule.get("callers") or []:
            if scope == SCOPE_RPC or caller not in scopes:
                scopes[caller] = scope
    return scopes


def resource_server_audiences(templates):
    """各服务 <服务>-spring.yaml 里资源服务器认的访问令牌受众：服务名 → 受众列表；没配受众的服务不在里面。"""
    found = {}
    for data_id, text in sorted(templates.items()):
        if not data_id.endswith("-spring.yaml"):
            continue
        audiences = dig(yaml_json(text), "spring", "security", "oauth2", "resourceserver", "jwt", "audiences")
        if isinstance(audiences, str):
            audiences = [audience.strip() for audience in audiences.split(",") if audience.strip()]
        if audiences:
            found[data_id.removesuffix("-spring.yaml")] = list(audiences)
    return found


def check_tts_registry(policy, tts, audiences):
    """user 令牌服务的调用方登记表（user-spring.yaml 的 fleet.security.tts.requesters）：登记的服务与范围恰好等于策略表推出的
    （少了申请不到，多了是多给）；登记的受众都在该服务资源服务器认的受众里（设计稿“实施时逐个核对”）；策略表 HTTP 部分的 user-tts
    路由只给 user 的 /internal/tts/**，调用方是登记的服务加 dev-tools。"""
    requesters = (tts or {}).get("requesters") or {}
    expected = requester_scopes(policy)
    missing = sorted(expected.keys() - requesters.keys())
    extra = sorted(requesters.keys() - expected.keys())
    assert not missing, f"fleet.security.tts.requesters 没有登记要申请事务令牌的服务：{', '.join(missing)}"
    assert not extra, f"fleet.security.tts.requesters 多登记了不调用要求用户上下文的接口的服务：{', '.join(extra)}"
    for name, entry in sorted(requesters.items()):
        scopes = entry.get("scopes")
        assert scopes == [expected[name]], \
            f"fleet.security.tts.requesters.{name}.scopes 应为 [{expected[name]}]（按策略表推出）：{scopes!r}"
        registered = entry.get("audiences") or []
        assert registered and set(registered) <= set(audiences.get(name, [])), \
            f"fleet.security.tts.requesters.{name}.audiences 不在 {name}-spring.yaml 资源服务器认的受众里：{registered!r}"
    route = dig(policy, "fleet", "security", "http", "routes", TTS_ROUTE)
    assert route, f"fleet.security.http.routes.{TTS_ROUTE} 缺失"
    assert route.get("service") == "user" and route.get("paths") == TTS_PATHS, \
        f"fleet.security.http.routes.{TTS_ROUTE} 只给 user 的 {', '.join(TTS_PATHS)}"
    callers = route.get("callers") or []
    assert len(callers) == len(set(callers)) and set(callers) == set(requesters) | set(TTS_EXTRA_CALLERS), \
        f"fleet.security.http.routes.{TTS_ROUTE}.callers 应为登记的服务加 {', '.join(TTS_EXTRA_CALLERS)}：{callers!r}"


def check_user_permit_paths(user):
    """user 的资源服务器放行路径（第三期计划取舍 21）：缺省四项写全，再加令牌服务的 /internal/tts/**，不多放别的路径。
    令牌端点与公钥集合不要访问令牌，靠策略表的 user-tts 路由（mTLS）与端点自己的调用方认证保护。"""
    paths = dig(user, "fleet", "security", "oauth2", "permit-paths")
    if isinstance(paths, str):
        paths = [path.strip() for path in paths.split(",")]
    expected = [*DEFAULT_PERMIT_PATHS, *TTS_PATHS]
    assert isinstance(paths, list) and sorted(paths) == sorted(expected), \
        f"user-spring.yaml 的 fleet.security.oauth2.permit-paths 应为缺省四项加 {', '.join(TTS_PATHS)}：{paths!r}"


def check_parameter_comments(source):
    """通过 YAML 节点定位参数，避免把字符串中的冒号误识别为键。"""
    result = subprocess.run(["ruby", "-ryaml", "-rjson", "-e", """
      rows = []
      visit = lambda do |node|
        if node.is_a?(Psych::Nodes::Mapping)
          node.children.each_slice(2) do |key, value|
            if value.is_a?(Psych::Nodes::Scalar) || value.is_a?(Psych::Nodes::Sequence)
              rows << key.start_line
            end
            visit.call(value)
          end
        else
          (node.children || []).each { |child| visit.call(child) }
        end
      end
      visit.call(Psych.parse_stream(STDIN.read))
      puts JSON.generate(rows)
    """], input=source, capture_output=True, text=True)
    assert result.returncode == 0, "YAML 无法解析；原文不输出"
    lines = source.splitlines()
    for line in json.loads(result.stdout):
        previous = line - 1
        while previous >= 0 and not lines[previous].strip():
            previous -= 1
        assert previous >= 0 and lines[previous].lstrip().startswith("#"), f"参数缺少说明，行 {line + 1}"


def effective_configuration(imports, templates):
    """合并映射并保留列表整体及标量类型，用于核对配置移动前后的有效值。"""
    def merge(left, right):
        if not isinstance(left, dict) or not isinstance(right, dict):
            return right
        combined = dict(left)
        for key, value in right.items():
            combined[key] = merge(combined[key], value) if key in combined else value
        return combined
    result = {}
    for item in imports:
        result = merge(result, yaml_json(templates[import_dataid(item)]))
    return result


def check_consolidation_baseline(baseline_file):
    """核对 Git 外的整理前模板快照；不接触真实 Nacos 值，不连接服务。"""
    before = json.loads(baseline_file.read_text())
    after = {file.name: read_template(file) for file in CONFIG.iterdir()}
    retired = json.loads(read_template(CONFIG.parent / "retired-dataids.json"))["retired"]
    removed = {item["dataId"] for item in retired}
    expected_profiles = {f"{service}/src/main/resources/application-{environment}.yml"
                         for service in SERVICES for environment in ("dev", "test", "prod")}
    assert set(before["profiles"]) == expected_profiles, "旧快照必须覆盖全部 27 个 profile"
    assert set(after) - set(before["templates"]) <= {LOCAL_CANARY_DATA_ID}, "新增项超出个人灰度 dataId"
    assert set(before["templates"]) - set(after) <= removed, "旧快照包含缺失或未经登记的 dataId"
    for relative, original in before["profiles"].items():
        old_documents = yaml_documents(original)
        new_documents = yaml_documents((ROOT / relative).read_text())
        old, new = old_documents[0], new_documents[0]
        added_canary = LOCAL_CANARY_DATA_ID not in before["templates"] and (
            new["spring"]["config"]["import"][-1:] == [LOCAL_CANARY_IMPORT])
        if added_canary:
            assert relative.endswith("application-dev.yml"), relative
            check_local_canary_profile(relative.split("/", 1)[0], "dev", new_documents)
        else:
            assert old_documents[1:] == new_documents[1:], relative + " 附加引导文档发生变化"
        old_imports = old["spring"]["config"].pop("import")
        new_imports = new["spring"]["config"].pop("import")
        if added_canary:
            new_imports = new_imports[:-1]
        assert json.dumps(old, sort_keys=True) == json.dumps(new, sort_keys=True), relative + " 引导键发生变化"
        assert new_imports == [item for item in old_imports if import_dataid(item) not in removed], relative + " 导入次序或选项改变"
        old_ids = [import_dataid(item) for item in old_imports]
        for entry in retired:
            if entry["dataId"] not in old_ids:
                continue
            if entry.get("kind") == "monitoring-retirement":
                continue
            if entry["replacement"] is None:
                assert yaml_json(before["templates"][entry["dataId"]]) == {}, "移除项不是空映射"
            else:
                index = old_ids.index(entry["dataId"])
                assert old_ids[index + 1] == entry["replacement"], "被合并项原先并不相邻"
                assert old_imports[index].replace(entry["dataId"], entry["replacement"], 1) == old_imports[index + 1], "导入刷新或必需性不同"
        old_effective = effective_configuration(old_imports, before["templates"])
        new_effective = effective_configuration(new_imports, after)
        if "rag-spring.yaml" in [import_dataid(item) for item in new_imports]:
            hybrid = new_effective["rag"]["vector"].get("hybrid-write-enabled")
            if "hybrid-write-enabled" not in old_effective.get("rag", {}).get("vector", {}):
                new_effective["rag"]["vector"].pop("hybrid-write-enabled")
            assert hybrid == "${GITHUB_RAG_HYBRID_WRITE_ENABLED:false}", "新增混合写入开关必须默认关闭"
        # 本批明确退役的配置可变化；其余仍按逐键/类型/列表顺序比较。
        old_management = old_effective.get("management", {})
        if "tracing" in old_management:
            assert old_management.pop("tracing") == {"enabled": False}, "旧 tracing 配置不是已知关闭值"
        old_spring = old_effective.get("spring", {})
        if "boot" in old_spring:
            assert old_spring.pop("boot") == {"admin": {"client": {"enabled": False}}}, "旧 Admin 配置不是已知关闭值"
        new_management = new_effective.get("management", {})
        assert new_management["endpoints"]["web"]["exposure"]["include"] == "health,info,prometheus"
        new_management["endpoints"]["web"]["exposure"]["include"] = "health,info"
        approved_metrics = {
            "tags": {"application": "${spring.application.name}", "environment": DEFAULT_ENVIRONMENT},
            "distribution": {"percentiles-histogram": {"http.server.requests": True}},
        }
        # 精确叶子与 JSON 类型匹配：拒绝全局 histogram、其它 meter 和 1/字符串冒充布尔值。
        assert json.dumps(new_management.pop("metrics"), sort_keys=True) == json.dumps(approved_metrics, sort_keys=True), "metrics 存在未经核准的键、类型或值"
        for logger in ("org.springframework.ai.chat.model.MessageAggregator",
                       "org.springframework.ai.model.observation.ErrorLoggingObservationHandler"):
            assert new_effective["logging"]["level"].pop(logger) == "OFF", "Spring AI敏感异常日志必须关闭"
        logging = new_effective["logging"].pop("structured")
        approved_logging = {
            "ecs": {"service": {"name": "${spring.application.name:unknown}",
                                  "version": "${spring.application.version:unknown}",
                                  "environment": DEFAULT_ENVIRONMENT}},
            "json": {"include": APPROVED_STRUCTURED_INCLUDE,
                     "context": {"include": False}},
        }
        # 只豁免完整匹配的新增树；额外输出、JSON规则、键和类型变化都必须失败。
        assert json.dumps(logging, sort_keys=True) == json.dumps(approved_logging, sort_keys=True), "structured logging 存在未经核准的键、类型或值"
        if "rag" in old_effective:
            for key in ("retrieval-enabled", "graph-enabled"):
                assert old_effective["rag"]["engine"].pop(key, False) is False, "旧 Engine 开关不是已知关闭值"
        assert json.dumps(old_effective, sort_keys=True) == json.dumps(new_effective, sort_keys=True), relative + " 未授权有效配置变化"
    print(f"PASS: {len(before['profiles'])} profile 的参数类型、值、列表及保留导入次序等价；仅允许已核混合写入与观测/旧RAG退役差异")


def route_predicates(route):
    """路由的 Path 模式与 Method 列表（没有 Method 断言时为 None）；其它断言认不得，报错而不是当成满足。"""
    patterns, methods = [], None
    for predicate in route["predicates"]:
        name, _, argument = predicate.partition("=")
        if name == "Path":
            patterns += [pattern.strip() for pattern in argument.split(",")]
        elif name == "Method":
            methods = {method.strip().upper() for method in argument.split(",")}
        else:
            raise AssertionError("未支持的路由断言，需要扩展契约检查：" + route["id"])
    return patterns, methods


def path_matches(pattern, path):
    """Path 断言的有限语法：固定区段、整段的 *（恰好一段），以及结尾的 /**；其它写法报错，不静默当成不匹配。"""
    tail = pattern.endswith("/**")
    expected = (pattern[:-3] if tail else pattern).split("/")
    assert all(part == "*" or re.fullmatch(r"[A-Za-z0-9_.~-]*", part) for part in expected), "未支持的路径模式：" + pattern
    actual = path.split("/")
    if len(actual) < len(expected) or not tail and len(actual) != len(expected):
        return False
    return all(part == "*" and value or part == value for part, value in zip(expected, actual))


def matching_route(path, routes, method):
    """按 Spring Cloud Gateway 的规则选路由：order 升序（相同时保持列表顺序），断言全部满足的第一条；没有就是 None。
    method 为 None 表示不在任何 Method 断言里的方法。"""
    for route in sorted(routes, key=lambda item: item.get("order", 0)):
        patterns, methods = route_predicates(route)
        if not any(path_matches(pattern, path) for pattern in patterns):
            continue
        if methods is None or method is not None and method.upper() in methods:
            return route
    return None


def route_destination(path, routes, method=None):
    """路径（和请求方法）转发到哪：(目标, 下游路径)。不给方法时（前端静态核对不知道方法），按方法拆开的每种方法与其余方法各算一遍，
    能到达的去向必须相同，否则报错，要求补上方法再核对。"""
    if method is not None:
        candidates = [method]
    else:
        split = {name for route in routes for name in (route_predicates(route)[1] or ())}
        candidates = sorted(split) + [None]
    destinations = set()
    for candidate in candidates:
        route = matching_route(path, routes, candidate)
        if route is None:
            continue
        downstream = path
        for rule in route.get("filters", []):
            if not isinstance(rule, str) or not rule.startswith("StripPrefix="):
                raise AssertionError("未支持的路径过滤器，需要扩展契约检查：" + route["id"])
            count = int(rule.split("=", 1)[1])
            downstream = "/" + "/".join(downstream.lstrip("/").split("/")[count:])
        destinations.add((route["uri"], downstream))
    if not destinations:
        raise AssertionError("没有网关路由：" + path)
    assert len(destinations) == 1, "同一路径按请求方法转发到不同去向，核对时需要给出请求方法：" + path
    return destinations.pop()


def check_route(path, service, controller_roots, routes):
    target, downstream = route_destination(path, routes)
    assert target == "lb://" + service, (path, target, service)
    assert any(downstream == base or downstream.startswith(base.rstrip("/") + "/")
               for base in controller_roots), (path, downstream, service)


def source_literals(source):
    """只分离注释和字符串，不执行 TS/Java；供下面的有限路径语法使用。"""
    assert "FLEET_LITERAL_" not in source, "源码使用了校验器保留标识"
    masked, literals, index = [], {}, 0
    while index < len(source):
        if source.startswith("//", index):
            end = source.find("\n", index)
            index = len(source) if end < 0 else end
        elif source.startswith("/*", index):
            end = source.find("*/", index + 2)
            assert end >= 0, "源码注释未闭合"
            masked.append(" "); index = end + 2
        elif source[index] in "'\"`":
            quote, start = source[index], index + 1
            index = start
            while index < len(source) and source[index] != quote:
                index += 2 if source[index] == "\\" else 1
            assert index < len(source), "源码字符串未闭合"
            token = f"FLEET_LITERAL_{len(literals)}"
            literals[token] = (quote, source[start:index])
            masked.append(token); index += 1
        else:
            masked.append(source[index]); index += 1
    return "".join(masked), literals


def literal_route(token, literals):
    """Java 控制器注解里的路径字面量；只认固定区段与 {名字} 参数。"""
    quote, value = literals[token]
    assert "\\" not in value, "未支持的路径转义表达式"
    assert quote != "`", "控制器路径不支持模板字面量"
    segment = r"(?:[A-Za-z0-9_.~-]+|\{[A-Za-z_$][A-Za-z0-9_$]*\})"
    assert re.fullmatch("/" + segment + "(?:/" + segment + ")*", value), "未支持的路径或动态参数表达式"
    assert not any(part in (".", "..") for part in value.split("/")), "路径不能包含跳转区段"
    return value


def top_level_parts(argument):
    """注解参数按顶层逗号拆分，数组 {...} 里的逗号不拆。"""
    parts, depth, start = [], 0, 0
    for position, character in enumerate(argument):
        if character == "{":
            depth += 1
        elif character == "}":
            depth -= 1
            assert depth >= 0, "控制器注解数组未闭合"
        elif character == "," and depth == 0:
            parts.append(argument[start:position].strip())
            start = position + 1
    assert depth == 0, "控制器注解数组未闭合"
    parts.append(argument[start:].strip())
    return [part for part in parts if part]


def check_controller_endpoint(path, controllers):
    """核对新模块的当前 Java 注解路径；仍不代表目标环境已部署或请求成功。"""
    normalize = lambda value: re.sub(r"\{[^/{}]+\}", "{}", value)
    endpoints = set()
    for base, source in controllers:
        if path != base and not path.startswith(base.rstrip("/") + "/"):
            continue
        masked, literals = source_literals(source)
        for mapping in re.finditer(r"@(?:Get|Post|Put|Delete|Patch)Mapping\b", masked):
            rest = masked[mapping.end():].lstrip()
            suffix = ""
            if rest.startswith("("):
                end = rest.find(")")
                assert end >= 0, "控制器路径注解未闭合"
                argument = rest[1:end].strip()
                if argument:
                    path_token, attributes = None, set()
                    for part in top_level_parts(argument):
                        if re.fullmatch(r"FLEET_LITERAL_\d+", part):
                            name, value = "path", part
                        else:
                            attribute = re.fullmatch(r"(path|value|consumes|produces|params|headers)\s*=\s*(.+)", part, re.S)
                            assert attribute, "未支持的控制器路径注解，不能猜测路径"
                            name, value = attribute.groups()
                            name = "path" if name == "value" else name
                        assert name not in attributes, "控制器路径注解存在重复字段"
                        attributes.add(name)
                        if name == "path":
                            assert re.fullmatch(r"FLEET_LITERAL_\d+", value), "控制器路径必须是明确字符串"
                            path_token = value
                        elif name in ("params", "headers"):
                            # 请求参数与请求头条件只决定同一路径上选哪个方法，不改变路径；值只认字符串或字符串数组。
                            assert re.fullmatch(r"(?:FLEET_LITERAL_\d+|\{\s*FLEET_LITERAL_\d+(?:\s*,\s*FLEET_LITERAL_\d+)*\s*\})", value), \
                                "未支持的控制器请求条件声明"
                        else:
                            media = r"(?:MediaType\.[A-Z_]+|FLEET_LITERAL_\d+)"
                            assert re.fullmatch(media + r"|\{\s*" + media + r"(?:\s*,\s*" + media + r")*\s*\}", value), "未支持的控制器媒体类型声明"
                    if path_token:
                        suffix = literal_route(path_token, literals)
            endpoints.add(normalize(base.rstrip("/") + suffix))
    assert normalize(path) in endpoints, "新增前端路径没有对应的当前控制器注解"


# admin-web 1.2.5 起的多应用结构：各应用的接口在 apps/<应用>/src/services，会话接口在 packages/auth。
FRONTEND_REQUEST_SOURCES = ("apps/system/src/services", "apps/message/src/services", "apps/ai/src/services",
                            "apps/rag/src/services", "packages/auth/src/endpoints.ts")
# 路径前缀归属的服务：前端约定（即 1.2.4 的 USER/MESSAGE/AI/RAG_SERVICE_PREFIX），独立于网关路由表，长前缀在前。
FRONTEND_PATH_SERVICES = (("/api/rag/", "rag"), ("/api/ai/", "ai"), ("/message/", "message"), ("/auth/", "user"))
# 网关 BFF 自己处理、不转发到后端服务的路径。
GATEWAY_LOCAL_PATHS = frozenset({"/logout"})
# axios 实例（client）与 @admin-web/api 的 createServiceClient（api）上的请求方法。
REQUEST_METHODS = frozenset({"get", "post", "put", "patch", "delete", "request", "getPage", "getList", "remove"})
IDENTIFIER = r"[A-Za-z_$][A-Za-z0-9_$]*"


def matching(masked, index, opening, closing):
    """index 指向 opening；返回与之配对的 closing 的位置（字符串已遮住，不会误配）。"""
    depth = 0
    for position in range(index, len(masked)):
        if masked[position] == opening:
            depth += 1
        elif masked[position] == closing:
            depth -= 1
            if depth == 0:
                return position
    raise AssertionError("括号未闭合")


def after_generic(masked, index):
    """跳过紧跟的泛型参数 <...>（可嵌套），返回其后第一个非空白字符的位置。"""
    while index < len(masked) and masked[index].isspace():
        index += 1
    if index < len(masked) and masked[index] == "<":
        depth, position = 0, index
        while position < len(masked):
            if masked.startswith("=>", position):
                position += 2
                continue
            if masked[position] == "<":
                depth += 1
            elif masked[position] == ">":
                depth -= 1
                if depth == 0:
                    index = position + 1
                    break
            position += 1
        else:
            raise AssertionError("泛型参数未闭合")
        while index < len(masked) and masked[index].isspace():
            index += 1
    return index


def first_argument(masked, opening):
    """opening 指向调用的 '('；返回第一个参数的源码（顶层逗号或右括号之前）。"""
    depth = 0
    for position in range(opening + 1, len(masked)):
        character = masked[position]
        if character in "([{":
            depth += 1
        elif character in ")]}":
            if depth == 0:
                return masked[opening + 1:position].strip()
            depth -= 1
        elif character == "," and depth == 0:
            return masked[opening + 1:position].strip()
    raise AssertionError("调用括号未闭合")


def frontend_route(token, literals, constants):
    """前端路径字面量：模板里的路径常量照值代入，参数（标识符、segment()/encodeURIComponent() 包一个标识符）记为 {}。"""
    quote, value = literals[token]
    assert "\\" not in value, "未支持的路径转义表达式"
    if quote == "`":
        def parameter(match):
            expression = match[1].strip()
            if expression in constants:
                return constants[expression]
            chain = IDENTIFIER + r"(?:\." + IDENTIFIER + ")*"
            assert re.fullmatch(r"(?:(?:segment|encodeURIComponent)\(\s*" + chain + r"\s*\)|" + chain + ")", expression), \
                "未支持的路径参数表达式：" + expression
            return "{}"
        value = re.sub(r"\$\{([^{}]*)\}", parameter, value)
    segment = r"(?:[A-Za-z0-9_.~-]+|\{\})"
    assert re.fullmatch("/" + segment + "(?:/" + segment + ")*", value), "未支持的路径表达式：" + value
    assert not any(part in (".", "..") for part in value.split("/")), "路径不能包含跳转区段"
    return value


def frontend_requests(source, name):
    """返回一个前端文件里每个请求的网关路径；遇到解析不了的网络调用就失败，不报告部分覆盖。"""
    masked, literals = source_literals(source)
    assert not re.search(r"\b(?:fetch|XMLHttpRequest|EventSource|WebSocket)\b|\baxios\s*\.", masked), \
        name + "：未支持的网络表达式，不能只校验部分路径"
    constants = {}
    for match in re.finditer(r"\bconst\s+(" + IDENTIFIER + r")\s*=\s*(FLEET_LITERAL_\d+)\s*;", masked):
        _, value = literals[match[2]]
        if value.startswith("/"):
            assert "${" not in value, name + "：路径常量不能含表达式"
            constants[match[1]] = value

    def path_of(argument):
        if re.fullmatch(r"FLEET_LITERAL_\d+", argument):
            return frontend_route(argument, literals, constants)
        assert argument in constants, name + "：请求路径必须是字面量或模块里的路径常量：" + argument
        return constants[argument]

    def url_of(argument):
        assert argument.startswith("{") and argument.endswith("}"), name + "：请求配置必须是对象字面量"
        urls = re.findall(r"\burl\s*:\s*([^,}]+)", argument)
        assert len(urls) == 1 and re.fullmatch(r"FLEET_LITERAL_\d+", urls[0].strip()), name + "：请求配置的 url 必须是唯一的路径字面量"
        return frontend_route(urls[0].strip(), literals, constants)

    # 本地辅助函数：第一个形参是请求配置，函数体里用 client.request 发出（原样，或把 url 拼在路径常量后）。
    helpers, spans = {}, []
    for match in re.finditer(r"\bfunction\s+(" + IDENTIFIER + r")\s*(?:<[^()]*>)?\s*\(\s*(" + IDENTIFIER + r")\s*:", masked):
        opening = masked.index("(", match.start(1))
        body = masked.index("{", matching(masked, opening, "(", ")"))
        end = matching(masked, body, "{", "}")
        calls = list(re.finditer(r"\bclient\s*\.\s*request\b", masked[body:end]))
        if not calls:
            continue
        assert len(calls) == 1, name + "：辅助函数只能发出一个请求"
        position = after_generic(masked, body + calls[0].end())
        assert masked[position] == "(", name + "：辅助函数的请求无法解析"
        argument, config = first_argument(masked, position), match[2]
        if argument == config:
            base = ""
        else:
            assert argument.startswith("{") and re.search(r"\.\.\.\s*" + config + r"\b", argument), name + "：辅助函数必须原样转发请求配置"
            urls = re.findall(r"\burl\s*:\s*(FLEET_LITERAL_\d+)", argument)
            assert len(urls) == 1, name + "：辅助函数的 url 必须是唯一的模板"
            joined = re.fullmatch(r"\$\{(" + IDENTIFIER + r")\}\$\{" + config + r"\.url\}", literals[urls[0]][1])
            assert literals[urls[0]][0] == "`" and joined and joined[1] in constants, name + "：辅助函数的 url 必须是路径常量加 config.url"
            base = constants[joined[1]]
        helpers[match[1]] = base
        spans.append((body, end))

    paths = []
    for match in re.finditer(r"\b(client|api)\s*\.\s*(" + IDENTIFIER + r")", masked):
        if any(start <= match.start() <= end for start, end in spans):
            continue
        position = after_generic(masked, match.end())
        if position >= len(masked) or masked[position] != "(":
            continue
        assert match[2] in REQUEST_METHODS, name + "：未支持的请求方法 " + match[1] + "." + match[2]
        argument = first_argument(masked, position)
        paths.append(url_of(argument) if match[2] == "request" else path_of(argument))
    for helper, base in helpers.items():
        for match in re.finditer(r"\b" + re.escape(helper) + r"\b", masked):
            if re.search(r"\bfunction\s*$", masked[:match.start()]):
                continue
            position = after_generic(masked, match.end())
            if position < len(masked) and masked[position] == "(":
                paths.append(base + url_of(first_argument(masked, position)))
    return paths


def frontend_service(path):
    for prefix, service in FRONTEND_PATH_SERVICES:
        if path.startswith(prefix):
            return service
    raise AssertionError("前端路径不属于任何已知服务：" + path)


def check_frontend_routes(root, routes):
    """前端每个请求都要经网关路由到前缀所属的服务，且落在该服务某个控制器的注解路径上；返回核对的不同路径数。"""
    web = Path(root) / "admin-web"
    controllers = {}

    def service_controllers(service):
        if service not in controllers:
            found = []
            for file in sorted((Path(root) / service / "src/main/java").rglob("*.java")):
                source = file.read_text()
                if "@RestController" in source:
                    match = re.search(r'@RequestMapping\(\s*(?:(?:value|path)\s*=\s*)?"([^"\n]+)"', source)
                    if match:
                        found.append((match[1], source))
            assert found, "服务没有带根路径的控制器：" + service
            controllers[service] = found
        return controllers[service]

    checked = set()
    for relative in FRONTEND_REQUEST_SOURCES:
        location = web / relative
        files = [location] if location.suffix == ".ts" else sorted(location.glob("*.ts"))
        paths = []
        for file in files:
            if file.is_file():
                paths += frontend_requests(file.read_text(), str(file.relative_to(web)))
        assert paths, "前端结构变了，没有找到请求：admin-web/" + relative
        for path in paths:
            if path in GATEWAY_LOCAL_PATHS:
                continue
            service = frontend_service(path)
            found = service_controllers(service)
            check_route(path, service, {base for base, _ in found}, routes)
            _, downstream = route_destination(path, routes)
            check_controller_endpoint(downstream, found)
            checked.add(path)
    return len(checked)


def check_entity_tables(root, inventory):
    """每个 @TableName 引用的表都必须由本服务的 Flyway 迁移建出；缺了就报出服务与表名。"""
    for service, tables in inventory.items():
        used = set()
        for file in (Path(root) / service / "src/main/java").rglob("*.java"):
            used.update(re.findall(r'@TableName\([^\n]*?"([^"\n]+)"', file.read_text()))
        assert used <= tables, (service, sorted(used - tables))


ENVIRONMENT_LITERAL = re.compile(r"github[-_]dev", re.I)


def check_environment_tokens(files):
    """模板与清单里的环境名只能写成记号：写死了就建不出第二个环境。记号写错（换不掉）同样算错。"""
    for file in files:
        text = Path(file).read_text()
        assert not ENVIRONMENT_LITERAL.search(text), f"{Path(file).name}：环境名要写成 ${{FLEET_ENV}} 这类记号，不能写死"
        try:
            apply_environment_name(text, DEFAULT_ENVIRONMENT)
        except ValueError as error:
            raise AssertionError(f"{Path(file).name}：{error}") from None


ADDRESS_TABLE = "reuse-configuration.yaml"
# 地址表里不是地址的键：RPC 分组只是跟着共用。
NOT_ADDRESSES = {"dubbo-group"}
ADDRESS_PLACEHOLDER = re.compile(r"\$\{GITHUB_[A-Z0-9_]*_(?:HOST|PORT|URL|URI|ADDR|ENDPOINT|ORIGINS)(?::[^}]*)?\}")
HOST_LITERAL = re.compile(r"\blocalhost\b|(?<![\d.])\d{1,3}(?:\.\d{1,3}){3}(?![\d.])")
# lb:// 后面是服务发现名；协议后面直接接 ${custom.*} 的是拼接，都不算写死。
URL_LITERAL = re.compile(r"\b(?!lb://)[a-z][a-z0-9+.\-]*://(?!\$\{custom\.)")
ADDRESS_TABLE_VALUE = re.compile(r"\$\{GITHUB_[A-Z0-9_]+(?::(?:\d{1,5}|https://[^}]+)?)?\}")


def check_addresses_centralized(templates):
    """地址与端口只写在共享地址表一份里，其余模板用 ${custom.*} 引用；换服务器、换 IP 或端口时只有这一份变。"""
    for name, text in sorted(templates.items()):
        if name == ADDRESS_TABLE:
            continue
        for number, line in enumerate(text.splitlines(), 1):
            if line.lstrip().startswith("#"):
                continue
            assert not any(pattern.search(line) for pattern in (ADDRESS_PLACEHOLDER, HOST_LITERAL, URL_LITERAL)), \
                f"{name}:{number} 里有地址或端口，应写进 {ADDRESS_TABLE} 再用 ${{custom.*}} 引用"
    for key, value in yaml_json(templates[ADDRESS_TABLE])["custom"].items():
        if key in NOT_ADDRESSES:
            continue
        assert isinstance(value, str) and ADDRESS_TABLE_VALUE.fullmatch(value) and not HOST_LITERAL.search(value), \
            f"{ADDRESS_TABLE} 的 custom.{key} 要整个取自 ${{GITHUB_*}}；缺省值只许为空、标准端口或 https 公开入口"


def load_templates():
    """全部 Nacos 模板（dataId → 正文，环境记号按开发环境替换）与各自的分组。"""
    templates, groups = {}, {}
    for group in GROUPS:
        for file in sorted((NACOS / group).iterdir()):
            assert file.name not in templates, file.name + " 在多个分组里重复"
            templates[file.name] = read_template(file)
            groups[file.name] = group
    return templates, groups


def check():
    imported = set()
    consumers = {}
    bootstrap_defaults = {}
    templates, template_groups = load_templates()
    check_environment_tokens(file for file in sorted(NACOS.rglob("*")) if file.suffix in (".yaml", ".yml", ".json"))
    for service in SERVICES:
        resources = ROOT / service / "src/main/resources"
        main = yaml_json((resources / "application.yml").read_text())
        assert main["spring"]["profiles"]["active"] == "${APP_ENV:dev}", service
        for environment in ("dev", "test", "prod"):
            file = resources / f"application-{environment}.yml"
            text = file.read_text()
            documents = yaml_documents(text)
            check_local_canary_profile(service, environment, documents)
            value = documents[0]
            check_nacos_namespace(value, text, environment, file)
            address = check_nacos_address(value, file)
            assert "cfbf4c42-" not in text and "${NACOS_NAMESPACE" not in text, file
            bootstrap_defaults.setdefault(environment, {})[service] = (
                address, *check_nacos_credentials(value, environment, file))
            nacos = value["spring"]["cloud"]["nacos"]
            for kind in ("config", "discovery"):
                assert nacos[kind]["namespace"] == "${custom.namespace}", file
                assert nacos[kind]["server-addr"] == "${custom.nacos-ip}", file
            imports = value["spring"]["config"]["import"]
            targets = [import_target(item) for item in imports]
            for group, name in targets:
                assert template_groups.get(name, group) == group, f"{file}: {name} 的导入分组与模板目录不一致"
            ids = [name for _, name in targets]
            assert len(ids) == len(set(ids)), file
            imported.update(ids)
            for name in ids:
                consumers.setdefault(name, set()).add(service)
    assert imported == set(templates), imported
    check_bootstrap_defaults_consistent(bootstrap_defaults)
    for name, text in templates.items():
        yaml_json(text)
        check_parameter_comments(text)
        assert not re.search(r"cfbf4c42-|meilianshuke\.com|hz2y\.com", text), name
    check_addresses_centralized(templates)
    check_local_canary_template(read_template(CONFIG / LOCAL_CANARY_DATA_ID))
    check_catalog(templates,
                  json.loads(read_template(CONFIG.parent / "catalog.json")),
                  json.loads(read_template(CONFIG.parent / "retired-dataids.json")), consumers, template_groups)
    check_model_credential_scope(templates,
                                 json.loads(read_template(CONFIG.parent / "catalog.json")),
                                 json.loads(read_template(CONFIG.parent / "retired-dataids.json")))
    gateway = yaml_json(read_template(CONFIG / "gateway-spring.yaml"))
    routes = gateway["spring"]["cloud"]["gateway"]["server"]["webflux"]["routes"]
    frontend_paths = check_frontend_routes(ROOT, routes)
    check_storage_credential_scope(templates,
                                   json.loads(read_template(CONFIG.parent / "catalog.json")),
                                   json.loads(read_template(CONFIG.parent / "retired-dataids.json")))
    check_retired_keys(templates)
    check_resource_server_audiences(templates)
    policy = yaml_json(read_template(NACOS / "FLEET_SECURITY" / "fleet-security-policy.yaml"))
    check_fleet_security_policy(policy)
    check_anonymous_probes_template(policy)
    user = yaml_json(read_template(CONFIG / "user-spring.yaml"))
    check_tts_registry(policy, dig(user, "fleet", "security", "tts"), resource_server_audiences(templates))
    check_user_permit_paths(user)
    auth = yaml_json(read_template(CONFIG / "security-auth.yaml"))
    assert auth["tenant"]["ignore-without-tenant"] is False
    inventory = migration_inventory(ROOT)
    sql = "\n".join(file.read_text() for service in DATABASE_SERVICES
                    for file in (ROOT / service / "src/main/resources/db/migration").glob("V*__*.sql"))
    assert not re.search(r"INSERT(?: IGNORE)? INTO auth_user\b", sql, re.I), "迁移不得预置人员账号"
    assert not re.search(r"meilianshuke\.com|hz2y\.com", sql)
    check_entity_tables(ROOT, inventory)
    print(f"PASS: {len(SERVICES)} 服务 / 27 profile / {len(imported)} dataId / "
          f"{sum(len(tables) for tables in inventory.values())} 张表（Flyway 迁移后）/ "
          f"{frontend_paths} 前端路径（apps 与 packages/auth，仅静态校验）；隔离、路由和业务种子门禁通过")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, help="Git 外的整理前模板/profile JSON 快照")
    args = parser.parse_args()
    check()
    if args.baseline:
        check_consolidation_baseline(args.baseline)
