#!/usr/bin/env python3
"""登记 AppRole 凭据：服务的写成 fleet-identity 认的身份目录，OpenBao Agent 的写成它配置里的两个文件，供它们首次取证。

    <身份根目录>/<信任域>/bundle.pem                 信任包（只有一张根），0644
    <身份根目录>/<信任域>/<服务>/approle.json        role_id 与 secret_id，0600；两层目录都是 0700
    <代理根目录>/<名字>/{role_id,secret_id}          证书代理的，0600，目录 0700；目录在就说明两个文件都齐了

现有凭据还登录得上就留着，只校正属主与权限；没有、读不懂或 OpenBao 明确说无效才换，--rotate 是不管怎样都换。OpenBao 连不上
或出别的错就停下，不当成凭据坏了。换的时候：取 role_id，新生成一份 secret_id，用它登录核对一次，写好文件，再作废这个角色其余的，
始终只有一份有效凭据；已签出的证书不受影响。角色由 terraform/ 建，先跑 apply_env.py。
输出只有名字、状态与信任包指纹（各服务的 FLEET_SECURITY_IDENTITY_BUNDLE_SHA256）。退出码：0 成功，1 OpenBao 一侧失败，2 参数有问题。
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
_NAME = re.compile(r"[a-z](?:[a-z0-9-]*[a-z0-9])?")
_CREDENTIALS = ("role_id", "secret_id")


class OpenBaoError(Exception):
    """OpenBao 拒绝了请求，或返回的内容不对。status 是响应码，连不上时没有。"""

    def __init__(self, message, status=None):
        super().__init__(message)
        self.status = status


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
            raise OpenBaoError(f"{method} {path} 返回 {response.status}", response.status)
        return json.loads(content) if content else {}


class _NamedConnection(http.client.HTTPSConnection):
    def __init__(self, host, port, server_name, context):
        super().__init__(host, port, timeout=30, context=context)
        self._server_name = server_name

    def connect(self):
        http.client.HTTPConnection.connect(self)
        self.sock = self._context.wrap_socket(self.sock, server_hostname=self._server_name)


class Workload:
    """要登记的一个身份：凭据放在哪个目录、归谁、登录后该有哪个策略。子类定文件的样子。"""

    def __init__(self, name, root, owner):
        self.name, self.directory, self.owner = name, root / name, owner

    def read(self):
        """现有的凭据；没有、缺一半或内容不对都返回 None。读不到（没有权限）不算没有，照常抛出去。"""
        try:
            found = self.parse()
        except (FileNotFoundError, ValueError):
            return None
        complete = isinstance(found, dict) and all(found.get(key) and isinstance(found[key], str) for key in _CREDENTIALS)
        return {key: found[key] for key in _CREDENTIALS} if complete else None

    def write(self, credentials):
        """目录还没有时先在旁边写齐再改名；已经有就只换文件，正挂着这个目录的容器才看得到。"""
        directory = self.directory if self.directory.is_dir() else self.directory.with_name(f".{self.name}.part")
        make_directory(directory, 0o700, self.owner)
        for file, text in self.files(credentials).items():
            write_file(directory / file, text, 0o600, self.owner)
        if directory != self.directory:
            directory.rename(self.directory)
            persist(self.directory.parent)

    def settle(self, credentials):
        """内容不动，把属主与权限校正回来。"""
        make_directory(self.directory, 0o700, self.owner)
        for file in self.files(credentials):
            (self.directory / file).chmod(0o600)
            if self.owner:
                os.chown(self.directory / file, *self.owner)


class Service(Workload):
    """fleet-identity 读的那种：一个 JSON 文件。策略只许签自己的 CSR。"""

    @property
    def policy(self):
        return f"{self.name}-sign"

    def parse(self):
        return json.loads((self.directory / "approle.json").read_text(encoding="utf-8"))

    def files(self, credentials):
        return {"approle.json": json.dumps(credentials) + "\n"}


class Agent(Workload):
    """OpenBao Agent 读的那种：两个单值文件。策略许它为自己签发，私钥由 OpenBao 生成。"""

    @property
    def policy(self):
        return f"{self.name}-issue"

    def parse(self):
        return {key: (self.directory / key).read_text(encoding="utf-8").strip() for key in _CREDENTIALS}

    def files(self, credentials):
        return credentials


def policies_of(openbao, credentials):
    """用凭据登录一次，返回拿到的策略；登录令牌用完就吊销。"""
    login = openbao.call("POST", "auth/approle/login", credentials, token="")["auth"]
    openbao.call("POST", "auth/token/revoke-self", {}, token=login["client_token"])
    return login["policies"]


def still_accepted(openbao, workload, credentials):
    """400 是 OpenBao 明确说凭据无效；封着、限流、内部出错都说明不了，抛出去停下。"""
    try:
        return workload.policy in policies_of(openbao, credentials)
    except OpenBaoError as error:
        if error.status == 400:
            return False
        raise


def issue(openbao, workload):
    """新生成一份 secret_id 并登录核对。这时旧凭据都还有效，写好文件之后才作废。"""
    role = f"auth/approle/role/{workload.name}"
    found = openbao.call("GET", f"{role}/role-id", missing_ok=True)
    if not found:
        raise OpenBaoError(f"OpenBao 里没有 AppRole 角色 {workload.name}：先跑 ops/openbao/apply_env.py")
    credentials = {"role_id": found["data"]["role_id"],
                   "secret_id": openbao.call("POST", f"{role}/secret-id", {})["data"]["secret_id"]}
    if workload.policy not in policies_of(openbao, credentials):
        raise OpenBaoError(f"新凭据登录后没有策略 {workload.policy}")
    return credentials


def revoke_others(openbao, workload, credentials):
    """作废这个角色除这一份之外的全部 secret_id，返回作废了几份。"""
    role = f"auth/approle/role/{workload.name}"
    keep = openbao.call("POST", f"{role}/secret-id/lookup", {"secret_id": credentials["secret_id"]})["data"]["secret_id_accessor"]
    others = [accessor for accessor in openbao.call("LIST", f"{role}/secret-id")["data"]["keys"] if accessor != keep]
    for accessor in others:
        openbao.call("POST", f"{role}/secret-id-accessor/destroy", {"secret_id_accessor": accessor})
    return len(others)


def enroll(openbao, workload, rotate):
    """登记一个身份，返回给操作者看的那句话。"""
    current = None if rotate else workload.read()
    if current and still_accepted(openbao, workload, current):
        workload.settle(current)
        revoked = revoke_others(openbao, workload, current)
        return "现有凭据仍可用，没有更换" + (f"，作废多余凭据 {revoked} 份" if revoked else "")
    created = issue(openbao, workload)
    workload.write(created)
    return f"登录核对通过，凭据已写入，作废旧凭据 {revoke_others(openbao, workload, created)} 份"


def make_directory(path, mode, owner):
    path.mkdir(exist_ok=True)
    path.chmod(mode)
    if owner:
        os.chown(path, *owner)


def make_root(path):
    """两个根目录里都没有秘密，要让容器用户走得进去；里面各层自己 0700。"""
    if not path.is_dir():
        path.mkdir(parents=True)
        path.chmod(0o755)


def persist(directory):
    """目录里的改名也落盘。旧凭据马上要作废，新的这份得经得起断电。"""
    descriptor = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def write_file(path, text, mode, owner):
    """先写同目录的临时文件、落盘，再改名：正在读它的进程不会读到半份，断电以后也不会剩一个空文件。"""
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with open(descriptor, "w", encoding="utf-8") as file:
            file.write(text)
            os.fchmod(file.fileno(), mode)
            if owner:
                os.fchown(file.fileno(), *owner)
            file.flush()
            os.fsync(file.fileno())
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary)
        raise
    persist(path.parent)


def single_certificate(path):
    """信任包必须恰好一张证书：fleet-identity 只认一张根，多一张就拒绝启动。"""
    found = _CERTIFICATE.findall(Path(path).read_text(encoding="utf-8"))
    if len(found) != 1:
        raise ValueError(f"{path} 里要恰好一张根证书，现在有 {len(found)} 张")
    return found[0] + "\n"


def management_token(path):
    """--token-file 的内容：纯令牌，或 bao operator init 的 JSON 产出；没给文件就取环境变量 BAO_TOKEN。"""
    if path is None:
        if os.environ.get("BAO_TOKEN"):
            return os.environ["BAO_TOKEN"]
        raise ValueError("要给 --token-file，或者用环境变量 BAO_TOKEN 给一个管理员令牌")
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


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--trust-domain", required=True, metavar="环境名", help="信任域，就是环境名")
    parser.add_argument("--service", default=[], action="extend", nargs="+", metavar="服务名", help="一个或多个，可重复给")
    parser.add_argument("--identity-root", type=Path, metavar="目录", help="身份根目录，挂到服务容器的 /identity；给了 --service 就要给")
    parser.add_argument("--owner", type=owner_ids, metavar="UID:GID", help="身份目录的属主，写成服务容器的用户；不是自己时要用 root 跑")
    parser.add_argument("--agent", default=[], action="extend", nargs="+", metavar="名字",
                        help="由 OpenBao Agent 代领证书的身份：openbao、prometheus、rag-engine")
    parser.add_argument("--agent-root", type=Path, metavar="目录", help="代理凭据的根目录；给了 --agent 就要给")
    parser.add_argument("--agent-owner", type=owner_ids, metavar="UID:GID", help="代理凭据的属主，写成代理容器的用户，官方镜像是 100:1000")
    parser.add_argument("--rotate", action="store_true", help="现有凭据还能用也换新的")
    parser.add_argument("--addr", required=True, metavar="URL", help="OpenBao 的 https 基址")
    parser.add_argument("--ca-file", required=True, type=Path, metavar="文件", help="信任包 public/trust-bundle.pem")
    parser.add_argument("--token-file", type=Path, metavar="文件",
                        help="管理员令牌，或 bao operator init 的 JSON 产出；不给就用环境变量 BAO_TOKEN")
    return parser


def main(arguments=None):
    parser = build_parser()
    args = parser.parse_args(arguments)
    try:
        environment_names(args.trust_domain)
        if not args.service and not args.agent:
            raise ValueError("--service 与 --agent 至少给一个")
        for names, root, flags in ((args.service, args.identity_root, ("--service", "--identity-root")),
                                   (args.agent, args.agent_root, ("--agent", "--agent-root"))):
            if bool(names) != bool(root):
                raise ValueError(" 和 ".join(flags) + " 要一起给")
            for name in names:
                if not _NAME.fullmatch(name):
                    raise ValueError(f"名字 {name} 不合规")
        bundle = single_certificate(args.ca_file)
        openbao = OpenBao(args.addr, args.trust_domain, args.ca_file, management_token(args.token_file))
        workloads, bundle_file = [], None
        if args.service:
            make_root(args.identity_root)
            domain = args.identity_root / args.trust_domain
            make_directory(domain, 0o700, args.owner)
            workloads += [Service(name, domain, args.owner) for name in dict.fromkeys(args.service)]
            bundle_file = domain / "bundle.pem"
        if args.agent:
            make_root(args.agent_root)
            workloads += [Agent(name, args.agent_root, args.agent_owner) for name in dict.fromkeys(args.agent)]
    except (ValueError, OSError) as error:
        parser.error(str(error))
    try:
        for workload in workloads:
            print(f"{workload.name}：{enroll(openbao, workload, args.rotate)}", flush=True)
        if bundle_file:
            write_file(bundle_file, bundle, 0o644, args.owner)
    except (OpenBaoError, OSError) as error:
        print(f"登记停止：{error}", file=sys.stderr)
        return 1
    print("信任包指纹：" + hashlib.sha256(ssl.PEM_cert_to_DER_cert(bundle)).hexdigest(), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
