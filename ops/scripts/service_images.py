#!/usr/bin/env python3
"""9 个服务、RAG 引擎与管理后台各用哪个镜像：写进工作目录的 images.env，起服务照它，以后重跑也照它。

    --images latest   镜像仓库里版本号最大的，连同摘要记下。已经记着的不动，只补没有的
    --images <文件>   自己给的清单，写法同 images.env，要写全
    --images <目录>   images save 存下来的那一套。这里只抄它的清单，镜像由 offline_images.py 导入
    --upgrade         记着的也重新取一遍，打印换了哪些。不是从这个镜像仓库来的不动
    都不给            照记着的用，后来开的分组缺哪个补哪个

从哪个镜像仓库取，看环境变量 FLEET_IMAGE_REGISTRY（写成 镜像仓库/属主），安装镜像里带着。
退出码：0 成功；1 镜像仓库那边没取到；2 参数或清单有问题。
"""
import argparse
import json
import os
from pathlib import Path
import re
import sys
import urllib.parse

from provision_env import ProvisionError, write_private
from terraform_env import server_settings
# 这两个在 compose/middleware 里，路径由 provision_env 加好
from fleet_provision import SERVICES, chosen_groups
from lock_images import Registry

ENGINE_COMPOSE = Path(__file__).resolve().parents[1] / "compose" / "services" / "compose.engine.yaml"

# 清单的键 → (镜像的名字, 属于哪个可选分组；空串是都要)，与服务编排里用的变量是同一批。
IMAGES = {f"FLEET_{name.upper().replace('-', '_')}_IMAGE": (name, group) for name, group in (
    *((service, "") for service in SERVICES), ("rag-engine", "engine"), ("rag-ocr", "engine"), ("admin-web", "web"))}
# 起 RAG 引擎还要的两个别家的镜像。编排里锁定了缺省，平时不写；断网的服务器上导入的只认得标签，由 images save 写进它的清单。
THIRD_PARTY = ("FLEET_RAG_ENGINE_ENVOY_IMAGE", "FLEET_RAG_ENGINE_AGENT_IMAGE")

HEADER = """\
# 这台服务器的 9 个服务、RAG 引擎与管理后台各用哪个镜像。装的时候写的，重跑照它用。
# 要升级就加 --upgrade 重跑；也可以自己改这里再重跑，写成 仓库:版本、仓库@sha256:摘要，或者两样都写。
"""

# 第一段带端口的要后面还有一段才算主机，不然 user:19 会被看成一个没写版本的仓库。
_REFERENCE = re.compile(r"((?:[a-z0-9][a-z0-9.-]*(?::[0-9]+)?/)?[a-z0-9][a-z0-9._-]*(?:/[a-z0-9][a-z0-9._-]*)*)"
                        r"(?::([A-Za-z0-9_][A-Za-z0-9_.-]{0,127}))?(?:@(sha256:[0-9a-f]{64}))?")
_VERSION = re.compile(r"([0-9]+)\.([0-9]+)\.([0-9]+)")


def split_reference(reference):
    """镜像引用拆成 (仓库, 标签, 摘要)，没写的那样是空串。两样都没写也不收：那是 latest，今天和下个月拉到的不是同一个。"""
    found = _REFERENCE.fullmatch(reference)
    if not found or not (found.group(2) or found.group(3)):
        raise ProvisionError("要写成 仓库:版本、仓库@sha256:摘要，或者两样都写")
    return found.groups(default="")


def shown(reference):
    """给人看的那一小段：版本，没有就是摘要的开头。"""
    _, tag, digest = split_reference(reference)
    return tag or digest[:19]


def version(tag):
    found = _VERSION.fullmatch(tag)
    return tuple(int(part) for part in found.groups()) if found else ()


def third_party():
    """THIRD_PARTY 那两个在编排里锁定的缺省 {键: 镜像}。"""
    return {key: reference for key, reference in re.findall(r"\$\{(FLEET_\w+_IMAGE):-([^${}]+)\}", ENGINE_COMPOSE.read_text(encoding="utf-8"))
            if key in THIRD_PARTY}


def read_manifest(path):
    """镜像清单 {键: 镜像}：每行 键=镜像，# 开头的是说明。"""
    found = {}
    for number, line in enumerate(Path(path).read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, separator, reference = (part.strip() for part in line.partition("="))
        if not separator:
            raise ProvisionError(f"{path} 第 {number} 行要写成 键=镜像")
        if key not in IMAGES and key not in THIRD_PARTY:
            raise ProvisionError(f"{path} 里的 {key} 不认识，能写的是：{'、'.join((*IMAGES, *THIRD_PARTY))}")
        if key in found:
            raise ProvisionError(f"{path} 里 {key} 写了两次")
        try:
            split_reference(reference)
        except ProvisionError as error:
            raise ProvisionError(f"{path} 里的 {key} {error}") from None
        found[key] = reference
    return found


def manifest_text(manifest):
    return HEADER + "".join(f"{key}={manifest[key]}\n" for key in (*IMAGES, *THIRD_PARTY) if key in manifest)


def image_prefix():
    prefix = (os.environ.get("FLEET_IMAGE_REGISTRY") or "").rstrip("/")
    if not prefix:
        raise ProvisionError("不知道镜像在哪个仓库。安装镜像里带着它；从仓库检出直接跑的，要给环境变量 FLEET_IMAGE_REGISTRY，"
                             "写成 镜像仓库/属主，全小写")
    return prefix


def docker_logins():
    """docker login 记在本机的登录 {镜像仓库的主机: 用户名与口令的 Base64}。交给凭据助手保管的取不到，当作没有登录。"""
    path = Path(os.environ.get("DOCKER_CONFIG") or Path.home() / ".docker") / "config.json"
    entries = json.loads(path.read_text(encoding="utf-8")).get("auths") or {} if path.is_file() else {}
    found = {}
    for address, entry in entries.items():
        if entry.get("auth"):
            host = urllib.parse.urlsplit(address if "//" in address else "//" + address).netloc
            found["registry-1.docker.io" if host == "index.docker.io" else host] = entry["auth"]
    return found


def latest(registry, name):
    """版本号最大的那一个，写成 仓库:版本@摘要。"""
    repository = f"{image_prefix()}/{name}"
    tag = max((tag for tag in registry.tags(repository) if version(tag)), key=version, default="")
    digest = registry.tag_digest(repository, tag) if tag else ""
    if not digest:
        raise ProvisionError(f"{repository} 没有 x.y.z 这样的版本" if not tag else f"{repository} 的 {tag} 取不到摘要", 1)
    return f"{repository}:{tag}@{digest}"


def wanted(groups):
    """开着这些分组的服务器要哪几个键。"""
    return [key for key, (_, group) in IMAGES.items() if not group or group in groups]


def looked_up(recorded, groups, registry, upgrade):
    """记着的加上缺的，upgrade 时记着的也重新取。返回 (清单, 要说明的几句)。"""
    manifest, notes = {}, []
    for key, (name, _) in IMAGES.items():
        if key not in recorded:
            if key in wanted(groups):
                manifest[key] = latest(registry, name)
            continue
        manifest[key] = recorded[key]
        if not upgrade:
            continue
        repository, tag, _ = split_reference(recorded[key])
        if repository != f"{image_prefix()}/{name}":
            notes.append(f"{name}：用的是 {recorded[key].partition('@')[0]}，不是从 {image_prefix()} 来的，升级不动它")
            continue
        newest = latest(registry, name)
        if version(tag) > version(split_reference(newest)[1]):
            notes.append(f"{name}：记着的 {tag} 比镜像仓库里最新的还新，升级不动它")
        else:
            manifest[key] = newest
    if not upgrade:  # 升级时不抄，退回编排里锁定的
        manifest.update({key: recorded[key] for key in THIRD_PARTY if key in recorded})
    return manifest, notes


def handed_over(path, groups):
    """自己给的清单，或者 images save 存下来的目录里的那一份。"""
    if not path.exists():
        raise ProvisionError(f"没有 {path}。用安装镜像的，要把它也挂进容器：docker run 加 -v {path}:{path}:ro，或者放进工作目录里")
    if path.is_dir() and not (path / "images.env").is_file():
        raise ProvisionError(f"{path} 里没有 images.env：不是 images save 存下来的目录，或者没有存完")
    manifest = read_manifest(path / "images.env" if path.is_dir() else path)
    missing = [key for key in wanted(groups) if key not in manifest]
    if missing:
        raise ProvisionError(f"{path} 里还缺 {'、'.join(missing)}")
    return manifest


def changes(before, after):
    """换了哪些，一行一个。"""
    for key in (*IMAGES, *THIRD_PARTY):
        old, new = before.get(key), after.get(key)
        if old == new:
            continue
        name = IMAGES[key][0] if key in IMAGES else split_reference(new or old)[0]
        if not new:
            yield f"{name}：不再写在清单里"
        elif not old:
            yield f"{name}：{shown(new)}"
        elif split_reference(old)[0] != split_reference(new)[0]:
            yield f"{name}：{old.partition('@')[0]} → {new.partition('@')[0]}"
        elif shown(old) != shown(new):
            yield f"{name}：{shown(old)} → {shown(new)}"
        elif "@" in old and "@" in new:
            yield f"{name}：{shown(new)}，同一个版本号重新发布过，换成现在这份"
        else:
            yield f"{name}：{shown(new)}，{'记下了摘要' if '@' in new else '不再按摘要固定'}"


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--middleware-dir", required=True, type=Path, metavar="目录", help="有服务器参数文件 .env 的那个目录")
    parser.add_argument("--out", required=True, type=Path, metavar="文件", help="清单写到哪里")
    parser.add_argument("--images", metavar="latest|文件|目录")
    parser.add_argument("--upgrade", action="store_true")
    return parser


def main(arguments=None, registry=None):
    args = build_parser().parse_args(arguments)
    given = None if args.images in (None, "latest") else Path(args.images)
    try:
        groups = chosen_groups(server_settings(args.middleware_dir).get("MW_PROFILES", ""))
        recorded, notes = read_manifest(args.out) if args.out.exists() else {}, []
        if args.upgrade and given:
            raise ProvisionError("--upgrade 是去镜像仓库取最新的，不和自己给的清单一起用")
        if args.upgrade and not recorded:
            raise ProvisionError("--upgrade 是把记着的换成最新的，这里还没有记过。第一次给 --images latest")
        if given:
            manifest = handed_over(given, groups)
        else:
            manifest, notes = looked_up(recorded, groups, registry or Registry(logins=docker_logins()), args.upgrade)
        changed = write_private(args.out, manifest_text(manifest))
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        code = getattr(error, "code", 2)
        again = "，接着升级要再带上 --upgrade" if args.upgrade else ""
        print(f"service_images.py：{error}" + (f"。清单没有改{again}。不能上网的服务器用 images save 存下来的那一套；没有公开的镜像要先 docker login。"
                                               "都见安装镜像的 README.md" if code == 1 else ""), file=sys.stderr)
        return code
    except OSError as error:
        print(f"service_images.py：读写不了 {error.filename}", file=sys.stderr)
        return 2
    for line in (*changes(recorded, manifest), *notes):
        print(line, flush=True)
    print(f"镜像清单 {args.out}：{'写好了' if changed else '没有变化'}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
