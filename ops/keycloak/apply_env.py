#!/usr/bin/env python3
"""把 terraform/ 里的 Keycloak 域配置应用到一个环境：域名就是环境名。

连接信息取自中间件部署目录的 .env 与它导出的引导 CA，回调地址与客户端密钥取自这个环境的参数文件（bootstrap.py env-file 生成）。
用 Keycloak 首次启动时建的引导管理客户端登录，不管 master 域（那是开发环境现网的做法，见 terraform/README.md）。
可重复执行；退出码：0 成功或没有变更，1 terraform 失败，2 参数或参数文件有问题，3 --plan-only 时有变更。
"""
import argparse
from pathlib import Path
import socket
import ssl
import sys
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from check_support import CheckFailed, NotYet, patiently
from terraform_env import (environment_settings, public_file, public_host, required, run_terraform, server_settings, service_url,
                           terraform_command, terraform_environment)

MODULE = Path(__file__).resolve().parent / "terraform"
# 与 compose.yaml 里 keycloak 的 KC_BOOTSTRAP_ADMIN_CLIENT_ID 一致。
ADMIN_CLIENT_ID = "fleet-bootstrap"
# Terraform 里的客户端名 -> 参数文件的键。服务要用的四个必须有；后两个没有时由 Keycloak 自己生成。
CLIENT_SECRETS = {
    "gateway": "GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET",
    "ai": "GITHUB_KEYCLOAK_AI_CLIENT_SECRET",
    "rag": "GITHUB_KEYCLOAK_RAG_CLIENT_SECRET",
    "user_admin": "GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET",
}
OPTIONAL_CLIENT_SECRETS = {
    "prometheus": "GITHUB_KEYCLOAK_PROMETHEUS_CLIENT_SECRET",
    "openbao": "GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET",
}
# 登录从哪里发起：网关自己，和把 /oauth2、/login 转发给网关的管理台（逗号分隔）。
LOGIN_ORIGIN_KEYS = ("GITHUB_GATEWAY_PUBLIC_URL", "GITHUB_ADMIN_WEB_ORIGINS")
# 两个键都还空着时用它：授权码客户端至少要登记一个回调，回环地址只有服务所在那台机器上的浏览器用得上。
LOOPBACK_ORIGIN = "http://localhost:7100"
# Keycloak 每分钟看一次证书文件（compose.yaml 的 KC_HTTPS_CERTIFICATES_RELOAD_PERIOD），留一倍。
CERTIFICATE_SECONDS = 120


def web_origin(value, key):
    """浏览器看到的来源：协议、主机、端口，不带路径。"""
    parts = urlsplit(value.strip())
    if parts.scheme not in ("http", "https") or not parts.netloc or "@" in parts.netloc \
            or parts.path not in ("", "/") or parts.query or parts.fragment:
        raise ValueError(f"{key} 要写成 http(s)://主机:端口")
    return f"{parts.scheme}://{parts.netloc}"


def login_origins(values):
    origins = [web_origin(item, key) for key in LOGIN_ORIGIN_KEYS for item in values.get(key, "").split(",") if item.strip()]
    if not origins:
        print(f"Keycloak：{'、'.join(LOGIN_ORIGIN_KEYS)} 还空着，登录回调先登记 {LOOPBACK_ORIGIN}；填好后再跑一次", flush=True)
        origins = [LOOPBACK_ORIGIN]
    return list(dict.fromkeys(origins))


def terraform_variables(name, server, values):
    public = public_host(server)
    keycloak = service_url(server, "MW_KEYCLOAK_PORT", "8443", public)
    if required(values, "GITHUB_KEYCLOAK_ISSUER_URI") != f"{keycloak}/realms/{name}":
        raise ValueError("环境参数文件的 GITHUB_KEYCLOAK_ISSUER_URI 与服务器参数文件对不上：先用 bootstrap.py env-file 刷新")
    origins = login_origins(values)
    secrets = {client: required(values, key) for client, key in CLIENT_SECRETS.items()}
    secrets.update({client: values[key] for client, key in OPTIONAL_CLIENT_SECRETS.items() if values.get(key)})
    return {
        "keycloak_url": keycloak,
        "openbao_url": service_url(server, "MW_OPENBAO_PORT", "8200"),
        "root_ca_file": str(public_file(server, "bootstrap-ca.pem")),
        "admin_client_id": ADMIN_CLIENT_ID,
        "admin_client_secret": required(server, "MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET"),
        "manage_master": False,
        "realm": name,
        "gateway_redirect_uris": [f"{origin}/login/oauth2/code/keycloak" for origin in origins],
        "gateway_post_logout_redirect_uris": [f"{origin}/" for origin in origins],
        "client_secrets": secrets,
    }


def wait_for_certificate(url, authority):
    """等 Keycloak 给出 authority 信得过的证书。换证书时这份 CA 当场就换，它却要过一会儿才重读自己的那张，Terraform 这时去连，一连就失败。

    连不上的、等到头还不行的都往下走，由 Terraform 去报。"""
    address = urlsplit(url)

    def trusted():
        try:
            context = ssl.create_default_context(cafile=authority)
            with socket.create_connection((address.hostname, address.port), 10) as connection, \
                    context.wrap_socket(connection, server_hostname=address.hostname):
                pass
        except ssl.SSLCertVerificationError as error:
            raise NotYet(error.verify_message) from None
        except OSError:
            pass

    try:
        patiently(trusted, CERTIFICATE_SECONDS)
    except CheckFailed as error:
        print(f"Keycloak：它的证书 public/bootstrap-ca.pem 信不过（{error}），下面多半连不上", flush=True)


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名", help="环境名，也是 Keycloak 域名")
    parser.add_argument("--env-file", required=True, type=Path, help="这个环境的参数文件（GITHUB_* 键，0600）")
    parser.add_argument("--middleware-dir", required=True, type=Path, help="中间件部署目录，里面有 .env")
    parser.add_argument("--state-dir", required=True, type=Path, help="Terraform 状态目录，在仓库外；状态含客户端密钥，要保留")
    parser.add_argument("--plan-only", action="store_true", help="只看有没有变更，有就以 3 退出")
    args = parser.parse_args(arguments)
    try:
        server = server_settings(args.middleware_dir)
        values = environment_settings(args.env_file, args.env)
        variables = terraform_variables(args.env, server, values)
        command = terraform_command()
    except (ValueError, OSError) as error:
        parser.error(str(error))
    wait_for_certificate(variables["keycloak_url"], variables["root_ca_file"])
    environment = terraform_environment(args.state_dir, variables, {}, public_host(server))
    return run_terraform(f"Keycloak {args.env}", MODULE, args.state_dir, command, environment, args.plan_only)


if __name__ == "__main__":
    raise SystemExit(main())
