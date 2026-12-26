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

# 每个服务只有这一份 profile 文件，也是缺省 profile（维护者 2026-12-26 定）。公共段给正常实例；canary 段在 APP_ENV=prod,canary 时
# 叠上去，只写灰度实例与正常实例的差别。网关按规则选路，自己没有灰度实例。
PROFILE_FILE = "application-prod.yml"
DEFAULT_PROFILE = "${APP_ENV:prod}"
CANARY_DATA_ID = "canary.yaml"
# 不带 optional：缺了这一份就起不来，免得名单不生效却没人知道。
CANARY_IMPORT = f"nacos:{CANARY_DATA_ID}?refreshEnabled=true"
CANARY_TAG = "${traffic.governance.canary.tag}"
# 往共享的地方登记或写数据的开关：正常实例已经在做，灰度实例一律关掉。
CANARY_SWITCHED_OFF = {
    "ai": {"ai": {"bootstrap": {"seed-demo-content": False}}},
    "ai-agent": {"ai": {"agent": {"registry": {"enabled": False}}, "prompts": {"sync": {"enabled": False}}}},
    "mcp": {"mcp": {"server": {"registry": {"enabled": False}}, "agent": {"registry": {"enabled": False}}}},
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


def same(value, expected):
    """逐键、逐值、逐类型相同。Python 直接比较会把 1 当作 True，所以比 JSON 文本。"""
    return json.dumps(value, sort_keys=True) == json.dumps(expected, sort_keys=True)


def check_profile_files(resources):
    """只许有 application.yml 与 application-prod.yml：多出一份 profile，就又有一套要单独维护的配置。"""
    extra = sorted(file.name for file in Path(resources).iterdir()
                   if re.fullmatch(r"application(?:-.+)?\.(?:ya?ml|properties)", file.name)
                   and file.name not in ("application.yml", PROFILE_FILE))
    assert not extra, f"{resources} 里多了配置文件：{'、'.join(extra)}；灰度实例的差别写在 {PROFILE_FILE} 的 canary 段"


def check_default_profile(value, file):
    assert dig(value, "spring", "profiles", "active") == DEFAULT_PROFILE, f"{file}：spring.profiles.active 要写成 {DEFAULT_PROFILE}"


def canary_section(service, providers):
    """灰度实例与正常实例的全部差别：换注册名与泳道，提供 Dubbo 接口的带标签，共享登记与种子数据不做。"""
    section = {"spring": {"config": {"activate": {"on-profile": "canary"}},
                          "cloud": {"nacos": {"discovery": {
                              "service": "${spring.application.name}-canary-" + CANARY_TAG,
                              "metadata": {"[traffic.lane]": "canary", "[canary.tag]": CANARY_TAG}}}}}}
    if service in providers:
        section["dubbo"] = {"provider": {"tag": CANARY_TAG}}
    return {**section, **CANARY_SWITCHED_OFF.get(service, {})}


def check_canary_profile(service, documents, providers):
    """providers 是策略表里登记为 Dubbo 提供方的服务：它们的灰度实例必须带标签，否则普通请求也会选中。"""
    imports = documents[0]["spring"]["config"]["import"]
    assert [item for item in imports if import_dataid(item) == CANARY_DATA_ID] == [CANARY_IMPORT], \
        f"{service}：要导入 {CANARY_IMPORT}"
    if service == "gateway":
        assert len(documents) == 1, "gateway 没有灰度实例，不该有 canary 段"
        return
    assert len(documents) == 2, f"{service}：{PROFILE_FILE} 要有公共段和 canary 段两段"
    assert same(documents[1], canary_section(service, providers)), f"{service}：canary 段与约定不一致，约定见 canary_section"


def check_canary_template(source):
    """模板缺省没有灰度；名单里有登录名，只能从私有输入文件来，不写进公开仓库。"""
    assert same(yaml_json(source), {"traffic": {"governance": {"canary": {
        "enabled": True, "tag": "gray", "signing-key": "${GITHUB_PERSONAL_CANARY_SIGNING_KEY}",
        "services": "${GITHUB_CANARY_SERVICES:}", "users": "${GITHUB_CANARY_USERS:}", "percent": "${GITHUB_CANARY_PERCENT:0}",
    }}}}), f"{CANARY_DATA_ID} 的模板与约定不一致：名单和比例取私有输入文件，签名密钥不带缺省值"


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


# 连 Nacos 的地址、命名空间、账号、口令写在引导配置里当缺省值（维护者 2026-12-25 定）：拉下代码就能启动，不靠开发机上的私有文件。
# 四项都写成 ${变量:缺省值}，同名变量可以覆盖，服务器、容器与 Kubernetes 用进程环境变量。缺省连 github-dev：只有这一个环境，
# 名字沿用（库、Keycloak 域、信任域都绑着它）。账号是应用账号 <环境名>-app，Nacos 管理员账号 nacos 不许当缺省值（CWE-1392）。
ENVIRONMENT_NAME_LITERAL = re.compile(r"(?<![a-z0-9])github[-_](?:dev|test|prod)(?![a-z0-9])", re.I)
BOOTSTRAP_PLACEHOLDER = re.compile(r"\$\{([A-Z][A-Z0-9_]*)(?::([^${}\s]*))?\}")
BOOTSTRAP_ADDRESS = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?:\d{1,5}")
PASSWORD_DEFAULT_MIN_LENGTH = 16


def bootstrap_default(custom, key, variable, file):
    """custom.<key> 必须整个是 ${<变量>} 或 ${<变量>:<缺省值>}，让同名变量能覆盖；返回缺省值，没写就是 None。"""
    value = custom.get(key)
    match = BOOTSTRAP_PLACEHOLDER.fullmatch(value) if isinstance(value, str) else None
    assert match and match.group(1) == variable, f"{file}：custom.{key} 必须写成 ${{{variable}:<缺省值>}}"
    return match.group(2)


def check_nacos_credentials(value, file):
    """返回 (账号缺省值, 口令缺省值)。报错只点名文件与键，不带出口令。"""
    custom = value["custom"]
    account = DEFAULT_ENVIRONMENT + "-app"
    username = bootstrap_default(custom, "nacos-username", "GITHUB_NACOS_USERNAME", file)
    assert username == account, f"{file}：custom.nacos-username 的缺省值必须是 {account}（应用账号，不是管理员）"
    password = bootstrap_default(custom, "nacos-password", "GITHUB_NACOS_PASSWORD", file)
    assert password and len(password) >= PASSWORD_DEFAULT_MIN_LENGTH, \
        f"{file}：custom.nacos-password 要带应用账号的口令当缺省值，不能是空的、太短或默认口令"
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


def check_nacos_namespace(value, text, file):
    namespace = bootstrap_default(value["custom"], "namespace", "GITHUB_NACOS_NAMESPACE", file)
    assert namespace == DEFAULT_ENVIRONMENT, f"{file}：custom.namespace 的缺省值必须是 {DEFAULT_ENVIRONMENT}"
    assert "GITHUB_NACOS_DEV_" not in text, f"{file}：不再读 GITHUB_NACOS_DEV_* 旧变量"
    others = {match.group(0).lower().replace("_", "-") for match in ENVIRONMENT_NAME_LITERAL.finditer(text)} - {DEFAULT_ENVIRONMENT}
    assert not others, f"{file}：引导配置里出现了别的环境名 {'、'.join(sorted(others))}"


def check_bootstrap_defaults_consistent(defaults):
    """defaults：服务 → (地址, 账号, 口令) 缺省值。各服务连同一个 Nacos、同一个账号，缺省值必须逐项相同：
    换地址或口令时漏改的服务会被点名。报错不带出值。"""
    for index, name in enumerate(("Nacos 地址", "账号", "口令")):
        groups = {}
        for service, values in sorted(defaults.items()):
            groups.setdefault(values[index], []).append(service)
        if len(groups) > 1:
            minority = sorted(service for members in sorted(groups.values(), key=len)[:-1] for service in members)
            raise AssertionError(f"{PROFILE_FILE}：{name}的缺省值不一致，与多数服务不同的是 {'、'.join(minority)}")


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


def check_observability_templates(templates):
    """管理端点、指标与结构化日志只许出现已核准的键、类型和值：多一个输出字段就可能把正文写进日志。"""
    management = yaml_json(templates["actuator.yaml"])["management"]
    assert management["endpoints"]["web"]["exposure"]["include"] == "health,info,prometheus", "管理端点只暴露 health、info、prometheus"
    # 精确叶子与类型匹配：拒绝全局 histogram、其它 meter 和用 1、字符串冒充的布尔值。
    assert same(management["metrics"], {
        "tags": {"application": "${spring.application.name}", "environment": DEFAULT_ENVIRONMENT},
        "distribution": {"percentiles-histogram": {"http.server.requests": True}},
    }), "metrics 存在未经核准的键、类型或值"
    logging = yaml_json(templates["logging.yml"])["logging"]
    for logger in ("org.springframework.ai.chat.model.MessageAggregator",
                   "org.springframework.ai.model.observation.ErrorLoggingObservationHandler"):
        assert logging["level"].get(logger) == "OFF", "Spring AI 会把模型内容写进异常日志的日志器必须关闭：" + logger
    assert same(logging["structured"], {
        "ecs": {"service": {"name": "${spring.application.name:unknown}", "version": "${spring.application.version:unknown}",
                            "environment": DEFAULT_ENVIRONMENT}},
        "json": {"include": APPROVED_STRUCTURED_INCLUDE, "context": {"include": False}},
    }), "structured logging 存在未经核准的键、类型或值"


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
    policy = yaml_json(templates["fleet-security-policy.yaml"])
    providers = {rule["provider"] for rule in policy["fleet"]["security"]["rpc"]["services"].values()}
    for service in SERVICES:
        resources = ROOT / service / "src/main/resources"
        check_profile_files(resources)
        check_default_profile(yaml_json((resources / "application.yml").read_text()), resources / "application.yml")
        file = resources / PROFILE_FILE
        text = file.read_text()
        documents = yaml_documents(text)
        check_canary_profile(service, documents, providers)
        value = documents[0]
        check_nacos_namespace(value, text, file)
        address = check_nacos_address(value, file)
        assert "cfbf4c42-" not in text and "${NACOS_NAMESPACE" not in text, file
        bootstrap_defaults[service] = (address, *check_nacos_credentials(value, file))
        nacos = value["spring"]["cloud"]["nacos"]
        for kind in ("config", "discovery"):
            assert nacos[kind]["namespace"] == "${custom.namespace}", file
            assert nacos[kind]["server-addr"] == "${custom.nacos-ip}", file
        targets = [import_target(item) for item in value["spring"]["config"]["import"]]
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
    check_canary_template(templates[CANARY_DATA_ID])
    check_observability_templates(templates)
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
    print(f"PASS: {len(SERVICES)} 服务（各一份 {PROFILE_FILE}）/ {len(imported)} dataId / "
          f"{sum(len(tables) for tables in inventory.values())} 张表（Flyway 迁移后）/ "
          f"{frontend_paths} 前端路径（apps 与 packages/auth，仅静态校验）；隔离、路由和业务种子门禁通过")


if __name__ == "__main__":
    argparse.ArgumentParser(description=__doc__).parse_args()
    check()
