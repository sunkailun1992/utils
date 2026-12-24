#!/usr/bin/env python3
"""复用仓库锁定的官方 Nacos SDK；默认只读，发布须显式 --publish 并用 --env 写明环境。"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile
from start_service import private_environment
from nacos_groups import DEFAULT_GROUP, GROUPS, RENDERED
from fleet_environment import (add_environment_argument, check_private_environment, default_env_file,
                               has_environment_token, resolve_environment)


def checked_directory(directory, group):
    """渲染目录名必须就是要发布的分组名（GithubNacosConfigSync 按目录名决定分组）。"""
    if group not in GROUPS or directory.name != group:
        raise ValueError("渲染目录名必须是要发布的分组名：" + "、".join(GROUPS))
    return directory


def check_rendered_for(directory, group, name):
    """目录里每份渲染结果的文件头都得写着这个环境、这个分组：给别的环境渲染的内容不会被发到这里。"""
    for file in sorted(directory.iterdir()):
        if file.suffix not in (".yaml", ".yml"):
            continue
        text = file.read_text()
        header = re.compile(rf"^# dataId：{re.escape(file.name)} \| group：{re.escape(group)} "
                            rf"\| namespace：{re.escape(name)}\s*$", re.M)
        if has_environment_token(text) or not header.search(text):
            raise ValueError(f"{file.name} 不是给 {name}/{group} 渲染的；未连接 Nacos")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    add_environment_argument(parser, writes=("publish",))
    parser.add_argument("--env-file", type=Path, help="私有环境文件，缺省按环境名取（github-dev 用 dev.env）")
    parser.add_argument("--group", choices=GROUPS, default=DEFAULT_GROUP)
    parser.add_argument("--directory", type=Path, help="渲染目录，缺省 nacos-rendered/<环境名>/<分组>，目录名须与分组一致")
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--previous", type=Path)
    args = parser.parse_args()
    name = resolve_environment(args, parser, writing=args.publish)
    env_file = args.env_file or default_env_file(name)
    try:
        directory = checked_directory(args.directory or RENDERED / name / args.group, args.group)
        private = private_environment(env_file)
        check_private_environment(private, name)
        check_rendered_for(directory, args.group, name)
    except ValueError as error:
        raise SystemExit(str(error)) from None
    env = {**os.environ, **private}
    scripts = Path(__file__).resolve().parent
    gateway = scripts.parents[2] / "gateway"
    with tempfile.TemporaryDirectory(prefix="github-nacos-") as temporary:
        init = Path(temporary) / "classpath.gradle"
        init.write_text("allprojects { tasks.register('githubNacosClasspath') { "
                        "doLast { println 'GITHUB_CP=' + configurations.runtimeClasspath.asPath } } }")
        build = subprocess.run(["./gradlew", "-q", "-I", str(init), "githubNacosClasspath", "--no-daemon"],
                               cwd=gateway, env=env, capture_output=True, text=True)
        paths = [line.removeprefix("GITHUB_CP=") for line in build.stdout.splitlines()
                 if line.startswith("GITHUB_CP=")]
        if build.returncode or not paths:
            raise SystemExit("无法解析已有 Nacos SDK classpath；未发布配置")
        command = ["java", "--class-path", paths[-1], str(scripts / "GithubNacosConfigSync.java"),
                   str(directory), "--namespace", name]
        if args.publish:
            command.append("--publish")
        if args.previous:
            command += ["--previous", str(args.previous)]
        result = subprocess.run(command, env=env, capture_output=True, text=True)
    log = env_file.parent / "last-nacos-sync.log"
    log.write_text(result.stdout + result.stderr)
    log.chmod(0o600)
    count = sum(line.startswith("verified ") for line in result.stdout.splitlines())
    print(f"{name}/{args.group}: {count} 个 dataId 已逐一读回核对；日志仅留私有目录")
    if result.returncode:
        print("校验或 CAS 发布未完成；请检查私有日志，不要把完整日志贴进仓库")
    raise SystemExit(result.returncode)
