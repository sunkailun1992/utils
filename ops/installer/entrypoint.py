#!/usr/bin/env python3
"""在一台只有 Docker 的服务器上装好整套环境；装好以后重跑、查状态也用它。

    docker run --rm --network host -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet \\
      <安装镜像> --work-dir /srv/fleet --env <环境名> --host-type linux --advertise-host <这台机器的内网地址>

三个开关都要带：--network host 让它按这台机器的地址连中间件；docker.sock 让它调这台机器的 Docker；工作目录从宿主机挂进来，
里外同一个路径，因为它里面的目录还要由 Docker 挂给中间件。

重跑只要 --work-dir。看状态、停容器这些命令在 ops/compose/middleware/README.tooling.md，写成：

    docker run <同上> <安装镜像> middleware --work-dir /srv/fleet status

给不能上网的服务器，在能上网的机器上把整套镜像存成一个目录：

    docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet-offline:/srv/fleet-offline \\
      <安装镜像> images save --out /srv/fleet-offline

退出码：3 容器的启动方式不对，什么都没动；其余与 ops/scripts/fresh_environment.py、bootstrap.py 相同。
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

SCRIPTS = Path(__file__).resolve().parents[1] / "scripts"
sys.path.insert(0, str(SCRIPTS))
import fresh_environment
from provision_env import ProvisionError

NAME = "fleet-installer"
SOCKET = "/var/run/docker.sock"
MOUNTS = Path("/proc/self/mountinfo")


def own_container():
    """自己这个容器的 ID。与宿主机共用网络时主机名是宿主机的，用不上；Docker 给容器挂的 /etc/hosts 这几个文件放在以它的 ID
    命名的目录里，从挂载表看得出来。"""
    found = re.search(r"/containers/([0-9a-f]{64})/", MOUNTS.read_text(encoding="utf-8")) if MOUNTS.exists() else None
    if not found:
        raise ProvisionError("认不出自己是哪个容器：要用 docker run 起，不能直接跑", 3)
    return found.group(1)


def own(field):
    """自己这个容器的一项信息，field 是 docker inspect 的写法。"""
    result = subprocess.run(["docker", "container", "inspect", "--format", field, own_container()],
                            stdin=subprocess.DEVNULL, capture_output=True, text=True)
    if result.returncode:
        raise ProvisionError(f"用不了这台机器的 Docker：{result.stderr.strip()}\n启动时要带 -v {SOCKET}:{SOCKET}", 3)
    return result.stdout.strip()


def check_mounts(work, mounts, same):
    """same 是里外要不要同一个路径。"""
    wanted = f"启动时要带 -v {work}:{work}"
    around = [mount for mount in mounts if Path(mount["Destination"]) in (work, *work.parents)]
    nearest = max(around, key=lambda mount: len(Path(mount["Destination"]).parts), default=None)
    if nearest is None or nearest["Type"] != "bind":
        raise ProvisionError(f"{work} 不是从宿主机挂进来的目录，写进去的东西会跟着这个容器一起消失。{wanted}", 3)
    source = Path(nearest["Source"]) / work.relative_to(nearest["Destination"])
    if same and source != work:
        raise ProvisionError(f"{work} 在宿主机上是 {source}。两边要同一个路径：它里面的目录还要由 Docker 挂给中间件。{wanted}", 3)
    if not nearest["RW"]:
        raise ProvisionError(f"{work} 挂成了只读。{wanted}", 3)


def check_login():
    """凭据助手是宿主机上的程序，这个容器里没有；等拉镜像时才报错，已经装到一半了。"""
    path = Path(os.environ.get("DOCKER_CONFIG") or Path.home() / ".docker") / "config.json"
    settings = json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}
    helpers = {settings.get("credsStore"), *(settings.get("credHelpers") or {}).values()} - {None, ""}
    if helpers:
        raise ProvisionError(f"{path} 把口令交给了凭据助手 {'、'.join(sorted(helpers))}，这个容器里没有它。换一份只有 auths 的登录文件", 3)


def checked(work, option="--work-dir", same=True):
    """启动方式的问题都在动手之前拦住；返回这个目录。"""
    if not work.is_absolute():
        raise ProvisionError(f"{option} 要写绝对路径：{work}")
    work = Path(os.path.normpath(work))
    check_mounts(work, json.loads(own("{{json .Mounts}}")), same)
    check_login()
    return work


def install(arguments):
    parser = fresh_environment.build_parser()
    parser.prog, parser.description = NAME, __doc__
    checked(parser.parse_args(arguments).work_dir)
    return fresh_environment.main(arguments)


def middleware(arguments):
    """工作目录里那份 bootstrap.py，除 --work-dir 外的参数原样交给它。"""
    parser = argparse.ArgumentParser(prog=f"{NAME} middleware", usage="%(prog)s --work-dir 目录 <bootstrap.py 的命令与参数>",
                                     add_help=False, allow_abbrev=False)
    parser.add_argument("--work-dir", required=True, type=Path)
    args, command = parser.parse_known_args(arguments)
    script = checked(args.work_dir) / "middleware" / "bootstrap.py"
    if not script.is_file():
        raise ProvisionError(f"{args.work_dir} 里还没有装过环境")
    return fresh_environment.run([sys.executable, str(script), *command])


def images(arguments):
    """整套镜像存成一个目录，连同正在跑的这个安装镜像。"""
    parser = argparse.ArgumentParser(prog=f"{NAME} images", allow_abbrev=False)
    save = parser.add_subparsers(dest="action", required=True, metavar="动作").add_parser(
        "save", allow_abbrev=False, help="给不能上网的服务器，把整套镜像存成一个目录")
    save.add_argument("--out", required=True, type=Path, metavar="目录", help="从宿主机挂进来的目录，写容器里的绝对路径")
    save.add_argument("--platform", metavar="平台", help="那台服务器的平台，例如 linux/amd64；缺省与这台机器的 Docker 相同")
    save.add_argument("--images", type=Path, metavar="文件", help="自己给的镜像清单；不给就取镜像仓库里最新的")
    args = parser.parse_args(arguments)
    out = checked(args.out, "--out", same=False)
    command = [sys.executable, str(SCRIPTS / "offline_images.py"), "save", "--out", str(out), "--installer", own("{{.Image}}")]
    for flag, value in (("--platform", args.platform), ("--images", args.images and args.images.resolve())):
        command += [flag, str(value)] if value else []
    return fresh_environment.run(command)


def main(arguments=None):
    arguments = sys.argv[1:] if arguments is None else arguments
    action = {"middleware": middleware, "images": images}.get(arguments[0]) if arguments else None
    try:
        return action(arguments[1:]) if action else install(arguments)
    except KeyboardInterrupt:
        return 130
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        print(f"{NAME}：{error}", file=sys.stderr)
        return getattr(error, "code", 2)


if __name__ == "__main__":
    raise SystemExit(main())
