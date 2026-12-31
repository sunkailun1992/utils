#!/usr/bin/env python3
"""从零演练用：拿安装程序建的第一个管理员，照浏览器的走法登录管理后台。由流水线调用，文件名不以 test 开头，单元测试不会收它。

    python3 rehearsal_login.py --env <环境名> --work-dir <fresh_environment.py 的工作目录> --username <登录名> --password-file <文件>

第一次拿临时口令登录：要先改掉口令，才回得到后台，新口令写进 --password-file。以后再跑，就用那个文件里的登录。
每次都看三样：登录以后接口给得出管理员的权限；临时口令不能再用；这个人在能管 OpenBao 的那个组里。
输出只有做到了什么，不带口令与令牌。退出码：0 都对；1 有一样不对；2 命令行写错。
"""
import argparse
import contextlib
import html.parser
import http.client
import http.cookiejar
import json
from pathlib import Path
import re
import secrets
import socket
import ssl
import sys
from unittest import mock
import urllib.error
import urllib.parse
import urllib.request

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "scripts"), str(OPS / "compose" / "middleware")]
from check_support import CheckFailed, NotYet, patiently
import first_admin
from provision_env import read_environment, write_private
from terraform_env import public_file, public_host, server_settings

PAGE = {"Accept": "text/html,application/xhtml+xml"}
INTERFACE = {"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"}
PERMISSION = "user:auth:resources"  # 种子里管理员角色有的一项


class Forms(html.parser.HTMLParser):
    """页面上的表单，依次是 (交到哪里, {各项的名字: 原来的值})。打勾的不算，不勾就不交。"""

    def __init__(self, page):
        super().__init__()
        self.found = []
        self.feed(page)

    def handle_starttag(self, tag, attrs):
        given = dict(attrs)
        if tag == "form":
            self.found.append((given.get("action") or "", {}))
        elif tag == "input" and self.found and given.get("name") and given.get("type") != "checkbox":
            self.found[-1][1][given["name"]] = given.get("value") or ""


class Browser:
    """会记 Cookie、会跟着跳转，停在哪一页就记住哪一页。"""

    def __init__(self, context):
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context),
                                                  urllib.request.HTTPCookieProcessor(self.jar))
        self.status, self.url, self.text = 0, "", ""

    def cookie(self, name):
        return next((cookie.value for cookie in self.jar if cookie.name == name), "")

    def open(self, url, body=None, headers=PAGE):
        """给了 body 就是 POST。"""
        request = urllib.request.Request(url, body, headers)
        try:
            response = self.opener.open(request, timeout=120)
        except urllib.error.HTTPError as error:
            response = error
        except (OSError, http.client.HTTPException) as error:
            raise CheckFailed(f"连不上 {urllib.parse.urlsplit(url).netloc}（{getattr(error, 'reason', None) or type(error).__name__}）") from None
        with response:
            self.status, self.url, self.text = response.status, response.url, response.read().decode()

    def asks_for(self, *names):
        """停着的这一页上，有这几项的那个表单；没有就是 None。"""
        return next((form for form in Forms(self.text).found if set(names) <= set(form[1])), None)

    def fill(self, **answers):
        action, fields = self.asks_for(*answers)
        self.open(urllib.parse.urljoin(self.url, action), urllib.parse.urlencode({**fields, **answers}).encode())

    def place(self):
        """停在哪里，不带查询串：里面有授权码。"""
        return urllib.parse.urlsplit(self.url)._replace(query="", fragment="").geturl()


def sign_in(context, console, username, password):
    browser = Browser(context)
    browser.open(console + "/oauth2/authorization/keycloak")
    if not browser.asks_for("username", "password"):
        raise CheckFailed(f"点登录以后没有到登录页：停在 {browser.place()}（状态码 {browser.status}）")
    browser.fill(username=username, password=password)
    return browser


def inside(browser, console):
    return browser.status == 200 and browser.place() == console + "/" and '<div id="root"' in browser.text


@contextlib.contextmanager
def reachable(server):
    """演练用的域名在哪里都解析不到，在这里面像 curl --resolve 那样指到这台服务器，证书仍按域名核对。"""
    name, address, resolve = public_host(server), server["MW_ADVERTISE_HOST"], socket.getaddrinfo
    with mock.patch.object(socket, "getaddrinfo", lambda host, *more, **options: resolve(address if host == name else host, *more, **options)):
        yield


def installed(work_dir, env):
    """这套环境的服务器参数、管理后台的地址，以及核对它用的 CA。"""
    server, values = server_settings(work_dir / "middleware"), read_environment(work_dir / "env" / f"{env}.env", env)
    return server, values["GITHUB_ADMIN_WEB_URL"], ssl.create_default_context(cafile=str(public_file(server, "bootstrap-ca.pem")))


def rehearse(args):
    layout = args.work_dir.resolve()
    server, console, context = installed(layout, args.env)
    temporary = re.search(r"^临时口令：(\S+)$", (layout / "admin" / f"{args.username}.txt").read_text(encoding="utf-8"), re.M).group(1)

    with reachable(server):
        if not args.password_file.exists():
            browser, fresh = sign_in(context, console, args.username, temporary), secrets.token_urlsafe(24)
            if not browser.asks_for("password-new", "password-confirm"):
                raise CheckFailed(f"用临时口令登录以后，没有要求改口令：停在 {browser.place()}（状态码 {browser.status}）")
            browser.fill(**{"password-new": fresh, "password-confirm": fresh})
            if not inside(browser, console):
                raise CheckFailed(f"改好口令以后没有回到后台：停在 {browser.place()}（状态码 {browser.status}）")
            write_private(args.password_file, fresh)
            print("用临时口令登录，要改掉才进得去；改好以后回到了后台", flush=True)

        browser = sign_in(context, console, args.username, args.password_file.read_text(encoding="utf-8"))
        if not inside(browser, console):
            raise CheckFailed(f"用新口令登录以后没有回到后台：停在 {browser.place()}（状态码 {browser.status}）")

        def allowed():
            browser.open(console + "/auth/current/resources", headers=INTERFACE)
            if browser.status in (502, 503, 504):  # user 刚重启过的，网关过一会儿才找得到它
                raise NotYet(f"登录以后调不通接口（状态码 {browser.status}）")
            if browser.status != 200 or PERMISSION not in json.loads(browser.text)["data"]["permissions"]:
                raise CheckFailed(f"登录以后接口没有给出管理员的权限（状态码 {browser.status}）")

        patiently(allowed, 120)
        print("用新口令登录，接口给得出管理员的权限", flush=True)

        if not sign_in(context, console, args.username, temporary).asks_for("username", "password"):
            raise CheckFailed("临时口令改掉以后，还能拿它登录")
        print("临时口令不能再用", flush=True)

    keycloak = first_admin.Keycloak(server, args.env)
    groups = json.loads(keycloak.ask("让查用户的组", 200, f"{keycloak.users}/{keycloak.find(args.username)[0]}/groups")[1])
    if first_admin.OPENBAO_GROUP not in [group["path"] for group in groups]:
        raise CheckFailed("这个人不在能管 OpenBao 的那个组里")
    print("在能管 OpenBao 的那个组里", flush=True)


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--work-dir", required=True, type=Path, metavar="目录")
    parser.add_argument("--username", required=True, metavar="登录名")
    parser.add_argument("--password-file", required=True, type=Path, metavar="文件", help="新口令放在哪里；没有这个文件就是第一次登录")
    try:
        rehearse(parser.parse_args(arguments))
    except (CheckFailed, ValueError, OSError) as error:
        print(f"没有通过：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
