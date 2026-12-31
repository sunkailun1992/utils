"""check_engine.py 与 check_web.py 共用的：两种失败、等到行为止、照对外的地址发一个请求。只用标准库。"""
import http.client
import time
import urllib.parse

# 环境参数文件里没有单独一项写这台服务器的对外地址，中间件都在它上面，取 PostgreSQL 的主机。
SERVER_ADDRESS = "GITHUB_POSTGRESQL_HOST"
POLL_SECONDS = 5


class CheckFailed(Exception):
    """有一样不对，文字可以直接给人看。"""


class NotYet(CheckFailed):
    """这会儿不行，刚起来的过一会儿也许就行。"""


def patiently(attempt, seconds):
    """做到 attempt() 不再说“还不行”，最多等 seconds 秒。"""
    deadline = time.monotonic() + seconds
    while True:
        try:
            return attempt()
        except NotYet:
            if time.monotonic() >= deadline:
                raise
        time.sleep(POLL_SECONDS)


def request(url, context, *, address=None, server=None, method="GET", body=None, headers=None, seconds=20):
    """发一个 https 请求，返回 (状态码, 响应头, 响应体)，不跟着跳转。

    address 是连哪台机器，server 是按哪个名字核对证书，都不给就照 url 里的。给了 address 就和 curl --resolve 一样：域名还没解析好、
    解析到前面别的机器，核对的也是这一台。"""
    parts = urllib.parse.urlsplit(url)
    connection = http.client.HTTPConnection(address or parts.hostname, parts.port or 443, timeout=seconds)
    try:
        connection.connect()
        connection.sock = context.wrap_socket(connection.sock, server_hostname=server or parts.hostname)
        path = urllib.parse.urlunsplit(("", "", parts.path or "/", parts.query, ""))
        connection.request(method, path, body, {"Host": parts.netloc, **(headers or {})})
        response = connection.getresponse()
        return response.status, response.headers, response.read()
    finally:
        connection.close()
