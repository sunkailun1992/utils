#!/usr/bin/env python3
"""离线镜像的真机演练：在一种镜像存储上把 compose.yaml 里的全部镜像存成包，换到另一种（或同一种）镜像存储、清掉本机镜像，
只靠这些包导入，再把整套中间件起来。

假 docker 的用例（test_bootstrap.py）定下该拒绝什么；这里证明真的 docker save、docker load 出来的东西过得了那些核对。
两种镜像存储（经典的，和 Docker 29 起全新安装缺省的 containerd）存出来的包不一样，导入时走的代码也不一样。

只在 GitHub Actions 的一次性执行器上跑：store 会改 /etc/docker/daemon.json 并重启 Docker，load 会删掉本机没在用的全部镜像。

    offline_images_rehearsal.py store classic|containerd
    offline_images_rehearsal.py save --work-dir <目录>
    offline_images_rehearsal.py load --work-dir <目录> --advertise-host <主机> --env <环境>

退出码：0 通过；1 有一步不对；2 不在一次性执行器上，什么都没做。
"""
import argparse
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tarfile
import time

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
from fresh_environment import copy_deployment
from lock_images import compose_images

DAEMON = Path("/etc/docker/daemon.json")
STORES = ("classic", "containerd")


class Failed(RuntimeError):
    """演练里有一步不对。说明里只有名字、路径与退出码。"""


def daemon_settings(text, store):
    """daemon.json 的新正文：只动 features.containerd-snapshotter，别的键原样留着（执行器靠它们管 cgroup）。"""
    try:
        settings = json.loads(text) if text.strip() else {}
    except ValueError:
        raise Failed("{} 不是 JSON".format(DAEMON)) from None
    if not isinstance(settings, dict) or not isinstance(settings.setdefault("features", {}), dict):
        raise Failed("{} 的写法不是预期的：顶层与 features 都要是对象".format(DAEMON))
    settings["features"]["containerd-snapshotter"] = store == "containerd"
    return json.dumps(settings, indent=2) + "\n"


def store_of(driver_status):
    """docker info 的 DriverStatus 说的是哪种镜像存储。"""
    return "containerd" if "io.containerd.snapshotter.v1" in driver_status else "classic"


def run(*command):
    """跑一条命令，输出直接给看日志的人；失败就停。命令里只有路径与名字。"""
    words = [str(word) for word in command]
    print("+ " + " ".join(shlex.quote(word) for word in words), flush=True)
    code = subprocess.run(words, stdin=subprocess.DEVNULL, check=False).returncode
    if code:
        raise Failed("{} 的退出码是 {}".format(" ".join(words[:4]), code))


def quiet(*command, text=None):
    """跑一条命令，只要它的结果，不把输出放进日志。"""
    words = [str(word) for word in command]
    if text is None:
        return subprocess.run(words, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              universal_newlines=True, check=False)
    return subprocess.run(words, input=text, stdout=subprocess.PIPE, stderr=subprocess.PIPE, universal_newlines=True, check=False)


def current_store():
    info = quiet("docker", "info", "--format", "{{json .DriverStatus}}")
    return store_of(info.stdout) if info.returncode == 0 else None


def switch_store(store):
    """把 Docker 换到这种镜像存储，并确认真的换过去了。两种存储各有各的镜像，换过去以后看不到另一边的。"""
    if current_store() != store:
        existing = quiet("sudo", "-n", "cat", DAEMON)
        if quiet("sudo", "-n", "tee", DAEMON, text=daemon_settings(existing.stdout if existing.returncode == 0 else "", store)).returncode:
            raise Failed("写不了 {}".format(DAEMON))
        run("sudo", "-n", "systemctl", "restart", "docker")
        deadline = time.monotonic() + 120
        while current_store() is None:
            if time.monotonic() > deadline:
                raise Failed("Docker 重启后两分钟还没有回来")
            time.sleep(2)
    actual = current_store()
    if actual != store:
        raise Failed("要的是 {} 镜像存储，Docker 用的是 {}".format(store, actual))
    version = quiet("docker", "version", "--format", "{{.Server.Version}}").stdout.strip()
    print("Docker {}，镜像存储 {}".format(version, actual), flush=True)


def image_names(directory):
    return sorted({image.name for image in compose_images((directory / "compose.yaml").read_text(encoding="utf-8")).values()})


# 注解里这几种键的值是名字与指向，照原样给；别的只留键，一行不至于几百个字。
SHOWN = ("io.containerd.image.name", "org.opencontainers.image.ref.name", "io.containerd.manifest.subject", "vnd.docker.reference.")


def describe(archive):
    """一个包的结构，一行一个条目（都是镜像仓库里公开的元数据）：让日志说明白真的 Docker 在这种镜像存储上存出了什么。
    假 docker 的用例照着这里打出来的写法造包。"""
    lines = [archive.name]
    try:
        with tarfile.open(str(archive)) as bundle:
            members = bundle.getmembers()
            names = [member.name for member in members]
            lines.append("成员 {} 个：不是普通文件也不是目录的 {} 个，重名的 {} 个".format(
                len(names), sum(not (member.isfile() or member.isdir()) for member in members), len(names) - len(set(names))))

            def text(name):
                return bundle.extractfile(name).read().decode("utf-8")

            def document(digest):
                """按摘要指着的那份 JSON；包里没有时是 None，读出来不是 JSON 时是一句说明。"""
                name = "blobs/sha256/" + str(digest).partition(":")[2]
                if name not in names:
                    return None
                try:
                    return json.loads(text(name))
                except ValueError:
                    return "不是 JSON"

            def walk(entries, depth):
                for entry in entries:
                    found, platform = document(entry.get("digest")), entry.get("platform") or {}
                    words = ["  " * depth + str(entry.get("mediaType")), "平台 {}/{}".format(platform.get("os"), platform.get("architecture")),
                             "不在包里" if found is None else "在包里"]
                    if isinstance(found, dict) and isinstance(found.get("config"), dict):
                        config = document(found["config"].get("digest"))
                        declared = "{}/{}".format(config.get("os"), config.get("architecture")) if isinstance(config, dict) else "不是对象"
                        words += ["配置 {} {}".format(str(found["config"].get("digest"))[:19], "不在包里" if config is None else declared),
                                  "层 " + ("、".join(sorted({str(layer.get("mediaType")) for layer in found.get("layers") or ()})) or "无")]
                    words.append("注解 " + json.dumps({key: str(value)[:80] if key.startswith(SHOWN) else "…" for key, value
                                                     in sorted((entry.get("annotations") or {}).items())}, ensure_ascii=False))
                    lines.append(" ".join(words))
                    if isinstance(found, dict) and isinstance(found.get("manifests"), list):
                        walk(found["manifests"], depth + 1)

            if "index.json" in names:
                walk(json.loads(text("index.json"))["manifests"], 1)
            if "manifest.json" in names:
                for entry in json.loads(text("manifest.json")):
                    layers = entry.get("Layers") or []
                    lines.append("manifest.json：Config {} RepoTags {} 层 {} 个{}".format(
                        str(entry.get("Config"))[:32], entry.get("RepoTags"), len(layers),
                        "（{}…）".format(str(layers[0])[:24]) if layers else ""))
    except (OSError, KeyError, TypeError, ValueError, AttributeError, tarfile.TarError) as error:
        lines.append("读不了：" + type(error).__name__)
    return lines


def present(names):
    return [name for name in names if quiet("docker", "image", "inspect", name).returncode == 0]


def save(work):
    """能上网的那台机器：按摘要拉下全部镜像，存成包。"""
    source = work / "source"
    copy_deployment("middleware", source)
    try:
        run(sys.executable, source / "bootstrap.py", "images", "save", "--out", work / "bundle")
    except Failed:
        # 存到哪个包停下的，就是最后写的那一个。
        written = sorted((work / "bundle").glob("*.tar"), key=lambda path: path.stat().st_mtime)
        for line in describe(written[-1]) if written else ():
            print(line, flush=True)
        raise
    names, archives = image_names(source), sorted((work / "bundle").glob("*.tar"))
    if len(archives) != len(names):
        raise Failed("compose.yaml 里有 {} 个镜像，存下来 {} 个包".format(len(names), len(archives)))
    for archive in archives:
        print("{}：{:.0f} MB".format(archive.name, archive.stat().st_size / 1e6), flush=True)
        for line in describe(archive)[1:]:
            print(line, flush=True)


def load(work, host, environment):
    """不能上网的那台机器：本机一个要用的镜像都没有，只靠那些包导入，再把整套中间件起来。"""
    target = work / "middleware"
    copy_deployment("middleware", target)
    names = image_names(target)
    # 存包和导入用同一种存储时，存包时拉下来的镜像还在：清掉，下面才证明得了镜像是包带来的。
    if quiet("docker", "image", "prune", "--all", "--force").returncode:
        raise Failed("清不掉本机的镜像")
    if present(names):
        raise Failed("导入之前本机就有 " + "、".join(present(names)))
    bootstrap = (sys.executable, target / "bootstrap.py")
    run(*bootstrap, "init", "--host-type", "linux", "--advertise-host", host, "--env", environment, "--data-root", work / "data")
    run(*bootstrap, "images", "load", "--from", work / "bundle")
    missing = sorted(set(names) - set(present(names)))
    if missing:
        raise Failed("导入以后本机还是没有 " + "、".join(missing))
    try:
        # compose.images.yaml 让每个服务按标签用导入的镜像、不去拉取：起得来，就是只靠那些包起来的。
        run(*bootstrap, "up")
        # 服务都健康，并且容器用的镜像就是核对过的那些（跨存储导入后的镜像 ID 靠 images/loaded.json 对上）。
        run(*bootstrap, "status")
    except Failed:
        subprocess.run(["docker", "ps", "--all", "--format", "{{.Names}}\t{{.Image}}\t{{.Status}}"], check=False)
        raise


def main(arguments=None):
    parser = argparse.ArgumentParser(description="离线镜像的真机演练，只在 GitHub Actions 的一次性执行器上跑")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("store", help="把 Docker 换到一种镜像存储").add_argument("store", choices=STORES)
    commands.add_parser("save", help="存包").add_argument("--work-dir", required=True, metavar="目录")
    loading = commands.add_parser("load", help="清掉本机镜像，只靠包导入并起中间件")
    loading.add_argument("--work-dir", required=True, metavar="目录")
    loading.add_argument("--advertise-host", required=True, metavar="主机")
    loading.add_argument("--env", required=True, metavar="环境")
    args = parser.parse_args(arguments)
    if os.environ.get("GITHUB_ACTIONS") != "true":
        print("只在 GitHub Actions 的一次性执行器上跑：它会改 Docker 的配置并重启 Docker，还会删掉本机没在用的全部镜像", file=sys.stderr)
        return 2
    try:
        if args.command == "store":
            switch_store(args.store)
        elif args.command == "save":
            save(Path(args.work_dir).resolve())
        else:
            load(Path(args.work_dir).resolve(), args.advertise_host, args.env)
    except Failed as error:
        print("演练没有通过：{}".format(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
