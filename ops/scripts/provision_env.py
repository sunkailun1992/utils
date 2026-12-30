#!/usr/bin/env python3
"""置备一个环境，面向任意一套中间件，包括不归 ops/compose/middleware 管的：

    names          这个环境里各类资源的名字
    init-env-file  生成或补全环境参数文件
    nacos          建命名空间、应用账号、角色与授权；可重复执行
    postgres       建库建角色的 SQL，写到标准输出交给 psql；可重复执行
    rocketmq       主题、消费组、账号与授权的 mqadmin 命令行，写到标准输出
    service-env    按服务裁出进程的环境变量，给 Compose 或 Kubernetes

逻辑在 ops/compose/middleware/fleet_provision.py，与 bootstrap.py 共用。除 postgres、rocketmq 的标准输出外，不打印任何值。
退出码：0 成功；1 执行中失败；2 参数或参数文件有问题；3 前置检查不过（与 Nacos 主机的时钟差太大）。
"""
import argparse
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "compose" / "middleware"))
from fleet_provision import (GROUP_FILES, RUNTIME_KEYS, ProvisionError, build_environment, compose_service_files,
                             derived_names, environment_text, excluded_autoconfigurations, k8s_service_files,
                             manual_values, masker,
                             parse_environment, parse_settings, postgres_sql, provision_nacos, read_environment,
                             report_lines, rocketmq_commands, shared_values, write_private)

# 两种部署形态各有一种首次取证方式，不能混搭：容器里没有 ServiceAccount 令牌，集群里没有登记好的 AppRole 目录。
BOOTSTRAP = {"compose": "approle", "k8s": "kubernetes"}


def outside_git(path):
    """写出的文件含私有值，不放进任何 Git 检出。"""
    resolved = Path(path).resolve()
    if any((parent / ".git").exists() for parent in (resolved, *resolved.parents)):
        raise ProvisionError(f"{path} 在 Git 仓库里；写出的文件含私有值，要放在仓库外")
    return Path(path)


def command_names(args):
    names = derived_names(args.env)
    if args.json:
        print(json.dumps(names, ensure_ascii=False, indent=2))
        return 0
    for key, value in names.items():
        print(f"{key}：{'、'.join(value) if isinstance(value, list) else value}")
    return 0


def command_init_env_file(args):
    path = outside_git(args.out)
    existing, text = {}, None
    if path.exists() or path.is_symlink():
        existing, text = read_environment(path, args.env), path.read_text(encoding="utf-8")
    settings = parse_settings(args.set)
    number = settings.get("GITHUB_REDIS_DATABASE") or existing.get("GITHUB_REDIS_DATABASE")
    if args.share_infra_from:
        source = read_environment(args.share_infra_from)
        # 抄不出来的（例如对方的签发地址不是约定写法）保留文件里已经填好的。
        derived = {key: value or existing.get(key, "") for key, value in shared_values(args.env, source).items()}
        if not number or number == source.get("GITHUB_REDIS_DATABASE"):
            raise ProvisionError("两个环境共用一个 Redis，要给不同的逻辑库号：--set GITHUB_REDIS_DATABASE=<号>")
    else:
        derived = manual_values(args.env, existing)
    # 库号一定写出来：留成空值时渲染照样成功，发布出去的就是空库号。
    settings["GITHUB_REDIS_DATABASE"] = number or "0"
    values, report = build_environment(args.env, existing, derived, settings)
    changed = write_private(path, environment_text(args.env, values, text))
    print("\n".join(report_lines(path, text is None, changed, report)))
    if not number:
        print("  没有给 GITHUB_REDIS_DATABASE，写成了 0；这个 Redis 还有别的环境或程序在用时，改成没人用的号")
    return 0


def command_nacos(args):
    values = read_environment(args.env_file, args.env)
    mask = masker(values)
    changes = provision_nacos(args.env, values, dry_run=args.dry_run, say=lambda text: print(mask(text), flush=True))
    print(f"{args.env}：{'会改动' if args.dry_run else '改动了'} {changes} 处")
    return 0


def private_output(text):
    """SQL 与 mqadmin 命令行里有口令，只交给管道或文件，不打到终端上。"""
    if sys.stdout.isatty():
        raise ProvisionError("输出含口令，不打到终端上：用管道交给要执行它的命令，或重定向到权限 0600 的文件")
    sys.stdout.write(text)
    return 0


def command_postgres(args):
    return private_output(postgres_sql(args.env, read_environment(args.env_file, args.env)))


def command_rocketmq(args):
    return private_output(rocketmq_commands(args.env, read_environment(args.env_file, args.env)))


def command_service_env(args):
    if args.bootstrap not in (None, BOOTSTRAP[args.format]):
        raise ProvisionError(f"--format {args.format} 只能配 --bootstrap {BOOTSTRAP[args.format]}")
    out = outside_git(args.out)
    values = read_environment(args.env_file, args.env)
    bundle = args.trust_bundle.read_text(encoding="utf-8")
    extra_ca = args.extra_ca.read_text(encoding="utf-8") if args.extra_ca else None
    build = compose_service_files if args.format == "compose" else k8s_service_files
    files = build(args.env, values, bundle, extra_ca)
    out.mkdir(parents=True, exist_ok=True, mode=0o700)
    changed = [name for name, text in files.items() if write_private(out / name, text)]
    for group, names in GROUP_FILES.items() if args.format == "compose" else ():
        for stale in [out / name for name in names if name not in files and (out / name).exists()]:
            # 留着它，带着叠加文件的服务会照旧去连没在跑的组件。
            stale.unlink()
            print(f"没开分组 {group}，删掉了上次留下的 {stale.name}")
    print(f"{out}：{'写了 ' + '、'.join(changed) if changed else '没有变化'}")
    empty = [key for keys in RUNTIME_KEYS.values() for key in keys if not values.get(key)]
    if empty:
        print("环境参数文件里还空着，服务拿到的也是空值：" + "、".join(empty))
    if values.get("GITHUB_FLEET_HTTP_ANONYMOUS_PROBES") != "true":
        print("注意：GITHUB_FLEET_HTTP_ANONYMOUS_PROBES 不是 true，容器的健康检查与探针会一直是 403；改好后重新渲染、发布 FLEET_SECURITY 分组")
    if excluded_autoconfigurations(values):
        print("注意：没有给全 mybatis-mate 的授权（GITHUB_MYBATIS_GRANT、GITHUB_MYBATIS_LICENSE），服务会排除它的自动配置，"
              "增强能力不可用；补上以后重新渲染发布 DEFAULT_GROUP、重新生成这些文件并重启服务")
    return 0


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True, metavar="命令")
    environment = argparse.ArgumentParser(add_help=False)
    environment.add_argument("--env", required=True, metavar="环境名")
    filled = argparse.ArgumentParser(add_help=False, parents=[environment])
    filled.add_argument("--env-file", required=True, type=Path, metavar="文件", help="这个环境的参数文件（GITHUB_* 键，0600）")

    names = commands.add_parser("names", parents=[environment], help="这个环境里各类资源的名字")
    names.add_argument("--json", action="store_true")
    names.set_defaults(run=command_names)

    init = commands.add_parser("init-env-file", parents=[environment], help="生成或补全环境参数文件；已有的私有值不动",
                               description="生成或补全环境参数文件。文件里已有的私有值一律沿用，没有的才随机生成。"
                                           "应用账号的口令已经定好时（例如要与服务引导配置里的缺省值一致），"
                                           "第一次就用 --set GITHUB_NACOS_PASSWORD=<那个口令> 给出来。")
    init.add_argument("--out", required=True, type=Path, metavar="文件", help="写到哪里，要在 Git 仓库外")
    init.add_argument("--share-infra-from", type=Path, metavar="文件",
                      help="共用另一个环境的中间件：主机、端口与管理员账号从它的参数文件抄；不给就由你在文件里填")
    init.add_argument("--set", action="append", metavar="键=值", help="可重复；真实密钥直接写进文件，别放命令行")
    init.set_defaults(run=command_init_env_file)

    nacos = commands.add_parser("nacos", parents=[filled], help="建命名空间、应用账号、角色与授权")
    nacos.add_argument("--dry-run", action="store_true", help="只看会改什么")
    nacos.set_defaults(run=command_nacos)

    commands.add_parser("postgres", parents=[filled], help="建库建角色的 SQL，交给 psql").set_defaults(run=command_postgres)
    commands.add_parser("rocketmq", parents=[filled], help="mqadmin 命令行").set_defaults(run=command_rocketmq)

    service = commands.add_parser("service-env", parents=[filled], help="按服务裁出进程的环境变量")
    service.add_argument("--format", required=True, choices=sorted(BOOTSTRAP), help="compose 或 k8s")
    service.add_argument("--out", required=True, type=Path, metavar="目录", help="写到哪里，要在 Git 仓库外")
    service.add_argument("--trust-bundle", required=True, type=Path, metavar="文件",
                         help="服务身份的信任包，只有一张根证书（数据根目录的 public/trust-bundle.pem）")
    service.add_argument("--extra-ca", type=Path, metavar="文件",
                         help="JVM 要额外信任的 CA（数据根目录的 public/bootstrap-ca.pem，签了 Keycloak 的证书）")
    service.add_argument("--bootstrap", choices=sorted(BOOTSTRAP.values()), help="首次取证方式；缺省随 --format")
    service.set_defaults(run=command_service_env)
    return parser


def main(arguments=None):
    args = build_parser().parse_args(arguments)
    try:
        return args.run(args)
    except ProvisionError as error:
        print(f"provision_env.py：{error}", file=sys.stderr)
        return error.code
    except (OSError, UnicodeDecodeError) as error:
        print(f"provision_env.py：读写文件没有成功：{getattr(error, 'filename', None) or type(error).__name__}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
