"""ops/keycloak/apply_env.py 与 ops/openbao/apply_env.py 共用：读两份参数文件，跑 terraform init 与 plan 或 apply。
fresh_environment.py 也用其中几个。

变量与凭据只经子进程的环境变量交给 terraform，不进命令行。状态、插件目录与完整日志放调用方给的状态目录（0700），
标准输出只有资源名与动作、数量、出错摘要；细节看状态目录里的 terraform.log。
"""
import contextlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess

from fleet_environment import check_private_environment, environment_names
from start_service import private_environment

# 退出码；2 由 argparse 用，表示参数或参数文件有问题。
SUCCEEDED, FAILED, HAS_CHANGES = 0, 1, 3

# 子进程只继承这些变量：外面设的 TF_VAR_*、VAULT_*、BAO_* 混不进来。
INHERITED = ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "TF_PLUGIN_CACHE_DIR", "TF_CLI_CONFIG_FILE",
             "SSL_CERT_FILE", "SSL_CERT_DIR",
             "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy")


def server_settings(directory):
    """服务器参数文件：中间件部署目录里的 .env（bootstrap.py init 生成），每行 键=值，值可以带一对引号。"""
    path = Path(directory) / ".env"
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"没有服务器参数文件 {path}：先跑 bootstrap.py init")
    if path.stat().st_mode & 0o077:
        raise ValueError(f"服务器参数文件 {path} 的权限要是 0600")
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, separator, value = line.partition("=")
        if not separator or line.lstrip().startswith("#"):
            continue
        # 与 Compose 读 .env 的规则一致：引号里的原样取，后面隔着空格的 # 起是注释
        quoted = re.fullmatch(r"""\s*(["'])(.*?)\1(?:\s+#.*)?\s*""", value)
        values[key.strip()] = quoted.group(2) if quoted else re.split(r"\s+#", value.strip(), maxsplit=1)[0]
    return values


def environment_settings(path, name):
    """环境参数文件（只有 GITHUB_* 键），并核对它写明的环境就是所选的这个。"""
    environment_names(name)
    values = private_environment(Path(path))
    check_private_environment(values, name)
    return values


def required(values, key):
    if not values.get(key):
        raise ValueError(f"参数文件里缺 {key}")
    return values[key]


def public_host(server):
    """浏览器打开这台机器用的主机名，没另外给就是对外地址；与 fleet_provision.public_host 是同一个。"""
    return server.get("MW_PUBLIC_HOST") or required(server, "MW_ADVERTISE_HOST")


def service_url(server, port_key, default_port, host=None):
    """这台机器上某个组件的 https 基址。host 不给就是对外地址，服务与工具都用它。"""
    return f"https://{host or required(server, 'MW_ADVERTISE_HOST')}:{server.get(port_key) or default_port}"


def public_file(server, name):
    """初始化导出的公开材料。"""
    path = Path(required(server, "MW_DATA_ROOT")) / "public" / name
    if not path.is_file():
        raise ValueError(f"没有 {path}：先跑 bootstrap.py up")
    return path


def kubernetes_choice(given, state_dir):
    """--kubernetes-auth 说的是开还是关。没说就是不开；可是状态里正开着时要人说清楚：照“不开”跑下去，terraform 会把它连同各服务的
    登录角色一起删掉。"""
    if given is None and _applied(state_dir, "vault_auth_backend", "kubernetes"):
        raise ValueError("这个环境开着 OpenBao 的 Kubernetes 认证。接着用就带上 --kubernetes-auth 与它的四个参数，"
                         "真要关掉就写 --no-kubernetes-auth")
    return bool(given)


def _applied(state_dir, kind, name):
    """状态里有没有这个资源。只看类型与名字，状态里的值不碰。"""
    try:
        state = json.loads((Path(state_dir) / "terraform.tfstate").read_text(encoding="utf-8"))
    except FileNotFoundError:
        return False
    return any(resource.get("type") == kind and resource.get("name") == name and resource.get("instances")
               for resource in state.get("resources") or [])


@contextlib.contextmanager
def interrupts_deferred():
    """等子进程自己退出再理会 Ctrl-C；给出的列表不空，就是期间收到过。

    终端把 Ctrl-C 发给前台的全部进程。terraform 收到后会建完手上的资源、写好状态才退；这边抢先退出会把它一起带走，建好却没记进
    状态的资源，下次再跑就成了“已经存在”。这里换成一个函数而不是忽略：忽略会传给子进程，它就收不到了。"""
    received = []
    previous = signal.signal(signal.SIGINT, lambda *_: received.append(True))
    try:
        yield received
    finally:
        signal.signal(signal.SIGINT, previous)


def terraform_command():
    """terraform 可执行文件；FLEET_TERRAFORM 可以换成别的路径。"""
    command = shutil.which(os.environ.get("FLEET_TERRAFORM") or "terraform")
    if command is None:
        raise ValueError("没有找到 terraform：装 1.14 以上，或用环境变量 FLEET_TERRAFORM 指明路径")
    return command


def terraform_environment(state_dir, variables, credentials, host, inherited=None):
    """子进程的环境：继承的白名单、terraform 自己的几项、TF_VAR_* 与 provider 的凭据。host 直连，不走代理。"""
    source = os.environ if inherited is None else inherited
    environment = {key: source[key] for key in INHERITED if key in source}
    for key in ("NO_PROXY", "no_proxy"):
        environment[key] = ",".join(value for value in (environment.get(key), host) if value)
    environment.update(TF_IN_AUTOMATION="1", CHECKPOINT_DISABLE="1", TF_DATA_DIR=str(Path(state_dir).resolve() / ".terraform"))
    for name, value in variables.items():
        environment["TF_VAR_" + name] = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
    environment.update(credentials)
    return environment


def describe(line, plan_only):
    """从 terraform -json 的一行里取能给人看的那句，没有就返回 None。诊断只取摘要与资源名，正文可能带地址，留在日志里。"""
    try:
        event = json.loads(line)
        kind = event["type"]
        if kind == "planned_change" and plan_only:
            return f"{event['change']['resource']['addr']}：{event['change']['action']}"
        if kind == "change_summary" and event["changes"]["operation"] == ("plan" if plan_only else "apply"):
            changes = event["changes"]
            return f"新增 {changes['add']}，修改 {changes['change']}，删除 {changes['remove']}"
        if kind == "diagnostic":
            diagnostic = event["diagnostic"]
            where = f"（{diagnostic['address']}）" if diagnostic.get("address") else ""
            return f"{diagnostic['severity']}：{diagnostic['summary']}{where}"
    except (ValueError, KeyError, TypeError, AttributeError):
        # 不是 JSON 或形状没见过的行：日志里有，不能因为它中断正在跑的 apply
        return None
    return None


def run_terraform(title, module, state_dir, command, environment, plan_only):
    """在模块目录里 init，再 apply；plan_only 时只跑 plan，有变更返回 HAS_CHANGES。

    init 不带 -lockfile=readonly：锁文件里缺本机平台的校验和时，readonly 不记下来，接着的 plan 会拒绝已装好的插件。
    版本与压缩包校验和仍按锁文件核对。"""
    state_dir = Path(state_dir).resolve()
    state_dir.mkdir(parents=True, exist_ok=True)
    state_dir.chmod(0o700)
    log_path = state_dir / "terraform.log"
    base = [command, f"-chdir={Path(module).resolve()}"]
    action = ["plan", "-detailed-exitcode"] if plan_only else ["apply", "-auto-approve"]
    with open(os.open(log_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as log, interrupts_deferred():
        code = subprocess.run([*base, "init", "-input=false", "-no-color", "-reconfigure",
                               f"-backend-config=path={state_dir / 'terraform.tfstate'}"],
                              env=environment, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
                              umask=0o077, check=False).returncode
        if code:
            print(f"{title}：terraform init 失败，看 {log_path}", flush=True)
            return FAILED
        with subprocess.Popen([*base, *action, "-input=false", "-json", "-lock-timeout=60s"],
                              env=environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              umask=0o077, text=True, encoding="utf-8", errors="replace") as process:
            for line in process.stdout or ():  # 上面给了 PIPE，一定有；类型上仍可能是 None
                log.write(line)
                text = describe(line, plan_only)
                if text:
                    print(f"{title}：{text}", flush=True)
            code = process.wait()
    if plan_only and code == 2:
        print(f"{title}：有变更", flush=True)
        return HAS_CHANGES
    if code:
        print(f"{title}：terraform {action[0]} 失败，看 {log_path}", flush=True)
        return FAILED
    print(f"{title}：{'没有变更' if plan_only else '已是目标状态'}", flush=True)
    return SUCCEEDED
