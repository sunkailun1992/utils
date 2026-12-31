#!/usr/bin/env python3
"""在一台有仓库检出的新机器上，从零到“中间件都起来了、Nacos 里有这个环境的全部配置、各服务的环境变量与身份都备好”。给了 --images，
就连 9 个服务、RAG 引擎与管理后台一起起好，再给 --admin 就建好第一个管理员。最后自检：每个组件真的用一遍，列出还要人调整的。

要有 Python 3.9 以上、Docker（带 Compose 插件，2.3.0 以上）、Java 17 以上、ruby 与 terraform 1.14 以上。登记身份那一步要 root：
凭据得归容器里的用户；不是 root 就跳过它，别的照做。工作目录在 Git 仓库外，整个是私有的：

    middleware/                  ops/compose/middleware 的副本，连同这台机器的 .env
    services/                    ops/compose/services 的副本
    data/                        中间件的数据根目录
    env/<环境>.env               环境参数文件
    tf/{keycloak,openbao}/       Terraform 状态，要保留
    rendered/<环境>/<分组>       渲染好的配置
    published/<环境>/<分组>      最近一次发布成功的那份，下次发布按它核对远端有没有被别人改过
    service-env/{compose,k8s}/   各服务进程的环境变量
    identity/<环境>/<服务>/      各服务向 OpenBao 取证用的凭据
    images.env                   9 个服务、RAG 引擎与管理后台各用哪个镜像，给过 --images 才有；还没定下时，那个参数先记在 images.request 里
    admin/<登录名>.txt           要建的管理员与他的临时口令，给过 --admin 才有

每一步都可重复执行，整条再跑一遍不改变任何东西。哪一步失败就停在哪一步，修好后重跑；重跑只要 --work-dir，别的参数以
middleware/.env 为准（开着 Kubernetes 认证的，那几个参数还要给，漏了会说）。只打印步骤名与状态，以及子工具自己的输出（名字、键名
与路径，不含值）。
退出码：0 全部完成；1 自检有没过的；2 参数有问题；3 缺工具，或者这台机器解析不到公开域名；130 被 Ctrl-C 中断；其余沿用失败的那条子命令的退出码。
"""
import argparse
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import time

from first_admin import check_username
from nacos_groups import GROUPS
from provision_env import ProvisionError, derived_names, outside_git, read_environment, write_private
from service_images import handed_over
from terraform_env import interrupts_deferred, kubernetes_choice, server_settings, service_url
# 这两个在 compose/middleware 里，路径由 provision_env 加好
from bootstrap import check_public_host, chosen_groups, enrolled, expected_agents, unregistered
from fleet_provision import SERVICES, gateway_address

REPOSITORY = Path(__file__).resolve().parents[2]
COMPOSE = REPOSITORY / "ops" / "compose"
REQUEST = "images.request"  # 记着 --images 给的是什么，镜像都定下、导入好了就删掉
# 部署时生成的东西不跟着仓库检出走：检出里碰巧有也不拷，副本里已有的不动。与各目录的 .gitignore 一致。
GENERATED = {"middleware": (".env", "env", "images", "compose.images.yaml"),
             "services": (".env", "compose.override.yaml", "service-env", "identity")}


def copy_deployment(name, destination):
    """拷出 ops/compose 里的一个目录：部署只靠它自己，不读仓库里别的文件。"""
    source = COMPOSE / name

    def ignored(directory, names):
        top = Path(directory) == source
        return {entry for entry in names
                if entry == "__pycache__" or (top and (entry in GENERATED[name] or entry.endswith(".log")))}
    destination.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    shutil.copytree(source, destination, ignore=ignored, dirs_exist_ok=True)
    # 有的容器不以 root 运行，也要读得到 init/ 下的脚本，而 umask 收得紧的机器上检出的文件只有自己能读。
    # 效果等于 README.md 手工步骤里的 chmod -R a+rX init。
    for directory, _, files in os.walk(destination / "init"):
        for path in [directory, *(os.path.join(directory, file) for file in files)]:
            mode = os.stat(path).st_mode & 0o777
            os.chmod(path, mode | 0o444 | (0o111 if mode & 0o111 else 0))


class FreshEnvironment:
    """一台机器上的一个环境。每个步骤做完自己的文件操作，返回还要依次执行的命令。"""

    def __init__(self, args, work):
        self.args, self.work = args, work
        self.middleware, self.data = work / "middleware", work / "data"
        self.env_file, self.images, self.asked = work / "env" / f"{args.env}.env", work / "images.env", work / REQUEST

    def bootstrap(self, *arguments):
        return [sys.executable, str(self.middleware / "bootstrap.py"), *arguments]

    def script(self, path, *arguments):
        return [sys.executable, str(REPOSITORY / "ops" / path), "--env", self.args.env, "--env-file", str(self.env_file),
                *arguments]

    def directory(self, kind, group):
        return self.work / kind / self.args.env / group

    def server(self):
        """这台机器的服务器参数，init 之后才有。"""
        return server_settings(self.middleware)

    def copy(self):
        copy_deployment("middleware", self.middleware)
        copy_deployment("services", self.work / "services")
        # 用哪些镜像、要建谁，都先记下：中间停了，重跑不用再给
        if self.args.images:
            write_private(self.asked, self.args.images + "\n")
        if self.args.admin:
            file = self.work / "admin" / f"{self.args.admin}.txt"
            for other in file.parent.glob("*.txt"):
                if other != file and not other.stat().st_size:  # 上一次给的，还没动手建
                    other.unlink()
                    print(f"{other.stem} 还没有建，换成这次给的 {self.args.admin}", flush=True)
            if not file.exists():
                write_private(file, "")
        return []

    def init(self):
        given = (("--env", self.args.env), ("--host-type", self.args.host_type), ("--advertise-host", self.args.advertise_host),
                 ("--public-host", self.args.public_host), ("--data-root", str(self.data)), ("--profiles", self.args.profiles))
        return [self.bootstrap("init", *(part for flag, value in given if value is not None for part in (flag, value)))]

    def choose_images(self):
        """定下 9 个服务、RAG 引擎与管理后台各用哪个镜像。给的是 images save 存下来的目录，就连中间件的一起导入。"""
        if not (self.args.images or self.args.upgrade or self.images.exists()):
            return []
        commands = [[sys.executable, str(REPOSITORY / "ops/scripts/service_images.py"), "--middleware-dir", str(self.middleware), "--out", str(self.images),
                     *(["--images", self.args.images] if self.args.images else []), *(["--upgrade"] if self.args.upgrade else [])]]
        if self.args.images not in (None, "latest") and Path(self.args.images).is_dir():
            commands += [[sys.executable, str(REPOSITORY / "ops/scripts/offline_images.py"), "load", "--from", self.args.images, "--work-dir", str(self.work)],
                         self.bootstrap("images", "load", "--from", str(Path(self.args.images) / "middleware"))]
        return commands

    def up(self):
        self.asked.unlink(missing_ok=True)  # 都定下、导入好了，以后照 images.env
        # 证书代理留到登记之后再起：凭据失效时它们起不来，会让这一步失败，就走不到重新登记了。
        return [self.bootstrap("up", "--skip-identity")]

    def environment_file(self):
        settings = self.followed_settings() if self.env_file.exists() else self.first_settings()
        settings += self.args.set
        return [self.bootstrap("env-file", "--env", self.args.env, "--out", str(self.env_file),
                               *(part for item in settings for part in ("--set", item)))]

    def first_settings(self):
        """环境参数文件第一次生成时补上这几项，免得还要人先填一轮才能登记登录回调、通过健康检查；之后以文件为准。"""
        given, server = dict(item.partition("=")[::2] for item in self.args.set), self.server()
        defaults = {"GITHUB_FLEET_HTTP_ANONYMOUS_PROBES": "true"}  # 裁出的环境变量都是给容器用的
        if "web" not in chosen_groups(server.get("MW_PROFILES", "")):  # 开了它，这两个地址由它给，不许另外写
            gateway = given.get("GITHUB_GATEWAY_PUBLIC_URL") or gateway_address(server["MW_ADVERTISE_HOST"])
            # 没有单独的管理台，来源就是网关自己
            defaults = {"GITHUB_GATEWAY_PUBLIC_URL": gateway, "GITHUB_ADMIN_WEB_ORIGINS": gateway, **defaults}
        missing = [f"{key}={value}" for key, value in defaults.items() if key not in given]
        if missing:
            print("第一次生成，这几项先按这台机器补上，要改就直接改环境参数文件："
                  + "、".join(item.partition("=")[0] for item in missing), flush=True)
        return missing

    def followed_settings(self):
        """两个对外地址里，安装程序替人填的跟着这台机器走：换了服务器的地址、关掉了管理后台，都换成网关现在的地址。人自己填的不动。"""
        given, server = dict(item.partition("=")[::2] for item in self.args.set), self.server()
        if "web" in chosen_groups(server.get("MW_PROFILES", "")):
            return []
        values = read_environment(self.env_file, self.args.env)
        filled = {"", gateway_address(values.get("GITHUB_POSTGRESQL_HOST", "")), values.get("GITHUB_ADMIN_WEB_URL", "")}
        gateway = given.get("GITHUB_GATEWAY_PUBLIC_URL") or gateway_address(server["MW_ADVERTISE_HOST"])
        followed = [f"{key}={gateway}" for key in ("GITHUB_GATEWAY_PUBLIC_URL", "GITHUB_ADMIN_WEB_ORIGINS")
                    if key not in given and values.get(key, "") in filled - {gateway}]
        if followed:
            print(f"跟着换成 {gateway}：" + "、".join(item.partition("=")[0] for item in followed), flush=True)
        return followed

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
        elif self.args.kubernetes_auth is False:
            command.append("--no-kubernetes-auth")
        return [command]

    def render(self):
        commands = []
        for group in GROUPS:
            output = self.directory("rendered", group)
            # 换了新版、有模板退役时，上一版渲染出来的那份先拿掉：render_nacos.py 见到不认识的文件就停
            for file in output.glob("*"):
                if not (REPOSITORY / "ops" / "nacos" / group / file.name).exists():
                    file.unlink()
            commands.append(self.script("scripts/render_nacos.py", "--group", group, "--output", str(output)))
        return commands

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
                   "--env-file", str(self.env_file), "--trust-bundle", str(public / "trust-bundle.pem"), "--extra-ca", str(public / "bootstrap-ca.pem")]
        return [command + ["--format", kind, "--out", str(self.work / "service-env" / kind)] for kind in ("compose", "k8s")]

    def enroll(self):
        """给证书代理与各服务登记 OpenBao 身份。服务装在集群里时凭 ServiceAccount 取证，只登记代理。"""
        server = self.server()
        if os.geteuid() != 0:
            print("不是 root，跳过：凭据要归容器里的用户。用 root 跑 ops/openbao/enroll_service.py 登记，命令见 "
                  "ops/compose/middleware/README.identity.md", flush=True)
            for note in unregistered(server):
                print(note, flush=True)
            return []
        token = self.data / "openbao" / "operator" / "root-token"
        command = [sys.executable, str(REPOSITORY / "ops/openbao/enroll_service.py"), "--trust-domain", self.args.env,
                   "--addr", service_url(server, "MW_OPENBAO_PORT", "8200"), "--ca-file", str(self.data / "public" / "trust-bundle.pem"),
                   *(["--token-file", str(token)] if token.exists() else []),  # 初始化产出挪走以后，用环境变量 BAO_TOKEN 给
                   "--agent", *expected_agents(server), "--agent-root", str(self.data / "agents"), "--agent-owner", "100:1000"]
        if not self.args.kubernetes_auth:
            command += ["--service", *SERVICES, "--identity-root", str(self.work / "identity"), "--owner", "10001:10001"]
        return [command]

    def up_with_identity(self):
        server = self.server()
        return [self.bootstrap("up")] if any(enrolled(server, agent) for agent in expected_agents(server)) else []

    def deploy(self):
        if not self.images.exists():
            print(f"没有给过 --images，不起。要起就加 --images latest 重跑，或者照 {self.work / 'services' / 'README.md'} 自己起", flush=True)
            return []
        return [self.script("scripts/deploy_services.py", "--work-dir", str(self.work))]

    def administrators(self):
        files = sorted((self.work / "admin").glob("*.txt"))
        if not files:
            print("没有给过 --admin，不建。要建就加 --admin <登录名> 重跑", flush=True)
        return [self.script("scripts/first_admin.py", "--middleware-dir", str(self.middleware), "--username", file.stem, "--password-file", str(file))
                for file in files]

    def check(self):
        return [self.script("scripts/self_check.py", "--work-dir", str(self.work))]


STEPS = (
    ("拷出部署目录", FreshEnvironment.copy),
    ("生成服务器参数文件", FreshEnvironment.init),
    # 排在下面两步之前：查镜像、拉镜像最容易停，第一次给的 --set 这时已经记下，重跑不用再给
    ("生成环境参数文件", FreshEnvironment.environment_file),
    ("定下用哪些镜像", FreshEnvironment.choose_images),
    ("起中间件", FreshEnvironment.up),
    ("建库、消息账号与 Nacos 命名空间", FreshEnvironment.provision),
    ("配置 Keycloak", FreshEnvironment.keycloak),
    ("配置 OpenBao", FreshEnvironment.openbao),
    ("渲染配置", FreshEnvironment.render),
    ("发布配置", FreshEnvironment.publish),
    ("读回核对配置", FreshEnvironment.compare),
    ("留下发布快照", FreshEnvironment.snapshot),
    ("裁出服务的环境变量", FreshEnvironment.service_env),
    ("登记身份", FreshEnvironment.enroll),
    ("起证书代理", FreshEnvironment.up_with_identity),
    ("起 9 个服务、RAG 引擎与管理后台", FreshEnvironment.deploy),
    ("建第一个管理员", FreshEnvironment.administrators),
    ("自检", FreshEnvironment.check),
)


def run(command):
    """子工具的输出直接给操作者看。返回退出码；被信号结束算 1。按了 Ctrl-C 也等它收完尾再停。"""
    with interrupts_deferred() as received:
        code = subprocess.run(command, cwd=REPOSITORY, stdin=subprocess.DEVNULL, check=False).returncode
    if received:
        raise KeyboardInterrupt
    return code if 0 <= code <= 255 else 1


def check_tools():
    missing = [tool for tool in ("docker", "java", "ruby", os.environ.get("FLEET_TERRAFORM") or "terraform")
               if shutil.which(tool) is None]
    if missing:
        raise ProvisionError("这台机器上没有 " + "、".join(missing), 3)


def remembered(middleware):
    """上一次记下的服务器参数，第一次装时是空的。读不了（没有权限）照常抛出去，不当成第一次。"""
    try:
        os.stat(middleware / ".env")
    except (FileNotFoundError, NotADirectoryError):
        return {}
    return server_settings(middleware)


def reach_public_host(name, bound):
    """跑这个脚本的地方要连得到公开域名：Terraform 按它连 Keycloak。安装镜像用 FLEET_HOSTS_FILE 指明容器自己的 hosts 文件，直接写进去，
    写在最前面，盖过 DNS 与从服务器带来的那几行；从仓库检出跑的不改这台机器的，解析不到就停下。"""
    hosts = os.environ.get("FLEET_HOSTS_FILE")
    if hosts:
        address = "127.0.0.1" if bound in (None, "", "0.0.0.0") else bound  # 端口只开在一个地址上时，回环地址连不上
        text = Path(hosts).read_text(encoding="utf-8")
        Path(hosts).write_text(f"{address} {name}\n{text}", encoding="utf-8")
        return
    try:
        socket.getaddrinfo(name, None)
    except OSError:
        raise ProvisionError(f"这台机器解析不到公开域名 {name}。DNS 还没配好的，先在 /etc/hosts 里把它指到这台机器自己的地址", 3) from None


def check_arguments(args):
    """动手之前就能看出来的参数问题都在这里拦住；返回工作目录的绝对路径。"""
    work = outside_git(args.work_dir).resolve()
    known = remembered(work / "middleware")
    missing = [flag for flag, value, key in (("--env", args.env, "MW_HOME_ENV"), ("--host-type", args.host_type, "MW_HOST_TYPE"),
                                             ("--advertise-host", args.advertise_host, "MW_ADVERTISE_HOST"))
               if value is None and not known.get(key)]
    if missing:
        raise ProvisionError("第一次装要给 " + "、".join(missing))
    args.env = known["MW_HOME_ENV"] if args.env is None else args.env
    derived_names(args.env)
    chosen_groups(args.profiles or "")
    public = args.public_host or known.get("MW_PUBLIC_HOST")
    if public:
        check_public_host({**known, "MW_PUBLIC_HOST": public})
        reach_public_host(public, known.get("MW_BIND_ADDRESS"))
    cluster = {"--kubernetes-host": args.kubernetes_host, "--kubernetes-ca-file": args.kubernetes_ca_file,
               "--token-reviewer-jwt-file": args.token_reviewer_jwt_file, "--kubernetes-namespace": args.kubernetes_namespace}
    missing = [name for name, value in cluster.items() if not value]
    if args.kubernetes_auth and missing:
        raise ProvisionError("--kubernetes-auth 还要给 " + "、".join(missing))
    if not args.kubernetes_auth and len(missing) < len(cluster):
        raise ProvisionError("、".join(name for name in cluster if name not in missing) + " 要和 --kubernetes-auth 一起给")
    kubernetes_choice(args.kubernetes_auth, work / "tf" / "openbao")
    if args.images is None and (work / REQUEST).exists():
        args.images = (work / REQUEST).read_text(encoding="utf-8").strip()
    starting = args.images or args.upgrade or (work / "images.env").exists()
    if starting and args.kubernetes_auth:
        raise ProvisionError("--images 是在这台机器上起 9 个服务，--kubernetes-auth 是它们装在集群里，只能用一样")
    if starting and os.geteuid() != 0:
        raise ProvisionError("起 9 个服务要用 root 跑：它们的凭据归容器里的用户。不用 root 的，不给 --images，只装到中间件与配置")
    if args.admin:
        check_username(args.admin)
        if not starting:
            raise ProvisionError("--admin 要和 --images 一起给：管理员要等 9 个服务起来以后才建得了")
    if args.images and args.images != "latest":
        args.images = str(Path(args.images).resolve())  # 子命令的工作目录是仓库根，相对路径要先换成绝对的
        handed_over(Path(args.images), chosen_groups(known.get("MW_PROFILES", "") if args.profiles is None else args.profiles))
    for name in ("kubernetes_ca_file", "token_reviewer_jwt_file"):
        if getattr(args, name):
            setattr(args, name, getattr(args, name).resolve())
    return work


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--work-dir", required=True, type=Path, metavar="目录", help="工作目录，在 Git 仓库外")
    parser.add_argument("--set", action="append", default=[], metavar="键=值",
                        help="写进环境参数文件，可重复；真实密钥直接改文件，别放命令行")
    parser.add_argument("--images", metavar="latest|文件|目录",
                        help="连 9 个服务、RAG 引擎与管理后台一起起。latest 是镜像仓库里最新的，记进 images.env，以后重跑都照它；"
                             "也可以给自己的清单，或者 images save 存下来的目录")
    parser.add_argument("--upgrade", action="store_true", help="把 images.env 里记着的换成镜像仓库里最新的")
    parser.add_argument("--admin", metavar="登录名", help="建第一个管理员，临时口令写进 admin/<登录名>.txt")
    first = parser.add_argument_group("第一次装时定下，前三个必给；之后都可以省，给了又与记下的不同就拒绝")
    first.add_argument("--env", metavar="环境名", help="也是这台机器的主环境")
    first.add_argument("--host-type", choices=("linux", "nas"))
    first.add_argument("--advertise-host", metavar="主机",
                       help="服务与别的机器访问这台机器用的主机名或 IPv4 地址；容器里也要连得上")
    first.add_argument("--public-host", metavar="域名",
                       help="浏览器打开登录页、管理后台与对象存储用的域名，不能是 IP；不给就和 --advertise-host 相同")
    first.add_argument("--profiles", metavar="分组", help="启用的可选分组，写法同 bootstrap.py init")
    cluster = parser.add_argument_group("Kubernetes 认证（原样交给 ops/openbao/apply_env.py；开过之后每次都要写明是接着开还是关掉）")
    cluster.add_argument("--kubernetes-auth", action=argparse.BooleanOptionalAction)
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
        if not any(work.iterdir()):
            work.chmod(0o700)  # 挂进安装镜像的目录不存在时，Docker 会先建好它，权限是 0755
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
    except KeyboardInterrupt:
        print(f"{title or '还没有开始'}：中断，停在这一步。接着装就只带 --work-dir 重跑", file=sys.stderr)
        return 130
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        print(f"fresh_environment.py：{title + '：' if title else ''}{error}", file=sys.stderr)
        return getattr(error, "code", 2)
    except (OSError, shutil.Error) as error:
        print(f"fresh_environment.py：{title + '：' if title else ''}读写文件没有成功："
              f"{getattr(error, 'filename', None) or type(error).__name__}", file=sys.stderr)
        return 2
    print(f"{args.env} 已就绪：环境参数文件 {environment.env_file}，服务的环境变量 {work / 'service-env'}", flush=True)
    print(f"换地址、加分组、升级时要调整什么：{environment.middleware / 'README.adjust.md'}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
