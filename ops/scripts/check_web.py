#!/usr/bin/env python3
"""核对管理后台（可选分组 web）能不能用：走浏览器会走的那条路，从对外的口进去。

    python3 check_web.py --env <环境名> --env-file <环境参数文件> --public <数据根>/public

依次看：页面与每个子应用打得开；接口转到了网关，没登录的不给，传着文件也一样；点登录会到这个环境的登录页，登录完回到后台自己的地址，冒充别处转来的也
一样；网关自己的端口从外面连不上。不登录，不写数据。
连的是这台服务器的对外地址，证书按浏览器用的名字核对，所以域名还没解析过来也能跑。别的电脑打不打得开，还要看域名解析与防火墙，这里看不到。
退出码：0 都对；1 有一样不对；2 参数或文件有问题。
"""
import argparse
import http.client
import json
from pathlib import Path
import re
import socket
import ssl
import sys
import urllib.parse

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "compose" / "middleware"))
from check_support import SERVER_ADDRESS, CheckFailed, NotYet, patiently, request
from fleet_provision import ProvisionError, read_environment, required

# 三处用的证书，不管自己签的还是正式的，信这一份就够。
AUTHORITY = "bootstrap-ca.pem"
# 浏览器打开页面时带的。
PAGE = {"Accept": "text/html,application/xhtml+xml"}
# 这些头只有后台自己能写，从外面带来的都是冒充。
FORGED = {"Forwarded": "for=203.0.113.9;host=forged.invalid;proto=http", "X-Forwarded-For": "203.0.113.9",
          "X-Forwarded-Host": "forged.invalid", "X-Forwarded-Port": "1", "X-Forwarded-Prefix": "/forged", "X-Forwarded-Proto": "http"}
HSTS = "Strict-Transport-Security"
# 页面上单个文件最大这么多。
UPLOAD = 20 << 20


class Web:
    def __init__(self, values, public):
        self.url, self.issuer = required(values, "GITHUB_ADMIN_WEB_URL"), required(values, "GITHUB_KEYCLOAK_ISSUER_URI")
        self.address = required(values, SERVER_ADDRESS)
        (public / AUTHORITY).open("rb").close()  # ssl 自己读不了时，不说是哪个文件
        self.context = ssl.create_default_context(cafile=str(public / AUTHORITY))

    def ask(self, url, headers=None, **more):
        """返回 (状态码, 响应头, 响应体)。证书不对也再等等：刚换过证书的，Keycloak 要过一会儿才用上。"""
        what = "登录页，看 keycloak" if url.startswith(self.issuer) else "管理后台，看 admin-web"
        try:
            return request(url, self.context, address=self.address, headers=headers, **more)
        except (OSError, http.client.HTTPException) as error:
            reason = getattr(error, "verify_message", None) or getattr(error, "reason", None) or type(error).__name__
            raise NotYet(f"连不上{what} 起来没有、端口对不对（{reason}）") from None


def place(url):
    parts = urllib.parse.urlsplit(url)
    return parts.scheme, parts.hostname, parts.port or 443, parts.path


def check(web, gateway_port, seconds):
    def opens():
        status, headers, body = web.ask(web.url + "/", PAGE)
        if status != 200 or b'<div id="root"' not in body:
            raise NotYet(f"打开的不是管理后台（状态码 {status}）")
        if HSTS in headers:
            raise CheckFailed(f"后台发了 {HSTS}：浏览器记住以后，同一个主机名上的 http 页面（Grafana、Nacos 控制台这些）都打不开")
        try:
            entries = [app["entry"] for app in json.loads(web.ask(web.url + "/apps.json")[2])]
        except (ValueError, KeyError, TypeError):
            entries = []
        if not entries:
            raise CheckFailed("子应用的名单 /apps.json 是空的，或者不是名单：看 admin-web 的镜像对不对")
        for entry in entries:
            status, _, _ = web.ask(web.url + entry)
            if status != 200:
                raise CheckFailed(f"子应用的清单 {entry} 打不开（状态码 {status}）")
        return len(entries)

    print(f"页面与 {patiently(opens, seconds)} 个子应用打得开", flush=True)

    def refuses():
        status, headers, _ = web.ask(web.url + "/api/fleet-check")
        if status >= 500:
            raise NotYet(f"后台连不上网关（状态码 {status}）：看 gateway 起来没有")
        if status != 401:
            raise CheckFailed(f"没登录的接口应该是 401，现在是 {status}")
        if HSTS in headers:
            raise CheckFailed(f"网关的 {HSTS} 传到了浏览器，同一个主机名上的 http 页面会打不开")
        # 会话过期时传文件，网关没收完就拒绝了。页面靠这个状态码让人重新登录，换成 502 就不知道传成了没有。
        status, _, _ = web.ask(web.url + "/api/fleet-check", method="POST", body=bytes(UPLOAD))
        if status not in (401, 403):
            raise CheckFailed(f"没登录就传文件，网关应该拒绝（401 或 403），现在是 {status}")

    patiently(refuses, seconds)
    print("接口转到了网关，没登录的不给", flush=True)

    def signs_in():
        for forged in (FORGED, {}):
            status, headers, _ = web.ask(web.url + "/oauth2/authorization/keycloak", {**PAGE, **forged})
            login = headers.get("Location", "")
            if status != 302 or place(login) != place(web.issuer + "/protocol/openid-connect/auth"):
                raise CheckFailed(f"点登录没有去这个环境的 Keycloak（状态码 {status}）")
            callback = urllib.parse.parse_qs(urllib.parse.urlsplit(login).query).get("redirect_uri", [""])[0]
            if callback != web.url + "/login/oauth2/code/keycloak":
                scheme, name, port, _ = place(callback)
                raise CheckFailed(f"登录完会回到 {scheme}://{name}:{port}，不是后台自己的地址：" + (
                    "外面带来的 X-Forwarded-*、Forwarded 被采信了，这是冒充，看请求是不是先经过了后台" if name == "forged.invalid" else
                    "服务的 .env 里 COMPOSE_FILE 要有 compose.web.yaml，再重建 gateway"))
        status, headers, body = web.ask(login, PAGE)
        if status != 200 or b"<form" not in body:
            raise CheckFailed(f"登录页打不开（状态码 {status}）：400 多半是没登记登录回调，重跑一次安装，分步装的跑 ops/keycloak/apply_env.py")
        # 浏览器按主机名记，不分端口，连着子域名；IP 不记。
        name = urllib.parse.urlsplit(web.issuer).hostname
        return HSTS in headers and not re.fullmatch(r"[0-9.]+", name) and f".{web.address}".lower().endswith(f".{name}")

    same_name = patiently(signs_in, seconds)
    print("登录页打得开，登录完回到后台自己的地址", flush=True)
    if same_name:
        print("留意：登录页用的是这台服务器的主机名，浏览器会记住它只走 https，Grafana、Nacos 控制台这些 http 的页面要用 IP 打开", flush=True)

    try:
        socket.create_connection((web.address, gateway_port), 5).close()
    except OSError:
        print("网关自己的端口从外面连不上", flush=True)
    else:
        if socket.gethostbyname(web.address).startswith("127."):
            print("留意：对外地址在这台机器上指着它自己，网关的端口从外面连不连得上，这里看不出来", flush=True)
            return
        raise CheckFailed(f"网关的 {gateway_port} 从外面也连得上，等于绕过后台：服务的 .env 里写 FLEET_GATEWAY_PUBLISH=127.0.0.1:{gateway_port}，"
                          "再重建 gateway")


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--env-file", required=True, type=Path, metavar="文件", help="这个环境的参数文件（GITHUB_* 键，0600）")
    parser.add_argument("--public", required=True, type=Path, metavar="目录", help="中间件数据根下的 public")
    parser.add_argument("--gateway-port", type=int, default=7100, metavar="端口", help="网关自己的端口，缺省 7100")
    parser.add_argument("--wait", type=int, default=180, metavar="秒", help="刚起来的，每一样最多等多久，缺省 180")
    args = parser.parse_args(arguments)
    try:
        check(Web(read_environment(args.env_file, args.env), args.public), args.gateway_port, args.wait)
    except CheckFailed as error:
        print(f"check_web.py：{error}", file=sys.stderr)
        return 1
    except ProvisionError as error:
        print(f"check_web.py：{error}", file=sys.stderr)
        return error.code
    except OSError as error:  # 连不上的在上面都已经换成了 CheckFailed，剩下的是读不了文件
        print(f"check_web.py：读不了 {error.filename}（{error.strerror}）", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
