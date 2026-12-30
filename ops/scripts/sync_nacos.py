#!/usr/bin/env python3
"""复用仓库锁定的官方 Nacos SDK；默认只读，发布须显式 --publish 并用 --env 写明环境。"""
import argparse
import os
from pathlib import Path
import re
import subprocess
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


def write_log(log, result):
    """子命令的输出可能带配置内容，只留在私有目录，每次运行盖掉上一次的。"""
    log.write_text(result.stdout + result.stderr)
    log.chmod(0o600)


def jars(entry):
    """类路径里的一段有哪些 jar；“目录/*”是 java 自己认的写法，指那个目录里全部的 jar。"""
    path = Path(entry)
    return list(path.parent.glob("*.jar")) if path.name == "*" else [path] if path.suffix == ".jar" and path.is_file() else []


def nacos_classpath(log):
    """官方 SDK 的运行类路径。环境变量 FLEET_NACOS_CLASSPATH 指着备好的 SDK 时就用它，安装镜像里是这样，不用联网；
    没给就由 ops/tools/nacos-sync 这个独立的 Gradle 工程解析，用不到私有值，也就不传给它。"""
    prepared = os.environ.get("FLEET_NACOS_CLASSPATH")
    if prepared:
        if not any(jars(entry) for entry in prepared.split(os.pathsep)):
            raise SystemExit("FLEET_NACOS_CLASSPATH 指的地方没有 jar，没有连接 Nacos")
        return prepared
    # 经 sh 调用，不靠 gradlew 的可执行位：有的检出方式会丢掉它。
    result = subprocess.run(["sh", "./gradlew", "-q", "-p", "ops/tools/nacos-sync", "printNacosClasspath", "--no-daemon"],
                            cwd=Path(__file__).resolve().parents[2], capture_output=True, text=True)
    paths = [line.removeprefix("NACOS_CLASSPATH=") for line in result.stdout.splitlines()
             if line.startswith("NACOS_CLASSPATH=")]
    if result.returncode or not paths:
        write_log(log, result)
        raise SystemExit("解析不出 Nacos SDK 的类路径，没有连接 Nacos；Gradle 的输出在私有日志里")
    return paths[-1]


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
    scripts, log = Path(__file__).resolve().parent, env_file.parent / "last-nacos-sync.log"
    command = ["java", "--class-path", nacos_classpath(log), str(scripts / "GithubNacosConfigSync.java"),
               str(directory), "--namespace", name]
    if args.publish:
        command.append("--publish")
    if args.previous:
        command += ["--previous", str(args.previous)]
    result = subprocess.run(command, env=env, capture_output=True, text=True)
    write_log(log, result)
    count = sum(line.startswith("verified ") for line in result.stdout.splitlines())
    print(f"{name}/{args.group}: {count} 个 dataId 已逐一读回核对；日志仅留私有目录")
    if result.returncode:
        print("校验或 CAS 发布未完成；请检查私有日志，不要把完整日志贴进仓库")
    raise SystemExit(result.returncode)
