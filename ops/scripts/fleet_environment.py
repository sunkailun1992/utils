"""环境名与由它派生的名字。

环境名是唯一的输入：Nacos 命名空间、SPIFFE 信任域、Keycloak 域、库名前缀、Dubbo 分组都由它按约定算出，
模板里用三个记号占位，发布时按 --env 替换。约定见 kellen-workspace 的环境隔离设计稿“环境契约”。
"""
from pathlib import Path
import re

# 只读命令不给 --env 时用它；发布、应用这类写操作必须显式给。
DEFAULT_ENVIRONMENT = "github-dev"
PRIVATE_ROOT = Path.home() / ".config/kellen-github"
TOKENS = ("FLEET_ENV", "FLEET_ENV_UNDERSCORE", "FLEET_ENV_UPPER")

# 同时要当 Nacos 命名空间 ID、SPIFFE 信任域、Keycloak 域名、DNS 标签与 k8s 命名空间，取这几样的交集。
_NAME = re.compile(r"[a-z](?:[a-z0-9-]{0,30}[a-z0-9])?")
_TOKEN = re.compile(r"\$\{(FLEET_ENV(?:_UNDERSCORE|_UPPER)?)\}")


def environment_names(name):
    """环境名的三种写法：原样、连字符换下划线、全大写加下划线。"""
    if not isinstance(name, str) or not _NAME.fullmatch(name):
        raise ValueError("环境名须以小写字母开头，只含小写字母、数字与连字符，不以连字符结尾，最长 32 个字符")
    underscore = name.replace("-", "_")
    return {"FLEET_ENV": name, "FLEET_ENV_UNDERSCORE": underscore, "FLEET_ENV_UPPER": underscore.upper()}


def apply_environment_name(text, name):
    """把 ${FLEET_ENV}、${FLEET_ENV_UNDERSCORE}、${FLEET_ENV_UPPER} 按环境名整篇替换。

    在解析 YAML 之前做，注释和映射的键也会换到（Seata 的事务分组名就是键）。换完还留着 ${FLEET_ENV 说明记号写错了。"""
    names = environment_names(name)
    result = _TOKEN.sub(lambda match: names[match.group(1)], text)
    if "${FLEET_ENV" in result:
        raise ValueError("模板里有写错的环境名记号，只认 ${FLEET_ENV}、${FLEET_ENV_UNDERSCORE}、${FLEET_ENV_UPPER}")
    return result


def has_environment_token(text):
    """渲染结果或待发布内容里不该再有环境名记号。"""
    return "${FLEET_ENV" in text


def read_template(path, name=DEFAULT_ENVIRONMENT):
    """读一份模板或清单并换好环境名；校验与测试都按换好之后的内容看。"""
    return apply_environment_name(Path(path).read_text(), name)


def default_env_file(name):
    """该环境的私有环境文件：环境名去掉开头的 github-，例如 github-dev 用 dev.env。"""
    environment_names(name)
    return PRIVATE_ROOT / (name.removeprefix("github-") + ".env")


def check_private_environment(values, name):
    """私有环境文件自己写明属于哪个环境，并且就是所选的这个：免得拿一个环境的值去渲染、发布或启动另一个环境。"""
    if any(key.startswith("GITHUB_NACOS_DEV_") for key in values):
        raise ValueError("私有环境文件还留着 GITHUB_NACOS_DEV_* 旧键，改成 GITHUB_NACOS_SERVER_ADDR 与 GITHUB_NACOS_NAMESPACE")
    if values.get("GITHUB_NACOS_NAMESPACE") != name:
        raise ValueError(f"私有环境文件要写明 GITHUB_NACOS_NAMESPACE={name}，与 --env 一致")


def add_environment_argument(parser, writes=()):
    """给命令行加 --env。writes 列出会改远端的开关名（如 "publish"），用于帮助文字。"""
    note = "；带 --" + "、--".join(writes) + " 时必须显式给" if writes else ""
    parser.add_argument("--env", dest="environment", metavar="环境名",
                        help=f"环境名，例如 github-test；不给时按 {DEFAULT_ENVIRONMENT}{note}")


def resolve_environment(args, parser, writing=False):
    """取出环境名；写操作没显式给就报错，免得想发测试却发到开发。"""
    if args.environment is None:
        if writing:
            parser.error("这个命令会改远端，必须用 --env 写明环境名")
        args.environment = DEFAULT_ENVIRONMENT
    try:
        environment_names(args.environment)
    except ValueError as error:
        parser.error(str(error))
    return args.environment
