#!/usr/bin/env python3
"""在一台有仓库检出的新机器上，从零到“中间件都起来了、Nacos 里有这个环境的全部配置、各服务的环境变量已裁好”。

要有 Python 3.9 以上、Docker（带 Compose 插件，2.3.0 以上）、Java 17 以上、ruby 与 terraform 1.14 以上。工作目录在 Git 仓库外，整个是私有的：

    middleware/                  ops/compose/middleware 的副本，连同这台机器的 .env
    data/                        中间件的数据根目录
    env/<环境>.env               环境参数文件
    tf/{keycloak,openbao}/       Terraform 状态，要保留
    rendered/<环境>/<分组>       渲染好的配置
    published/<环境>/<分组>      最近一次发布成功的那份，下次发布按它核对远端有没有被别人改过
    service-env/{compose,k8s}/   各服务进程的环境变量

每一步都可重复执行，整条再跑一遍不改变任何东西。哪一步失败就停在哪一步，修好后重跑同一条命令。
只打印步骤名与状态，以及子工具自己的输出（名字、键名与路径，不含值）。
退出码：0 全部完成；2 参数有问题；3 缺工具；其余沿用失败的那条子命令的退出码。
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from nacos_groups import GROUPS
from provision_env import DEPLOY_PROFILES, ProvisionError, derived_names, outside_git, write_private

REPOSITORY = Path(__file__).resolve().parents[2]
MIDDLEWARE = REPOSITORY / "ops" / "compose" / "middleware"
# 部署时生成的东西不跟着仓库检出走：检出里碰巧有也不拷，副本里已有的不动。与 ops/compose/middleware/.gitignore 一致。
GENERATED = (".env", "env", "images", "compose.images.yaml")


def copy_middleware(destination):
    """拷出中间件目录：部署只靠这一个目录，不读仓库里别的文件。"""
    def ignored(directory, names):
        top = Path(directory) == MIDDLEWARE
        return {name for name in names
                if name == "__pycache__" or (top and (name in GENERATED or name.endswith(".log")))}
    destination.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    shutil.copytree(MIDDLEWARE, destination, ignore=ignored, dirs_exist_ok=True)
    # 有的容器不以 root 运行，也要读得到 init/ 下的脚本，而 umask 收得紧的机器上检出的文件只有自己能读。
    # 效果等于 README.md 手工步骤里的 chmod -R a+rX init。
    for directory, _, files in os.walk(destination / "init"):
        for path in [directory, *(os.path.join(directory, name) for name in files)]:
            mode = os.stat(path).st_mode & 0o777
            os.chmod(path, mode | 0o444 | (0o111 if mode & 0o111 else 0))


class FreshEnvironment:
    """一台机器上的一个环境。每个步骤做完自己的文件操作，返回还要依次执行的命令。"""

    def __init__(self, args, work):
        self.args, self.work = args, work
        self.middleware, self.data = work / "middleware", work / "data"
        self.env_file = work / "env" / f"{args.env}.env"

    def bootstrap(self, *arguments):
        return [sys.executable, str(self.middleware / "bootstrap.py"), *arguments]

    def script(self, path, *arguments):
        return [sys.executable, str(REPOSITORY / "ops" / path), "--env", self.args.env, "--env-file", str(self.env_file),
                *arguments]

    def directory(self, kind, group):
        return self.work / kind / self.args.env / group

    def copy(self):
        copy_middleware(self.middleware)
        return []

    def init(self):
        return [self.bootstrap("init", "--host-type", self.args.host_type, "--advertise-host", self.args.advertise_host,
                               "--env", self.args.env, "--data-root", str(self.data))]

    def up(self):
        return [self.bootstrap("up")]

    def environment_file(self):
        settings = [] if self.env_file.exists() else self.first_settings()
        settings += self.args.set
        return [self.bootstrap("env-file", "--env", self.args.env, "--out", str(self.env_file),
                               *(part for item in settings for part in ("--set", item)))]

    def first_settings(self):
        """环境参数文件第一次生成时补三项，免得还要人先填一轮才能登记登录回调、通过健康检查；之后以文件为准。"""
        given = dict(item.partition("=")[::2] for item in self.args.set)
        gateway = given.get("GITHUB_GATEWAY_PUBLIC_URL") or f"http://{self.args.advertise_host}:7100"
        defaults = {
            "GITHUB_GATEWAY_PUBLIC_URL": gateway,
            "GITHUB_ADMIN_WEB_ORIGINS": gateway,           # 没有单独的管理台，来源就是网关自己
            "GITHUB_FLEET_HTTP_ANONYMOUS_PROBES": "true",  # 裁出的环境变量都是给容器用的
        }
        missing = [f"{key}={value}" for key, value in defaults.items() if key not in given]
        if missing:
            print("第一次生成，这几项先按这台机器补上，要改就直接改环境参数文件："
                  + "、".join(item.partition("=")[0] for item in missing), flush=True)
        return missing

    def provision(self):
        return [self.bootstrap("provision", "--env", self.args.env, "--env-file", str(self.env_file))]

    def keycloak(self):
        return [self.script("keycloak/apply_env.py", "--middleware-dir", str(self.middleware),
                            "--state-dir", str(self.work / "tf" / "keycloak"))]

    def openbao(self):
        command = self.script("openbao/apply_env.py", "--middleware-dir", str(self.middleware),
                              "--state-dir", str(self.work / "tf" / "openbao"))
        if self.args.kubernetes_auth:
            command += ["--kubernetes-auth", "--kubernetes-host", self.args.kubernetes_host,
                        "--kubernetes-ca-file", str(self.args.kubernetes_ca_file),
                        "--token-reviewer-jwt-file", str(self.args.token_reviewer_jwt_file),
                        "--kubernetes-namespace", self.args.kubernetes_namespace]
        return [command]

    def render(self):
        return [self.script("scripts/render_nacos.py", "--group", group, "--output", str(self.directory("rendered", group)))
                for group in GROUPS]

    def publish(self):
        commands = []
        for group in GROUPS:
            command = self.script("scripts/sync_nacos.py", "--group", group,
                                  "--directory", str(self.directory("rendered", group)), "--publish")
            previous = self.directory("published", group)
            commands.append(command + (["--previous", str(previous)] if previous.is_dir() else []))
        return commands

    def compare(self):
        return [self.script("scripts/sync_nacos.py", "--group", group, "--directory", str(self.directory("rendered", group)))
                for group in GROUPS]

    def snapshot(self):
        """走到这里说明远端与渲染结果逐份一致，留一份给下次发布当旧快照。"""
        for group in GROUPS:
            for file in sorted(self.directory("rendered", group).iterdir()):
                write_private(self.directory("published", group) / file.name, file.read_text(encoding="utf-8"))
        return []

    def service_env(self):
        public = self.data / "public"
        command = [sys.executable, str(REPOSITORY / "ops/scripts/provision_env.py"), "service-env", "--env", self.args.env,
                   "--env-file", str(self.env_file), "--profile", self.args.profile,
                   "--trust-bundle", str(public / "trust-bundle.pem"), "--extra-ca", str(public / "bootstrap-ca.pem")]
        return [command + ["--format", kind, "--out", str(self.work / "service-env" / kind)] for kind in ("compose", "k8s")]


STEPS = (
    ("拷出中间件目录", FreshEnvironment.copy),
    ("生成服务器参数文件", FreshEnvironment.init),
    ("起中间件", FreshEnvironment.up),
    ("生成环境参数文件", FreshEnvironment.environment_file),
    ("建库、消息账号与 Nacos 命名空间", FreshEnvironment.provision),
    ("配置 Keycloak", FreshEnvironment.keycloak),
    ("配置 OpenBao", FreshEnvironment.openbao),
    ("渲染配置", FreshEnvironment.render),
    ("发布配置", FreshEnvironment.publish),
    ("读回核对配置", FreshEnvironment.compare),
    ("留下发布快照", FreshEnvironment.snapshot),
    ("裁出服务的环境变量", FreshEnvironment.service_env),
)


def run(command):
    """子工具的输出直接给操作者看。返回退出码；被信号结束算 1。"""
    code = subprocess.run(command, cwd=REPOSITORY, stdin=subprocess.DEVNULL, check=False).returncode
    return code if 0 <= code <= 255 else 1


def check_tools():
    missing = [tool for tool in ("docker", "java", "ruby", os.environ.get("FLEET_TERRAFORM") or "terraform")
               if shutil.which(tool) is None]
    if missing:
        raise ProvisionError("这台机器上没有 " + "、".join(missing), 3)


def check_arguments(args):
    """动手之前就能看出来的参数问题都在这里拦住；返回工作目录的绝对路径。"""
    derived_names(args.env)
    cluster = {"--kubernetes-host": args.kubernetes_host, "--kubernetes-ca-file": args.kubernetes_ca_file,
               "--token-reviewer-jwt-file": args.token_reviewer_jwt_file, "--kubernetes-namespace": args.kubernetes_namespace}
    missing = [name for name, value in cluster.items() if not value]
    if args.kubernetes_auth and missing:
        raise ProvisionError("--kubernetes-auth 还要给 " + "、".join(missing))
    if not args.kubernetes_auth and len(missing) < len(cluster):
        raise ProvisionError("、".join(name for name in cluster if name not in missing) + " 要和 --kubernetes-auth 一起给")
    for name in ("kubernetes_ca_file", "token_reviewer_jwt_file"):
        if getattr(args, name):
            setattr(args, name, getattr(args, name).resolve())  # 子命令的工作目录是仓库根，相对路径要先换成绝对的
    return outside_git(args.work_dir).resolve()


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名", help="也是这台机器的主环境")
    parser.add_argument("--host-type", required=True, choices=("linux", "nas"))
    parser.add_argument("--advertise-host", required=True, metavar="主机",
                        help="服务与别的机器访问这台机器用的主机名或 IPv4 地址；容器里也要连得上")
    parser.add_argument("--work-dir", required=True, type=Path, metavar="目录", help="工作目录，在 Git 仓库外")
    parser.add_argument("--profile", choices=DEPLOY_PROFILES, default="test", help="服务的 Spring profile，缺省 test")
    parser.add_argument("--set", action="append", default=[], metavar="键=值",
                        help="写进环境参数文件，可重复；真实密钥直接改文件，别放命令行")
    cluster = parser.add_argument_group("Kubernetes 认证（原样交给 ops/openbao/apply_env.py；开过之后每次都要带，不带等于关掉）")
    cluster.add_argument("--kubernetes-auth", action="store_true")
    cluster.add_argument("--kubernetes-host", metavar="URL")
    cluster.add_argument("--kubernetes-ca-file", type=Path, metavar="文件")
    cluster.add_argument("--token-reviewer-jwt-file", type=Path, metavar="文件")
    cluster.add_argument("--kubernetes-namespace", metavar="命名空间")
    return parser


def main(arguments=None):
    args = build_parser().parse_args(arguments)
    title = ""
    try:
        work = check_arguments(args)
        check_tools()
        work.mkdir(parents=True, exist_ok=True, mode=0o700)
        environment = FreshEnvironment(args, work)
        for number, (title, step) in enumerate(STEPS, 1):
            label = f"[{number}/{len(STEPS)}] {title}"
            print(f"{label}：开始", flush=True)
            started = time.monotonic()
            for command in step(environment):
                code = run(command)
                if code:
                    print(f"{label}：失败，停在这一步（{Path(command[1]).name} 退出码 {code}）", file=sys.stderr, flush=True)
                    if command[1].endswith("sync_nacos.py"):
                        print(f"发布与核对的日志：{environment.env_file.parent / 'last-nacos-sync.log'}", file=sys.stderr, flush=True)
                    return code
            print(f"{label}：完成，{time.monotonic() - started:.0f} 秒", flush=True)
    except ProvisionError as error:
        print(f"fresh_environment.py：{title + '：' if title else ''}{error}", file=sys.stderr)
        return error.code
    except (OSError, shutil.Error) as error:
        print(f"fresh_environment.py：{title + '：' if title else ''}读写文件没有成功："
              f"{getattr(error, 'filename', None) or type(error).__name__}", file=sys.stderr)
        return 2
    print(f"{args.env} 已就绪：环境参数文件 {environment.env_file}，服务的环境变量 {work / 'service-env'}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
