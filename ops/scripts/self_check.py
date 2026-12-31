#!/usr/bin/env python3
"""装完以后的自检：每个组件真的用一次，再说清楚开了哪些端口、内存用了多少、还有哪些要人来调整。fresh_environment.py 的最后一步，随时也能单独跑。

    python3 self_check.py --env <环境名> --env-file <环境参数文件> --work-dir <工作目录>

核对时写进去的当场清掉，不改别的。一项没过不挡后面的。只打印名字、状态与路径，不打印私有值。
退出码：0 都过了；1 有没过的；2 参数有问题；3 用不了 Docker。
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
import urllib.parse

from deploy_services import Services
from provision_env import read_environment
# 这两个在 compose/middleware 里，路径由 provision_env 加好
import bootstrap
from fleet_provision import EXTERNAL, SERVICES, chosen_groups, public_host

HERE = Path(__file__).resolve().parent
# 浏览器要打开的；没开管理后台时还有网关。别的端口都只该给内网。
FOR_BROWSERS = ("admin-web", "keycloak", "rustfs")
# 用到上限的这么多，就点名。
NEARLY_FULL = 0.9

_PORTS = '{{index .Config.Labels "com.docker.compose.service"}} {{json .NetworkSettings.Ports}}'
_MEMORY = "{{.Container}} {{.MemUsage}}"
_SIZE = re.compile(r"([0-9.]+)\s*([KMGT]?)i?B")
_MEGABYTES = {"": 2 ** -20, "K": 2 ** -10, "M": 1, "G": 2 ** 10, "T": 2 ** 20}


def health(stacks, by_hand):
    """每个服务现在的样子，没有容器的 kind 是空串。9 个服务由人自己起的（by_hand），先只起其中几个也行，没起的不算在里面。"""
    middleware, *services = stacks
    return middleware.rows(middleware.services()) + [row for stack in services for row in stack.rows(stack.services()) if row.kind or not by_hand]


def running(stacks):
    """在跑的容器 {编号: (服务名, [(监听的地址, 宿主端口)])}。"""
    found = {}
    for stack in stacks:
        numbers = stack.must(stack.compose + ["ps", "--quiet"], "列出容器", 60).split()
        if not numbers:
            continue
        shown = stack.must(stack.command + ["inspect", "--type", "container", "--format", _PORTS, *numbers], "看容器的端口", 60)
        for number, line in zip(numbers, shown.splitlines()):
            service, _, ports = line.partition(" ")
            found[number] = service, sorted({(bind["HostIp"], int(bind["HostPort"])) for binds in (json.loads(ports) or {}).values() for bind in binds or ()})
    return found


def port_lines(containers, web):
    """宿主机上开着的端口，按该给谁分成三行。"""
    browsers, inside, local = [], [], []
    for service, ports in containers.values():
        for port in sorted({port for _, port in ports}):
            addresses = {address for address, number in ports if number == port}
            if all(address.startswith("127.") or address == "::1" for address in addresses):
                group = local
            else:
                group = browsers if service in FOR_BROWSERS or (service == "gateway" and not web) else inside
            group.append((port, service))
    yield "宿主机上开着的端口。Docker 发布的端口不受 ufw 管，要在云主机的安全组或者路由器上限制："
    for title, group in (("浏览器要连的", browsers), ("只该给内网的", inside), ("只有本机连得到的", local)):
        if group:
            yield f"  {title}：{'、'.join(f'{port} {service}' for port, service in sorted(group))}"


def memory_lines(stack, containers):
    """各容器用了多少内存，从多到少；快到上限的另外点名：再往上就会被系统杀掉。"""
    if not containers:
        return  # 一个编号都不带，docker stats 会把别的容器也列出来
    shown = stack.must(stack.command + ["stats", "--no-stream", "--format", _MEMORY, *containers], "看容器的内存", 120)
    rows = []
    for line in shown.splitlines():
        number, _, usage = line.partition(" ")
        sizes = [float(size) * _MEGABYTES[unit] for size, unit in _SIZE.findall(usage)]
        if len(sizes) == 2:  # 刚停掉的只打印两横
            rows.append((*sizes, containers[number][0]))
    rows.sort(reverse=True)
    yield f"{len(rows)} 个容器一共用了 {sum(used for used, _, _ in rows) / 1024:.1f} GB 内存：" + "、".join(
        f"{service} {used:.0f} MB" for used, _, service in rows)
    full = [f"{service}（上限 {limit:.0f} MB）" for used, limit, service in rows if limit and used >= NEARLY_FULL * limit]  # 系统没开内存统计的，两个都是 0
    if full:
        yield (f"  快到上限的：{'、'.join(full)}。中间件的在 middleware/.env 里调大 MW_*_MEMORY，服务的在 services/.env 里调大 FLEET_*_MEMORY，"
               "再重跑一次安装")


def adjust_lines(server, values, work, env_file, absent):
    """还要人来调整的，一行一样：没有的话返回空的。"""
    groups = chosen_groups(server.get("MW_PROFILES", ""))
    for group in groups:
        for key in bootstrap.GROUP_INPUTS.get(group, ()):
            if not server.get(key):
                yield f"{key} 空着，它的模型还没有登记。填进 {work / 'middleware' / '.env'}"
    for key, _, reminded, note in EXTERNAL:
        if reminded and not values.get(key):
            yield f"{key} 空着：{note}。填进 {env_file}"
    here = {server["MW_ADVERTISE_HOST"].lower(), public_host(server).lower()}
    for key in ("GITHUB_GATEWAY_PUBLIC_URL", "GITHUB_ADMIN_WEB_ORIGINS"):
        elsewhere = [address for address in filter(None, map(str.strip, values.get(key, "").split(",")))
                     if urllib.parse.urlsplit(address).hostname not in here]
        if elsewhere:
            yield f"{key} 里的 {'、'.join(elsewhere)} 不是这台机器的地址。前面有自己的代理就不用管；换过地址的，在 {env_file} 里改成现在的"
    for title in absent:
        yield f"{title}还没有起，所以没有核对。加 --images latest 重跑一次安装，或者照 {work / 'services' / 'README.md'} 自己起"


def self_check(args):
    work, middleware = args.work_dir, args.work_dir / "middleware"
    server, values = bootstrap.load_server(middleware), read_environment(args.env_file, args.env)
    groups, public = chosen_groups(server.get("MW_PROFILES", "")), Path(server["MW_DATA_ROOT"]) / "public"
    stacks = [bootstrap.Docker(middleware, server)]
    stacks[0].preflight()
    if (work / "services" / ".env").exists():
        stacks.append(Services(work / "services", server, values))
    containers = running(stacks)
    present = {service for service, _ in containers.values()}
    gateway = next((port for service, ports in containers.values() if service == "gateway" for _, port in ports), 7100)  # 人可能挪过

    rows = health(stacks, not (work / "images.env").exists())
    failed = [f"{row.service}：{'，'.join(part for part in (row.state, row.health) if part)}" for row in rows if not row.good]
    for line in failed:
        print(f"没有正常在跑：{line}", flush=True)
    common = ["--env", args.env, "--env-file", args.env_file, "--public", public]
    for title, service, wanted, command in (
            ("中间件", "postgres", True, [middleware / "bootstrap.py", "check"]),
            ("RAG 引擎", "rag-engine-envoy", "engine" in groups, [HERE / "check_engine.py", *common, "--identity-root", work / "identity"]),
            ("管理后台", "admin-web", "web" in groups, [HERE / "check_web.py", *common, "--gateway-port", gateway])):
        if wanted and service in present:
            print(f"-- 核对{title}", flush=True)
            if subprocess.run([sys.executable, *map(str, command)], stdin=subprocess.DEVNULL, check=False).returncode:
                failed.append(title)
    started = {row.service for row in rows if row.kind}
    idle = [service for service in SERVICES if service not in started]
    absent = [title for title, wanted in (
        ("9 个服务" if len(idle) == len(SERVICES) else f"9 个服务里的 {'、'.join(idle)} ", idle),
        ("RAG 引擎", "engine" in groups and "rag-engine-envoy" not in started), ("管理后台", "web" in groups and "admin-web" not in started)) if wanted]

    print("-- 这台机器现在的样子", flush=True)
    for line in (*port_lines(containers, "web" in groups), *memory_lines(stacks[0], containers)):
        print(line, flush=True)

    adjust = list(adjust_lines(server, values, work, args.env_file, absent))
    print("-- 还要你调整的" + ("，改完重跑一次安装，只带 --work-dir：" if adjust else "：没有"), flush=True)
    for line in adjust:
        print(f"  {line}", flush=True)
    address = values.get("GITHUB_ADMIN_WEB_URL") if "admin-web" in present else ""
    if address:
        print(f"-- 后台：{address} 。没有放正式证书的，先把 {public / 'bootstrap-ca.pem'} 导入浏览器所在的电脑，不然会说证书不可信", flush=True)
    for file in sorted((work / "admin").glob("*.txt")):
        if file.stat().st_size:
            print(f"-- 管理员 {file.stem} 的临时口令在 {file}，第一次登录要改；改完删掉这个文件", flush=True)
    print(f"自检：{'有没过的，' + '、'.join(failed) if failed else '都过了'}", flush=True)
    return 1 if failed else 0


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--env-file", required=True, type=Path, metavar="文件", help="这个环境的参数文件（GITHUB_* 键，0600）")
    parser.add_argument("--work-dir", required=True, type=Path, metavar="目录", help="fresh_environment.py 的工作目录，绝对路径")
    try:
        return self_check(parser.parse_args(arguments))
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        print(f"self_check.py：{error}", file=sys.stderr)
        return getattr(error, "code", 2)
    except OSError as error:
        print(f"self_check.py：读不了 {error.filename}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
