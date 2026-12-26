#!/usr/bin/env python3
"""使用私有配置启动个人 GitHub 服务，不执行 env 文件中的 shell 代码。"""
import argparse
import os
from pathlib import Path
import shlex
import subprocess

from fleet_environment import (DEFAULT_ENVIRONMENT, add_environment_argument, check_private_environment,
                               default_env_file, resolve_environment)

SERVICES = ("gateway", "user", "message", "report", "ai", "ai-agent", "ai-memory", "rag", "mcp")
# 服务只有一个 prod profile；灰度实例再叠一个 canary，换注册名与泳道。这与环境名是两回事：环境名决定连哪个命名空间。
NORMAL, CANARY = "prod", "prod,canary"


def private_environment(path):
    if path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o077:
        raise ValueError("私有环境文件必须是 mode 0600 的普通文件")
    values = {}
    for line in path.read_text().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, value = line.split("=", 1)
        if not key.startswith("GITHUB_") or not key.replace("_", "").isalnum():
            raise ValueError("环境文件只接受 GITHUB_* 键")
        tokens = shlex.split(value)
        if len(tokens) > 1:
            raise ValueError("环境值必须是单个带引号或不带引号的字符串")
        values[key] = tokens[0] if tokens else ""
    return values


def service_environment(base, values, name=DEFAULT_ENVIRONMENT, canary=False):
    """服务进程的环境：继承的环境加私有值，再定死正常还是灰度、连哪个环境；Nacos 管理员账号一律不给服务。"""
    merged = {**base, **values, "APP_ENV": CANARY if canary else NORMAL, "GITHUB_NACOS_NAMESPACE": name}
    return {key: value for key, value in merged.items() if not key.startswith("GITHUB_NACOS_ADMIN_")}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("service", choices=SERVICES)
    add_environment_argument(parser)
    parser.add_argument("--canary", action="store_true",
                        help="起灰度实例；同一台机器上已有正常实例时，先用 SERVER_PORT 换个端口")
    parser.add_argument("--env-file", type=Path, help="私有环境文件，缺省按环境名取（github-dev 用 dev.env）")
    parser.add_argument("--repos-root", type=Path, default=Path(__file__).resolve().parents[3])
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    if args.canary and args.service == "gateway":
        parser.error("网关按规则选路，没有灰度实例")
    name = resolve_environment(args, parser)
    values = private_environment(args.env_file or default_env_file(name))
    check_private_environment(values, name)
    if not values.get("GITHUB_NACOS_SERVER_ADDR"):
        raise ValueError("缺少 GITHUB_NACOS_SERVER_ADDR")
    repo = args.repos_root / args.service
    jars = sorted(p for p in (repo / "build/libs").glob("*.jar")
                  if not p.name.endswith(("-plain.jar", "-test-fixtures.jar")))
    if len(jars) != 1:
        raise ValueError("请先完成对应服务 bootJar，build/libs 必须只有一个可部署 jar")
    command = ["java", "-jar", str(jars[0])]
    print(f"{args.service}：{'灰度' if args.canary else '正常'}实例，命名空间 {name}；私有值不输出", flush=True)
    if not args.dry_run:
        raise SystemExit(subprocess.call(command, cwd=repo,
                                         env=service_environment(os.environ, values, name, args.canary)))
