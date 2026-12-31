#!/usr/bin/env python3
"""建第一个管理员：Keycloak 里的登录账号，加上 user 库里的用户、所属租户与角色。9 个服务起来以后，由 fresh_environment.py 调用。

    python3 first_admin.py --env <环境名> --env-file <环境参数文件> --middleware-dir <目录> --username <登录名> --password-file <文件>

建出来的是平台超级管理员，归默认租户，也在 Keycloak 的 openbao-admin 组里（能管 OpenBao）。临时口令写进 --password-file（0600），
第一次登录必须改。这个文件也记着建到哪了：空的是还没建，写着没建完的接着建，别的就是建好了，以后再也不碰这个人——改了口令、撤了角色、
删掉账号都不会补回来。登录名已经有人用的不动它，停下来说明。
退出码：0 成功；1 Keycloak 或数据库那边没有做成；2 参数有问题，或者这个登录名用不了。
"""
import argparse
import http.client
import json
from pathlib import Path
import re
import secrets
import ssl
import sys
import time
import urllib.parse

from check_support import request
from provision_env import ProvisionError, read_environment, write_private
from terraform_env import public_file, public_host, required, server_settings, service_url
# 这两个在 compose/middleware 里，路径由 provision_env 加好
import bootstrap
from fleet_provision import database_name

CLIENT = "fleet-bootstrap"  # Keycloak 首次启动时建的引导管理客户端
OPENBAO_GROUP = "/openbao-admin"  # OpenBao 按这个组给管理权限
KIND, TENANT, ROLE = "PLATFORM_SUPER_ADMIN", "100", "r_admin_100"  # 租户与它的管理员角色是 user 的基线迁移自带的
LETTERS = "abcdefghijkmnpqrstuvwxyz23456789"  # 口令要人照着打，去掉容易看错的 l、o、0、1

UNFINISHED = "# 还没有建完，重跑一次安装会接着建"
FINISHED = "# 第一个管理员{where}。第一次登录要把口令改掉，改完就删掉这个文件"

FIND = """\
SELECT coalesce(json_agg(json_build_object('username', username, 'id', id, 'subject', idp_subject, 'tenant', tenant_id, 'type', admin_type)), '[]')
FROM auth_user WHERE username = :'username' OR id = :'id' OR idp_subject = :'subject';
"""
CREATE = f"""\
BEGIN;
INSERT INTO auth_user (id, username, nickname, admin_type, state, tenant_id, idp_subject)
VALUES (:'id', :'username', :'username', '{KIND}', 1, '{TENANT}', :'subject');
INSERT INTO auth_user_tenant (id, user_id, relation_tenant_id, default_tenant, code, description, state, tenant_id)
VALUES (gen_random_uuid()::text, :'id', '{TENANT}', true, :'id' || ':{TENANT}', '用户租户关联', 1, '{TENANT}');
INSERT INTO auth_user_role (id, user_id, role_id, code, state, tenant_id)
VALUES (:'binding', :'id', '{ROLE}', :'id' || ':{ROLE}', 1, '{TENANT}');
COMMIT;
"""


def check_username(name):
    """Keycloak 会把登录名转成小写，两边存的要一样，所以只收小写的。"""
    if not re.fullmatch(r"[a-z0-9][a-z0-9._-]{2,63}", name):
        raise ProvisionError("管理员的登录名要 3 到 64 个字符，只用小写字母、数字、点、下划线与连字符，开头是字母或数字")
    return name


def new_id():
    """user 库的主键是雪花算法的数字串：毫秒时刻左移 22 位，低位在服务里是机器号与序号，这里随机取。"""
    return str(((int(time.time() * 1000) - 1288834974657) << 22) | secrets.randbits(22))


class Keycloak:
    """这个环境的域。连的是这台机器，证书按浏览器用的名字核对。"""

    def __init__(self, server, realm):
        self.base = service_url(server, "MW_KEYCLOAK_PORT", "8443", public_host(server))
        self.address, self.users = required(server, "MW_ADVERTISE_HOST"), f"/admin/realms/{realm}/users"
        self.context = ssl.create_default_context(cafile=str(public_file(server, "bootstrap-ca.pem")))
        self.headers = {"Content-Type": "application/x-www-form-urlencoded"}
        form = {"grant_type": "client_credentials", "client_id": CLIENT, "client_secret": required(server, "MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET")}
        answer = self.ask("给引导客户端令牌", 200, "/realms/master/protocol/openid-connect/token", "POST", urllib.parse.urlencode(form))[1]
        self.headers = {"Content-Type": "application/json", "Authorization": "Bearer " + json.loads(answer)["access_token"]}

    def ask(self, what, expected, path, method="GET", body=None):
        """返回 (响应头, 响应体)。报错只说做什么与状态码，Keycloak 的正文不带出来。"""
        try:
            status, headers, answer = request(self.base + path, self.context, address=self.address, method=method, body=body, headers=self.headers)
        except (OSError, http.client.HTTPException) as error:
            raise ProvisionError(f"连不上 Keycloak（{getattr(error, 'verify_message', None) or type(error).__name__}）", 1) from None
        if status != expected:
            raise ProvisionError(f"Keycloak 没有{what}（状态码 {status}）", 1)
        return headers, answer

    def find(self, username):
        """这个登录名的账号：(它的编号, 它写着的 user 库编号)。没有这个账号时都是空串。"""
        query = urllib.parse.urlencode({"username": username, "exact": "true"})
        for account in json.loads(self.ask("让查账号", 200, f"{self.users}?{query}")[1]):
            if account["username"] == username:
                return account["id"], ((account.get("attributes") or {}).get("user_id") or [""])[0]
        return "", ""

    def create(self, username, number, password):
        """与 user 服务自己建账号的写法相同，另外加进管 OpenBao 的那个组。返回它的编号。"""
        document = {"username": username, "firstName": username, "enabled": True, "attributes": {"user_id": [number]}, "requiredActions": ["UPDATE_PASSWORD"],
                    "credentials": [{"type": "password", "value": password, "temporary": True}], "groups": [OPENBAO_GROUP]}
        headers, _ = self.ask("让建账号", 201, self.users, "POST", json.dumps(document))
        return urllib.parse.urlsplit(headers["Location"]).path.rpartition("/")[2]


class People:
    """user 库里的用户。"""

    def __init__(self, directory, server, database):
        self.docker, self.database = bootstrap.Docker(directory, server), database

    def run(self, what, sql, **values):
        given = [word for key, value in values.items() for word in ("-v", f"{key}={value}")]
        result = self.docker.run([*self.docker.compose, "exec", "--user", "0:0", "-T", "postgres", "psql", "--no-psqlrc", "-qAt", "-v", "ON_ERROR_STOP=1",
                                  *given, "-U", "postgres", "-d", self.database], text=sql, timeout=60)
        if result.code != 0:
            raise ProvisionError(f"user 库里没有{what}：{self.docker.last_line(result.err)}", 1)
        return result.out.strip()

    def ready(self):
        return self.run("查到表", "SELECT to_regclass('auth_user') IS NOT NULL;\n") == "t"

    def find(self, username, number, subject):
        """登录名、编号、对应的账号，有一样相同的都算上。"""
        return json.loads(self.run("查到用户", FIND, username=username, id=number, subject=subject))

    def create(self, username, number, subject):
        self.run("写进这个用户", CREATE, username=username, id=number, subject=subject, binding=new_id())


def password_text(head, username, password):
    return f"{head}\n登录名：{username}\n临时口令：{password}\n"


def create(args):
    username, file = check_username(args.username), args.password_file
    server, values = server_settings(args.middleware_dir), read_environment(args.env_file, args.env)
    recorded = file.read_text(encoding="utf-8") if file.exists() else ""
    if recorded and not recorded.startswith(UNFINISHED):
        print(f"{username}：以前建好了，没有动", flush=True)
        return
    people = People(args.middleware_dir, server, database_name(args.env, "user"))
    if not people.ready():
        raise ProvisionError("user 的库里还没有表，它第一次起来时才建。先把 9 个服务起起来", 1)
    keycloak = Keycloak(server, args.env)
    subject, number = keycloak.find(username)
    found = people.find(username, number, subject)

    whole = bool(number) and found == [{"username": username, "id": number, "subject": subject, "tenant": TENANT, "type": KIND}]
    if whole and not recorded:
        file.unlink(missing_ok=True)
        print(f"{username}：已经是管理员了，没有动，口令也还是原来的。忘了的话，请别的管理员在后台重置，或者在 Keycloak 控制台里改", flush=True)
        return
    halfway = bool(recorded and number and not found)  # 上次建好了账号，还没写进库
    if not whole and not halfway and (subject or found):
        file.unlink(missing_ok=True)  # 留着的话，以后每次重跑都停在这里
        where = "、".join(place for place, there in (("Keycloak", subject), ("user 库", found)) if there)
        raise ProvisionError(f"登录名 {username} 用不了：{where} 里已经有人用它，又不是这里建的管理员。换一个再跑：--admin <登录名>")

    if recorded:
        password = re.search(r"^临时口令：(\S+)$", recorded, re.M).group(1)
    else:
        password = "-".join("".join(secrets.choice(LETTERS) for _ in range(5)) for _ in range(4))
        write_private(file, password_text(UNFINISHED, username, password))  # 先写下来再建：反过来的话，中间断了就没人知道口令
    if not subject:
        number = new_id()
        subject = keycloak.create(username, number, password)
    if not whole:
        people.create(username, number, subject)
    where = f"，在 {values['GITHUB_ADMIN_WEB_URL']} 登录" if values.get("GITHUB_ADMIN_WEB_URL") else ""
    write_private(file, password_text(FINISHED.format(where=where), username, password))
    print(f"{username}：建好了。临时口令在 {file}，第一次登录要改掉", flush=True)


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--env-file", required=True, type=Path, metavar="文件", help="这个环境的参数文件（GITHUB_* 键，0600）")
    parser.add_argument("--middleware-dir", required=True, type=Path, metavar="目录", help="中间件部署目录，里面有 .env")
    parser.add_argument("--username", required=True, metavar="登录名")
    parser.add_argument("--password-file", required=True, type=Path, metavar="文件", help="临时口令写到哪里")
    try:
        create(parser.parse_args(arguments))
    except ValueError as error:  # ProvisionError 也是它，自带退出码
        print(f"first_admin.py：{error}", file=sys.stderr)
        return getattr(error, "code", 2)
    except OSError as error:
        print(f"first_admin.py：读写不了 {error.filename}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
