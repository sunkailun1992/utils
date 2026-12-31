#!/usr/bin/env python3
"""不能上网的服务器要用的整套镜像：在能上网的机器上存成一个目录，拷过去再导入。

    offline_images.py save --out <目录> --installer <正在跑的安装镜像的 ID> [--images <清单>] [--platform <平台>]
    offline_images.py load --from <目录> --work-dir <工作目录>

存由安装镜像的 images save 调用，导入由 fresh_environment.py 调用。目录里：

    fleet-installer.tar              安装镜像自己，在那台服务器上先 docker load 它
    VERSION                          它的版本，导入时跑着的要是同一个
    images.env                       9 个服务、RAG 引擎与管理后台各用哪个镜像，只写标签；最后才写，有它才算存完
    services/{images.lock,*.tar}     它们的镜像包，由这里导入
    middleware/{images.lock,*.tar}   中间件的镜像包，由 bootstrap.py images load 导入

按摘要拉下来再存；导入前照 images.lock 核对过包里的内容，导入后再读回核对一遍。
退出码：0 成功；1 拉取、保存或导入没有成功；2 参数有问题，或者缺包；3 用不了 Docker。
"""
import argparse
import json
from pathlib import Path
import sys

from provision_env import ProvisionError, write_private
from service_images import THIRD_PARTY, docker_logins, handed_over, image_prefix, looked_up, manifest_text, split_reference, third_party, wanted
# 这几个在 compose/middleware 里，路径由 provision_env 加好
import bootstrap
from fleet_provision import GROUP_PLATFORMS, GROUPS, chosen_groups
from lock_images import PLATFORMS, Registry, lock_text, read_lock

OPS = Path(__file__).resolve().parents[1]
MIDDLEWARE, VERSION = OPS / "compose" / "middleware", OPS / "installer" / "VERSION"
INSTALLER = "fleet-installer"


def save_installer(docker, running, name, platform, archive):
    """安装镜像自己：存的就是正在跑的这一份。目标服务器是别的平台时，取同一次发布里那个平台的。"""
    here = docker.preflight()[0]
    if platform == here:
        docker.must(docker.command + ["tag", running, name], "给安装镜像打标签")
        bootstrap.write_archive(docker, name, platform, archive)
        return
    shown = docker.must(docker.command + ["image", "inspect", "--format", "{{json .RepoDigests}}", running], "查看安装镜像")
    published = next((reference for reference in json.loads(shown) or [] if reference.startswith(name.rpartition(":")[0] + "@")), "")
    if not published:
        raise ProvisionError(f"正在跑的安装镜像不是从 {image_prefix()} 拉下来的，取不到它给 {platform} 的那一份")
    docker.pull(published, platform, f"安装镜像给 {platform} 的那一份")
    docker.must(docker.command + ["tag", published, name], "给安装镜像打标签")
    bootstrap.write_archive(docker, name, platform, archive)
    # 有的镜像存储里一个标签只留得下一个平台，换回这台机器能跑的那一份。
    docker.pull(published, here, "安装镜像")
    docker.must(docker.command + ["tag", running, name], "给安装镜像打标签")


def save(args, registry):
    docker, out = bootstrap.Docker(MIDDLEWARE, {}), args.out
    platform = args.platform or docker.preflight()[0]
    groups = [group for group in GROUPS if GROUP_PLATFORMS.get(group, platform) == platform]
    listed = {**third_party(), **(handed_over(args.images, groups) if args.images else looked_up({}, groups, registry, False)[0])}
    # 自己的清单里可能写着那个平台没有的，例如从 x86_64 的服务器抄来的 RAG 引擎
    manifest = {key: listed[key] for key in (*wanted(groups), *(THIRD_PARTY if "engine" in groups else ()))}
    version, folder = VERSION.read_text(encoding="utf-8").strip(), out / "services"

    (out / "images.env").unlink(missing_ok=True)
    write_private(out / "VERSION", version + "\n", 0o644)
    name = f"{image_prefix()}/{INSTALLER}:{version}"
    save_installer(docker, args.installer, name, platform, out / f"{INSTALLER}.tar")
    print(f"{name}：已保存 {INSTALLER}.tar", flush=True)
    code = bootstrap.main(["images", "save", "--out", str(out / "middleware"), "--platform", platform], directory=MIDDLEWARE)
    if code:
        return code

    folder.mkdir(exist_ok=True)
    saved, locked = {}, {}
    for key, reference in manifest.items():
        repository, tag, digest = split_reference(reference)
        # 导入以后只能按标签用；只写了摘要的，拿摘要的开头当标签。
        saved[key] = name = bootstrap.short_name(f"{repository}:{tag or digest[7:19]}")
        locked[name] = registry.resolve(name, digest or tag)
        if platform not in locked[name]["platforms"]:
            raise ProvisionError(f"{name} 没有 {platform} 的镜像", 1)
        bootstrap.save_image(docker, name, locked[name]["index"], locked, platform, folder / bootstrap.archive_name(name))
    for stale in set(folder.glob("*.tar")) - {folder / bootstrap.archive_name(name) for name in locked}:
        stale.unlink()  # 上一次存的、这次换了版本的
    write_private(folder / "images.lock", lock_text(locked), 0o644)
    write_private(out / "images.env", manifest_text(saved), 0o644)
    print(f"{platform} 要用的都在 {out}。整个目录拷到那台服务器，怎么装见安装镜像 README.md 的“不能上网的服务器”", flush=True)
    return 0


def load(args):
    source, version = args.source, VERSION.read_text(encoding="utf-8").strip()
    for name in ("VERSION", "images.env"):
        if not (source / name).is_file():
            raise ProvisionError(f"{source} 里没有 {name}：不是 images save 存下来的目录，或者没有存完")
    saved = (source / "VERSION").read_text(encoding="utf-8").strip()
    if saved != version:
        raise ProvisionError(f"{source} 是 {saved} 的安装镜像存的，正在跑的是 {version}。用那个目录里的 {INSTALLER}.tar，或者在能上网的机器上用 {version} 重新存一次")
    middleware = args.work_dir / "middleware"
    server = bootstrap.load_server(middleware)
    groups, docker = chosen_groups(server.get("MW_PROFILES", "")), bootstrap.Docker(middleware, server, offline=False)
    manifest, locked, platform = handed_over(source, groups), read_lock(source / "services" / "images.lock"), docker.preflight()[0]
    keys = [*wanted(groups), *(key for key in THIRD_PARTY if "engine" in groups and key in manifest)]
    archives = {manifest[key]: source / "services" / bootstrap.archive_name(manifest[key]) for key in keys}
    missing = [archive.name for archive in archives.values() if not archive.is_file()]
    if missing:
        raise ProvisionError(f"{source / 'services'} 里缺这几个包，一个都没有导入：{'、'.join(missing)}")
    checked = [(name, archive, bootstrap.checked_archive(archive, name, locked, platform)[0]) for name, archive in archives.items()]
    for name, archive, config in checked:
        docker.must(docker.command + ["load", "--input", str(archive)], f"导入 {name} ")
        try:
            bootstrap.loaded_identity(docker, name, config)
        except ProvisionError as error:
            raise ProvisionError(f"{error}。先不要接着装：docker image rm {name} 后带着 --images 再来一次，还是这样就不要用这份包", error.code) from None
        print(f"{name}：已核对并导入", flush=True)
    return 0


def main(arguments=None, registry=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="action", required=True, metavar="动作")
    saving = commands.add_parser("save", help="在能上网的机器上存")
    saving.add_argument("--out", required=True, type=Path, metavar="目录")
    saving.add_argument("--installer", required=True, metavar="镜像 ID", help="正在跑的安装镜像")
    saving.add_argument("--images", type=Path, metavar="文件", help="自己给的清单，写法同 images.env；不给就取镜像仓库里最新的")
    saving.add_argument("--platform", choices=PLATFORMS, help="目标服务器的平台；缺省与这台机器的 Docker 相同")
    loading = commands.add_parser("load", help="在不能上网的服务器上导入")
    loading.add_argument("--from", required=True, dest="source", type=Path, metavar="目录")
    loading.add_argument("--work-dir", required=True, type=Path, metavar="目录", help="fresh_environment.py 的工作目录，绝对路径")
    args = parser.parse_args(arguments)
    try:
        return save(args, registry or Registry(logins=docker_logins())) if args.action == "save" else load(args)
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        print(f"offline_images.py：{error}", file=sys.stderr)
        return getattr(error, "code", 2)
    except OSError as error:
        print(f"offline_images.py：读写不了 {error.filename}（{error.strerror}）", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
