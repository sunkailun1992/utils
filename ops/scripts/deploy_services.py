#!/usr/bin/env python3
"""起 9 个服务，开了可选分组的连同 RAG 引擎与管理后台一起，等到全部健康。服务的环境变量与身份备好以后，由 fresh_environment.py 调用。

用哪个镜像看工作目录的 images.env（service_images.py 写的）。服务目录 services/ 的 .env 里有一段归它写，每次重写：叠哪几份编排、几个目录在哪、
端口、镜像。人写在这一段外面的不动，同名的以人写的为准。以后在那个目录里直接敲 docker compose，用的也是这一份。

服务启动时才读 Nacos 的配置与信任的 CA，所以把它们的指纹写成容器的标签：变了，Compose 就重建容器；没变就不动。在跑的灰度实例不归它管，
还在用旧配置的只点名。

退出码：0 成功；2 参数或参数文件有问题；3 用不了 Docker；4 有服务没起来或不健康。
"""
import argparse
import hashlib
from pathlib import Path
import re
import sys

from provision_env import ProvisionError, write_private
from terraform_env import environment_settings
# 这几个在 compose/middleware 里，路径由 provision_env 加好
import bootstrap
from fleet_provision import chosen_groups, masker
from service_images import read_manifest

# .env 里归安装程序写的那一段，按行首认。
BEGIN, END = "# >>> fleet-installer", "# <<< fleet-installer"
# 可选分组 -> 要叠的那份编排。
OVERLAYS = {"engine": "compose.engine.yaml", "web": "compose.web.yaml", "monitoring": "compose.monitoring.yaml"}
OVERRIDE = "compose.override.yaml"
SHARED = ("FLEET_IMAGE_REGISTRY", "FLEET_IMAGE_TAG")  # 不逐个写，用一个前缀加一个标签写整套镜像
REVISION = "fleet.config-revision"  # 与服务编排里的标签同名


class Services(bootstrap.Docker):
    """服务目录的那个 Compose 项目。编排文件与变量都写在它的 .env 里，命令行上不带 -f。"""

    probes = {"rag-engine-envoy": ("rag-engine", (
        "python", "-c", "import socket; socket.create_connection(('rag-engine-envoy', 8443), 5).close()"))}

    def __init__(self, directory, server, environment):
        super().__init__(directory, server)
        self.mask = masker(server, environment)
        self.compose = self.command + ["compose", "--project-directory", str(directory)]

    def left_alone(self, project, services, revision):
        """这个项目里在跑、这次没有动的：(还在用旧配置的灰度实例, 现在的编排里没有的容器)。"""
        shown = '{{.Names}} {{.Label "com.docker.compose.service"}} {{.Label "' + REVISION + '"}}'
        result = self.run(self.command + ["ps", "--filter", "label=com.docker.compose.project=" + project, "--format", shown], timeout=60)
        canaries, left = [], []
        for line in result.out.splitlines():
            name, service, label = (line.split(" ") + ["", ""])[:3]
            if service.endswith("-canary"):
                canaries += [service] if label != revision else []
            elif service not in services:
                left.append(name)
        return sorted(canaries), sorted(left)


def config_revision(work, name, data):
    """服务启动时才读的那些东西的指纹：最近发布的 Nacos 配置与两份 CA。canary.yaml 发布以后立刻生效，不算在里面。"""
    files = [path for path in sorted((work / "published" / name).glob("*/*")) if path.name != "canary.yaml"]
    if not files:
        raise ProvisionError("还没有发布过 Nacos 配置，服务起不来：用 fresh_environment.py 或安装镜像重跑，前面几步会发布")
    found = hashlib.sha256()
    for path in (*files, data / "public" / "bootstrap-ca.pem", data / "public" / "trust-bundle.pem"):
        found.update(f"{path.parent.name}/{path.name}\0".encode() + path.read_bytes() + b"\0")
    return found.hexdigest()[:16]


def compose_settings(work, server, manifest, revision):
    """服务目录的 .env 里归安装程序写的那几项。端口、域名、分组都从服务器参数文件来，改那一处就行。"""
    groups, data = chosen_groups(server.get("MW_PROFILES", "")), Path(server["MW_DATA_ROOT"])
    bound = server.get("MW_BIND_ADDRESS", "")

    def published(port):
        return port if bound in ("", "0.0.0.0") else f"{bound}:{port}"

    files = ["compose.yaml", *(overlay for group, overlay in OVERLAYS.items() if group in groups)]
    values = {"COMPOSE_FILE": ":".join(files + ([OVERRIDE] if (work / "services" / OVERRIDE).exists() else [])),
              "FLEET_SERVICE_ENV_DIR": work / "service-env" / "compose", "FLEET_IDENTITY_ROOT": work / "identity",
              "FLEET_EXTRA_CA_FILE": data / "public" / "bootstrap-ca.pem", "FLEET_CONFIG_REVISION": revision,
              # 叠上管理后台，网关就采信它转来的来源地址，自己的端口不能再对外。
              "FLEET_GATEWAY_PUBLISH": "127.0.0.1:7100" if "web" in groups else published("7100")}
    if server.get("MW_TZ"):
        values["FLEET_TZ"] = server["MW_TZ"]
    if server.get("MW_PUBLIC_HOST"):
        values["FLEET_EXTRA_HOST"] = f"{server['MW_PUBLIC_HOST']}:{server.get('MW_PUBLIC_HOST_ADDRESS') or 'host-gateway'}"
    if "engine" in groups:
        values.update(FLEET_RAG_ENGINE_PUBLISH=published(server.get("MW_RAG_ENGINE_PORT") or "18091"),
                      FLEET_RAG_ENGINE_AGENT_DIR=data / "agents" / "rag-engine", FLEET_TRUST_BUNDLE_FILE=data / "public" / "trust-bundle.pem")
    if "web" in groups:
        values.update(FLEET_WEB_PUBLISH=published(server.get("MW_WEB_PORT") or "443"), FLEET_WEB_TLS_DIR=data / "tls" / "web")
    if "monitoring" in groups:
        values.update(FLEET_LOG_DIR=data / "service-logs", FLEET_MIDDLEWARE_NETWORK=f"{server.get('MW_PROJECT') or 'fleet-mw'}_default")
    return {key: str(value) for key, value in {**values, **manifest}.items()}


def split_text(text, path):
    """.env 拆成安装程序那一段之前、之后的行。"""
    lines = text.splitlines()
    starts, ends = ([number for number, line in enumerate(lines) if line.startswith(mark)] for mark in (BEGIN, END))
    if not starts and not ends:
        return lines, []
    if len(starts) != 1 or len(ends) != 1 or starts[0] > ends[0]:
        raise ProvisionError(f"{path} 里归安装程序写的那一段对不上：从“{BEGIN}”到“{END}”应当恰好有一段。把这两行和它们中间的删掉再重跑，会重新写")
    return lines[:starts[0]], lines[ends[0] + 1:]


def own_settings(lines):
    """人自己写的 {键: 值}。"""
    found = {}
    for line in lines:
        key, separator, raw = line.partition("=")
        if separator and not line.lstrip().startswith("#"):
            found[re.sub(r"^\s*export\s+", "", key).strip()] = re.split(r"\s+#", raw.strip(), maxsplit=1)[0].strip("'\"")
    return found


def merged_text(before, after, values, own):
    """新的 .env：安装程序那一段换成新的，别的一个字不动；人自己写了的键不再写一遍。"""
    block = [BEGIN + "：这一段每次重跑都重写。要改其中一项，写到这一段外面，同名的以外面的为准"]
    for key, value in values.items():
        if key not in own:
            bootstrap.set_server_value(block, key, value)
    separated = [""] if before and before[-1].strip() else []
    return "\n".join([*before, *separated, *block, END, *after]) + "\n"


def check_own_files(own, values, path):
    """人自己写了 COMPOSE_FILE 的，开着的分组要的那几份都要在里面。"""
    written = {Path(part).name for part in own.get("COMPOSE_FILE", values["COMPOSE_FILE"]).split(":")}
    missing = [name for name in values["COMPOSE_FILE"].split(":") if name not in written and name != OVERRIDE]
    if missing:
        raise ProvisionError(f"{path} 里自己写了 COMPOSE_FILE，开着的分组还要 {'、'.join(missing)}：补上，或者删掉那一行，交给安装程序写")


def check_own_images(own, manifest, path):
    """人用 SHARED 写了整套镜像的：清单里逐个写的会盖过它，版本就悄悄换了。每个镜像都另外逐个写了的，那两行用不上，不管。"""
    written = [key for key in SHARED if key in own]
    if written and not set(manifest) <= set(own):
        raise ProvisionError(f"{path} 里自己写了 {'、'.join(written)}，images.env 里又逐个写着镜像，不知道该用哪一套。用 images.env 的，就把自己写的删掉；"
                             "用自己那一套的，照 images.env 的写法逐个写成一份文件，重跑时用 --images 给，再把它们删掉")


def deploy(args):
    work, directory = args.work_dir, args.work_dir / "services"
    server, environment = bootstrap.load_server(work / "middleware"), environment_settings(args.env_file, args.env)
    if not (work / "images.env").exists():
        raise ProvisionError(f"没有镜像清单 {work / 'images.env'}：加 --images latest 重跑")
    revision = config_revision(work, args.env, Path(server["MW_DATA_ROOT"]))
    manifest, path = read_manifest(work / "images.env"), directory / ".env"
    values = compose_settings(work, server, manifest, revision)
    before, after = split_text(path.read_text(encoding="utf-8") if path.exists() else "", path)
    own = own_settings([*before, *after])
    check_own_files(own, values, path)
    check_own_images(own, manifest, path)
    write_private(path, merged_text(before, after, values, own))
    kept = [key for key in values if key in own]
    if kept:
        print(f"{path} 里这几项照你自己写的，不跟着变：{'、'.join(kept)}。要交给安装程序管，就把那几行删掉再重跑", flush=True)
    docker = Services(directory, server, environment)
    services = docker.services()
    code = bootstrap.start(docker, services, 2 * bootstrap.start_timeout(server))
    if code:
        return code
    canaries, left = docker.left_alone(own.get("COMPOSE_PROJECT_NAME") or "fleet-services", services, revision)
    if canaries:
        print(f"灰度实例 {'、'.join(canaries)} 用的还是以前的配置，没有动。要换上新的，照 {directory / 'README.md'} 的“换私有值之后要重启谁”点名重建", flush=True)
    if left:
        print(f"这几个容器不在现在的编排里，还在跑，多半是去掉的分组留下的。不要了就停掉：docker rm --force {' '.join(left)}", flush=True)
    return 0


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--env-file", required=True, type=Path, metavar="文件", help="这个环境的参数文件")
    parser.add_argument("--work-dir", required=True, type=Path, metavar="目录", help="fresh_environment.py 的工作目录，绝对路径")
    try:
        return deploy(parser.parse_args(arguments))
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        print(f"deploy_services.py：{error}", file=sys.stderr)
        return getattr(error, "code", 2)
    except OSError as error:
        print(f"deploy_services.py：读写不了 {error.filename}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
