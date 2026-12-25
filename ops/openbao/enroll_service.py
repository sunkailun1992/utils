#!/usr/bin/env python3
"""给服务登记 AppRole 凭据，写成 fleet-identity 认的身份目录，供服务首次取证。

    <身份根目录>/<信任域>/bundle.pem                 信任包（只有一张根），0644
    <身份根目录>/<信任域>/<服务>/approle.json        role_id 与 secret_id，0600；两层目录都是 0700

对每个服务：取 role_id，新生成一份 secret_id，用它登录核对一次，写好文件，再作废这个角色其余的 secret_id，始终只有一份有效凭据。
重复执行等于换一次凭据；已签出的证书不受影响。角色由 terraform/ 建，先跑 apply_env.py。
输出只有服务名、状态与信任包指纹（各服务的 FLEET_SECURITY_IDENTITY_BUNDLE_SHA256）。退出码：0 成功，1 OpenBao 一侧失败，2 参数有问题。
"""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import sys
import tempfile
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from fleet_environment import environment_names

_CERTIFICATE = re.compile(r"-----BEGIN CERTIFICATE-----.+?-----END CERTIFICATE-----", re.S)
# 与环境名同一套字符：它是目录名、AppRole 角色名，也是 SPIFFE ID 的路径。
_SERVICE = re.compile(r"[a-z](?:[a-z0-9-]*[a-z0-9])?")


class OpenBaoError(Exception):
    """OpenBao 拒绝了请求，或返回的内容不对。"""


class OpenBao:
    """只用到的几个接口。按给的地址连，按 TLS 服务器名 openbao.<信任域>.internal 核对证书：证书里没有机器的地址。"""

    def __init__(self, address, trust_domain, ca_file, token):
        parts = urlsplit(address)
        if parts.scheme != "https" or not parts.hostname or parts.path not in ("", "/") or parts.query:
            raise ValueError("--addr 要写成 https://主机:端口")
        self._host, self._port = parts.hostname, parts.port or 8200
        self._server_name = f"openbao.{trust_domain}.internal"
        self._context = ssl.create_default_context(cafile=str(ca_file))
        self._token = token

    def call(self, method, path, body=None, token=None, missing_ok=False):
        """返回响应 JSON；204 返回空字典，missing_ok 时 404 也返回空字典。token 不给就用管理员令牌，给空串就不带。"""
        connection = _NamedConnection(self._host, self._port, self._server_name, self._context)
        try:
            payload = None if body is None else json.dumps(body)
            headers = {} if token == "" else {"X-Vault-Token": token or self._token}
            connection.request(method, f"/v1/{path}", payload, headers)
            response = connection.getresponse()
            content = response.read()
        except (OSError, http.client.HTTPException) as error:
            raise OpenBaoError(f"连不上 OpenBao：{error}") from None
        finally:
            connection.close()
        if response.status == 404 and missing_ok:
            return {}
        if response.status not in (200, 204):
            raise OpenBaoError(f"{method} {path} 返回 {response.status}")
        return json.loads(content) if content else {}


class _NamedConnection(http.client.HTTPSConnection):
    def __init__(self, host, port, server_name, context):
        super().__init__(host, port, timeout=30, context=context)
        self._server_name = server_name

    def connect(self):
        http.client.HTTPConnection.connect(self)
        self.sock = self._context.wrap_socket(self.sock, server_hostname=self._server_name)


def enroll(openbao, service):
    """给服务新生成一份 secret_id 并登录核对，返回凭据与它的访问标识。这时旧凭据都还有效，写好文件之后才作废。"""
    role = f"auth/approle/role/{service}"
    found = openbao.call("GET", f"{role}/role-id", missing_ok=True)
    if not found:
        raise OpenBaoError(f"OpenBao 里没有 AppRole 角色 {service}：先跑 ops/openbao/apply_env.py")
    created = openbao.call("POST", f"{role}/secret-id", {})["data"]
    credentials = {"role_id": found["data"]["role_id"], "secret_id": created["secret_id"]}
    login = openbao.call("POST", "auth/approle/login", credentials, token="")["auth"]
    try:
        if f"{service}-sign" not in login["policies"]:
            raise OpenBaoError(f"新凭据登录后没有策略 {service}-sign")
    finally:
        openbao.call("POST", "auth/token/revoke-self", {}, token=login["client_token"])
    return credentials, created["secret_id_accessor"]


def revoke_others(openbao, service, keep):
    """作废这个角色除 keep 之外的全部 secret_id，返回作废了几份。"""
    role = f"auth/approle/role/{service}"
    listed = openbao.call("LIST", f"{role}/secret-id", missing_ok=True)
    others = [accessor for accessor in listed.get("data", {}).get("keys", []) if accessor != keep]
    for accessor in others:
        openbao.call("POST", f"{role}/secret-id-accessor/destroy", {"secret_id_accessor": accessor})
    return len(others)


def make_directory(path, mode, owner):
    path.mkdir(exist_ok=True)
    path.chmod(mode)
    if owner:
        os.chown(path, *owner)


def write_file(path, text, mode, owner):
    """先写同目录的临时文件再改名：正在读它的服务不会读到半份。"""
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with open(descriptor, "w", encoding="utf-8") as file:
            file.write(text)
            os.fchmod(file.fileno(), mode)
            if owner:
                os.fchown(file.fileno(), *owner)
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary)
        raise


def single_certificate(path):
    """信任包必须恰好一张证书：fleet-identity 只认一张根，多一张就拒绝启动。"""
    found = _CERTIFICATE.findall(Path(path).read_text(encoding="utf-8"))
    if len(found) != 1:
        raise ValueError(f"{path} 里要恰好一张根证书，现在有 {len(found)} 张")
    return found[0] + "\n"


def management_token(path):
    """--token-file 的内容：纯令牌，或 bao operator init 的 JSON 产出。"""
    if not path.is_file() or path.stat().st_mode & 0o077:
        raise ValueError(f"{path} 要是权限 0600 的普通文件")
    text = path.read_text(encoding="utf-8").strip()
    if text.startswith("{"):
        text = json.loads(text).get("root_token", "")
    if not text:
        raise ValueError(f"{path} 里没有令牌")
    return text


def owner_ids(value):
    match = re.fullmatch(r"(\d+):(\d+)", value)
    if not match:
        raise argparse.ArgumentTypeError("要写成 UID:GID，例如 10001:10001")
    return int(match.group(1)), int(match.group(2))


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--trust-domain", required=True, metavar="环境名", help="信任域，就是环境名")
    parser.add_argument("--service", required=True, action="extend", nargs="+", metavar="服务名", help="一个或多个，可重复给")
    parser.add_argument("--identity-root", required=True, type=Path, metavar="目录", help="身份根目录，挂到容器的 /identity")
    parser.add_argument("--addr", required=True, metavar="URL", help="OpenBao 的 https 基址")
    parser.add_argument("--ca-file", required=True, type=Path, metavar="文件", help="信任包 public/trust-bundle.pem")
    parser.add_argument("--token-file", required=True, type=Path, metavar="文件", help="管理员令牌，或 bao operator init 的 JSON 产出")
    parser.add_argument("--owner", type=owner_ids, metavar="UID:GID", help="目录与文件的属主，写成服务容器的用户；不是自己时要用 root 跑")
    args = parser.parse_args(arguments)
    try:
        environment_names(args.trust_domain)
        services = list(dict.fromkeys(args.service))
        for service in services:
            if not _SERVICE.fullmatch(service):
                raise ValueError(f"服务名 {service} 不合规")
        bundle = single_certificate(args.ca_file)
        openbao = OpenBao(args.addr, args.trust_domain, args.ca_file, management_token(args.token_file))
        # 根目录里没有秘密，要让容器用户走得进去；里面两层各自 0700
        if not args.identity_root.is_dir():
            args.identity_root.mkdir(parents=True)
            args.identity_root.chmod(0o755)
        domain = args.identity_root / args.trust_domain
        make_directory(domain, 0o700, args.owner)
    except (ValueError, OSError) as error:
        parser.error(str(error))
    try:
        for service in services:
            credentials, accessor = enroll(openbao, service)
            make_directory(domain / service, 0o700, args.owner)
            write_file(domain / service / "approle.json", json.dumps(credentials) + "\n", 0o600, args.owner)
            revoked = revoke_others(openbao, service, accessor)
            print(f"{service}：登录核对通过，凭据已写入，作废旧凭据 {revoked} 份", flush=True)
        write_file(domain / "bundle.pem", bundle, 0o644, args.owner)
    except (OpenBaoError, OSError) as error:
        print(f"登记停止：{error}", file=sys.stderr)
        return 1
    print("信任包指纹：" + hashlib.sha256(ssl.PEM_cert_to_DER_cert(bundle)).hexdigest(), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
