#!/usr/bin/env python3
"""把 terraform/ 里的 OpenBao 配置应用到这台机器的主环境：签发角色、策略、证书认证、AppRole、维护者登录，按需加 Kubernetes 认证。

连接信息取自中间件部署目录的 .env 与它导出的信任包，管理令牌取自初始化产出 openbao/operator/root-token；产出已经挪走时，
用环境变量 BAO_TOKEN 给一个管理员令牌。Kubernetes 认证开过之后，每次都要带同样的参数，要关掉就写 --no-kubernetes-auth；
都没写会停下，不会悄悄关掉。
可重复执行；退出码：0 成功或没有变更，1 terraform 失败，2 参数或参数文件有问题，3 --plan-only 时有变更。
"""
import argparse
import os
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from terraform_env import (environment_settings, kubernetes_choice, public_file, required, run_terraform, server_settings,
                           service_url, terraform_command, terraform_environment)

MODULE = Path(__file__).resolve().parent / "terraform"
OIDC_CLIENT_SECRET = "GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET"


def management_token(server):
    path = Path(required(server, "MW_DATA_ROOT")) / "openbao/operator/root-token"
    try:
        if path.is_file():
            return path.read_text(encoding="utf-8").strip()
    except PermissionError:
        pass
    if os.environ.get("BAO_TOKEN"):
        return os.environ["BAO_TOKEN"]
    raise ValueError(f"读不到 {path}：用部署中间件的那个用户跑；初始化产出已经挪走时，用环境变量 BAO_TOKEN 给一个管理员令牌")


def maintainer_login(server, values):
    """维护者经 Keycloak 登录 OpenBao。参数文件里没有这个客户端的密钥就不开，之后补上再跑一次即可。"""
    if not values.get(OIDC_CLIENT_SECRET):
        print(f"OpenBao：参数文件里没有 {OIDC_CLIENT_SECRET}，这次不开维护者登录", flush=True)
        return {"enable_oidc_admin": False}
    return {
        "enable_oidc_admin": True,
        "admin_ui_url": service_url(server, "MW_OPENBAO_PORT", "8200"),
        "keycloak_issuer": required(values, "GITHUB_KEYCLOAK_ISSUER_URI"),
        "keycloak_ca_pem_file": str(public_file(server, "bootstrap-ca.pem")),
        "oidc_client_secret": values[OIDC_CLIENT_SECRET],
    }


def kubernetes_login(args):
    """集群里的服务用投射令牌首次取证。OpenBao 在集群外，三样都要给：API 地址、API 的 CA、能调 TokenReview 的令牌。"""
    options = {"--kubernetes-host": args.kubernetes_host, "--kubernetes-ca-file": args.kubernetes_ca_file,
               "--token-reviewer-jwt-file": args.token_reviewer_jwt_file, "--kubernetes-namespace": args.kubernetes_namespace}
    if not kubernetes_choice(args.kubernetes_auth, args.state_dir):
        given = [name for name, value in options.items() if value]
        if given:
            raise ValueError("、".join(given) + " 要和 --kubernetes-auth 一起给")
        return {}
    missing = [name for name, value in options.items() if not value]
    if missing:
        raise ValueError("--kubernetes-auth 还要给 " + "、".join(missing))
    if not args.kubernetes_host.startswith("https://"):
        raise ValueError("--kubernetes-host 要写成 https://主机:端口，OpenBao 容器要连得上")
    if not args.kubernetes_ca_file.is_file():
        raise ValueError(f"没有 {args.kubernetes_ca_file}")
    token = args.token_reviewer_jwt_file.read_text(encoding="utf-8").strip()
    if not token:
        raise ValueError(f"{args.token_reviewer_jwt_file} 是空的")
    return {
        "enable_kubernetes_auth": True,
        "kubernetes_host": args.kubernetes_host,
        "kubernetes_ca_pem_file": str(args.kubernetes_ca_file.resolve()),
        "kubernetes_token_reviewer_jwt": token,
        "kubernetes_namespace": args.kubernetes_namespace,
    }


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名", help="环境名，也是信任域；必须是这台机器的主环境")
    parser.add_argument("--env-file", required=True, type=Path, help="这个环境的参数文件（GITHUB_* 键，0600）")
    parser.add_argument("--middleware-dir", required=True, type=Path, help="中间件部署目录，里面有 .env")
    parser.add_argument("--state-dir", required=True, type=Path, help="Terraform 状态目录，在仓库外，要保留")
    parser.add_argument("--plan-only", action="store_true", help="只看有没有变更，有就以 3 退出")
    cluster = parser.add_argument_group("Kubernetes 认证")
    cluster.add_argument("--kubernetes-auth", action=argparse.BooleanOptionalAction,
                         help="开启，下面四项都要给；--no-kubernetes-auth 是关掉。已经开着时必须写明其中一个")
    cluster.add_argument("--kubernetes-host", metavar="URL", help="集群 API 地址，从 OpenBao 容器连得上，且在 API 证书的名字里")
    cluster.add_argument("--kubernetes-ca-file", type=Path, metavar="文件", help="集群 API 的 CA（PEM）")
    cluster.add_argument("--token-reviewer-jwt-file", type=Path, metavar="文件",
                         help="绑了 system:auth-delegator 的 ServiceAccount 的长期令牌")
    cluster.add_argument("--kubernetes-namespace", metavar="命名空间", help="服务所在的命名空间")
    args = parser.parse_args(arguments)
    try:
        server = server_settings(args.middleware_dir)
        values = environment_settings(args.env_file, args.env)
        if required(server, "MW_HOME_ENV") != args.env:
            raise ValueError("这台机器的 OpenBao 只签主环境的身份，--env 要等于 .env 里的 MW_HOME_ENV")
        trust_bundle = str(public_file(server, "trust-bundle.pem"))
        variables = {"trust_domain": args.env, "root_ca_pem_file": trust_bundle,
                     **maintainer_login(server, values), **kubernetes_login(args)}
        credentials = {
            "VAULT_ADDR": service_url(server, "MW_OPENBAO_PORT", "8200"),
            "VAULT_CACERT": trust_bundle,
            # 监听证书里没有这台机器的地址，按服务器名核对
            "VAULT_TLS_SERVER_NAME": f"openbao.{args.env}.internal",
            "VAULT_TOKEN": management_token(server),
        }
        command = terraform_command()
    except (ValueError, OSError) as error:
        parser.error(str(error))
    environment = terraform_environment(args.state_dir, variables, credentials, required(server, "MW_ADVERTISE_HOST"))
    return run_terraform(f"OpenBao {args.env}", MODULE, args.state_dir, command, environment, args.plan_only)


if __name__ == "__main__":
    raise SystemExit(main())
