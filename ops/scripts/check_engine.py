#!/usr/bin/env python3
"""核对 RAG 引擎（可选分组 engine）能不能用：走 rag 会走的那条路，从对外的口进去。

    python3 check_engine.py --env <环境名> --env-file <环境参数文件> --identity-root <服务身份目录> --public <数据根>/public

依次看：对面真的是引擎；没有令牌的不收；别的服务拿着自己的证书进不来；没有证书的连不上；一张带字的图片认得出字（引擎与 OCR）；
空知识库的图谱查得回来（引擎与图库）；没有引擎时建的集合补上了稀疏向量那一栏（Qdrant）。不写数据，不调模型，所以没填模型的密钥也能跑；
检索要有传过的文档，这里不看。
用的是 rag 与 user 的证书，它们各自起来过一次才有；服务身份目录只有属主（10001）与 root 读得到。
不打印令牌与密钥。退出码：0 都对；1 有一样不对；2 参数或文件有问题。
"""
import argparse
import base64
import http.client
import json
from pathlib import Path
import re
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "compose" / "middleware"))
from fleet_provision import ProvisionError, derived_names, read_environment, required

# 与 rag 仓库验收 OCR 用的是同一张：合成的标题与表格，没有真实资料。
IMAGE = HERE / "check-engine.png"
WORDS = ("知识库升级验收", "扫描文件")
GRAPH = "/v1/graphs/queries"
POLL_SECONDS = 5


class CheckFailed(Exception):
    """有一样不对，文字可以直接给人看。"""


class NotYet(CheckFailed):
    """这会儿不行，刚起来的过一会儿也许就行。"""


class Engine:
    """按环境参数文件连引擎对外的口。目标多半是个 IP，证书里没有它，所以按引擎证书里的名字核对，和 Prometheus 抓它时一样。"""

    def __init__(self, name, values, identity_root, public):
        address = urllib.parse.urlsplit(required(values, "GITHUB_RAG_ENGINE_URL"))
        self.address, self.server = (address.hostname, address.port or 443), f"rag-engine.{name}.internal"
        self.values, self.identities, self.public = values, identity_root / name, public
        self.collection = derived_names(name)["qdrantCollection"]
        for path in (public / "trust-bundle.pem", public / "bootstrap-ca.pem",
                     *(self.identities / caller / part for caller in ("rag", "user") for part in ("cert.pem", "key.pem"))):
            path.open("rb").close()  # ssl 自己读不了时，不说是哪个文件

    def request(self, caller, path, token=None, body=None, seconds=20):
        """以 caller 的证书 POST 一份 JSON，返回 (状态码, 响应体)；caller 是 None 就不带证书。"""
        context = ssl.create_default_context(cafile=str(self.public / "trust-bundle.pem"))
        if caller:
            context.load_cert_chain(self.identities / caller / "cert.pem", self.identities / caller / "key.pem")
        headers = {"Content-Type": "application/json", "X-Tenant-Id": "fleet-check"}
        if token:
            headers["Authorization"] = "Bearer " + token
        connection = http.client.HTTPConnection(*self.address, timeout=seconds)
        try:
            connection.connect()
            connection.sock = context.wrap_socket(connection.sock, server_hostname=self.server)
            connection.request("POST", path, json.dumps(body or {}).encode(), headers)
            response = connection.getresponse()
            return response.status, response.read()
        except ssl.SSLCertVerificationError as error:
            raise CheckFailed(f"GITHUB_RAG_ENGINE_URL 那头有应答，但它的证书不是引擎的（{error.verify_message}）") from None
        except (OSError, http.client.HTTPException) as error:
            raise NotYet(f"连不上引擎的入口（{getattr(error, 'reason', None) or type(error).__name__}）：看 rag-engine-envoy 与 "
                         "rag-engine-agent 起来没有；写着 CERTIFICATE_EXPIRED 的，是 rag 或 user 自己的证书过期了") from None
        finally:
            connection.close()

    def token(self):
        """用 rag 的客户端凭证现取一个访问令牌。它只有几分钟，等久了会过期，所以每次要用再取。"""
        context = ssl.create_default_context()
        context.load_verify_locations(str(self.public / "bootstrap-ca.pem"))
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context))
        form = {"grant_type": "client_credentials", "client_id": "github-rag",
                "client_secret": required(self.values, "GITHUB_KEYCLOAK_RAG_CLIENT_SECRET")}
        address = required(self.values, "GITHUB_KEYCLOAK_ISSUER_URI") + "/protocol/openid-connect/token"
        try:
            with opener.open(address, urllib.parse.urlencode(form).encode(), timeout=20) as response:
                return json.load(response)["access_token"]
        except urllib.error.HTTPError as error:
            error.close()
            raise CheckFailed(f"Keycloak 没有给 github-rag 令牌（状态码 {error.code}）") from None
        except (OSError, ValueError, KeyError) as error:
            raise CheckFailed(f"向 Keycloak 取不到令牌（{type(error).__name__}）") from None

    def prepared(self):
        """rag 放文档的集合里有没有稀疏向量那一栏；还没传过文件，集合就不存在，返回 None。"""
        address = f"http://{required(self.values, 'GITHUB_QDRANT_HOST')}:{required(self.values, 'GITHUB_QDRANT_PORT')}/collections/{self.collection}"
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(address, timeout=20) as response:
                return bool(json.load(response)["result"]["config"]["params"].get("sparse_vectors"))
        except urllib.error.HTTPError as error:
            error.close()
            if error.code == 404:
                return None
            raise CheckFailed(f"向量库说不出集合是什么样（状态码 {error.code}）") from None
        except (OSError, ValueError, KeyError) as error:
            raise CheckFailed(f"连不上向量库（{type(error).__name__}）") from None


def said(status, body):
    """状态码，加上引擎自己的错误码；响应体里别的都不带出来。"""
    code = re.search(rb'"([A-Z][A-Z0-9_]{3,63})"', body)
    return f"状态码 {status}" + (" " + code.group(1).decode() if code and status != 200 else "")


def failed(what, hint, status, body):
    """这一步没成的说法。401 是引擎核对不了 rag 的令牌，和正在看的那样东西无关，别让人去查错地方。"""
    if status == 401:
        return NotYet("引擎核对不了 rag 的令牌：看 rag-engine 日志里的 rag_engine_auth_failed。JWKS_UNAVAILABLE 是它连不上 Keycloak，"
                      "或者不信 Keycloak 的证书；TOKEN_INVALID 多半是签发地址对不上")
    return NotYet(f"{what}（{said(status, body)}）：{hint}")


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


def check(engine, seconds):
    def refuses():
        status, body = engine.request("rag", GRAPH)
        if status != 401:  # 入口先起来，引擎还没起来时是 503
            raise NotYet(f"没有令牌的请求应该是 401，现在是{said(status, body)}")

    patiently(refuses, seconds)
    print("对面是引擎，没有令牌的不收", flush=True)

    token = engine.token()
    status, body = engine.request("user", GRAPH, token)
    if status != 403:
        raise CheckFailed(f"user 拿着自己的证书也进得来（{said(status, body)}），入口应该只放行 rag")
    try:
        status, body = engine.request(None, GRAPH, token)
    except NotYet:
        pass  # 上面刚连通过，这里连不上就是因为没有证书
    else:
        raise CheckFailed(f"没有客户端证书也连得上（{said(status, body)}）")
    print("别的服务和没有证书的都进不来", flush=True)

    document = {"sourceName": IMAGE.name, "title": "fleet-check", "maxChunkCharacters": 1000,
                "contentBase64": base64.b64encode(IMAGE.read_bytes()).decode()}

    def recognizes():
        status, body = engine.request("rag", "/v1/parses", engine.token(), document, seconds=90)
        if status != 200:
            raise failed("图片解析不了", "看 rag-ocr 起来没有", status, body)
        text = "".join(chunk["content"] for chunk in json.loads(body)["chunks"])
        if not all(word in text for word in WORDS):
            raise CheckFailed("图片里的字没有认出来")

    patiently(recognizes, seconds)
    print("图片里的字认得出来", flush=True)

    def draws():
        status, body = engine.request("rag", GRAPH, engine.token(), {"knowledgeBase": "fleet-check", "activeSources": []})
        if status != 200:
            raise failed("图谱查不了", "引擎连不上图库时就是这样", status, body)
        if json.loads(body)["nodeCount"]:
            raise CheckFailed("空知识库的图谱里有东西")

    patiently(draws, seconds)
    print("图谱查得回来", flush=True)

    prepared = engine.prepared()
    if prepared is False:
        raise CheckFailed("以前传过文件，那时建的集合里没有稀疏向量那一栏，新文件一份也传不进去。在服务的目录里跑："
                          "docker compose exec rag-engine python -m rag_engine.sparse_index prepare --apply")
    print("向量库里的集合备好了" if prepared else "还没有传过文件，集合由第一份文件建", flush=True)


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--env-file", required=True, type=Path, metavar="文件", help="这个环境的参数文件（GITHUB_* 键，0600）")
    parser.add_argument("--identity-root", required=True, type=Path, metavar="目录", help="服务身份目录，就是 FLEET_IDENTITY_ROOT")
    parser.add_argument("--public", required=True, type=Path, metavar="目录", help="中间件数据根下的 public")
    parser.add_argument("--wait", type=int, default=180, metavar="秒", help="刚起来的，每一样最多等多久，缺省 180")
    args = parser.parse_args(arguments)
    try:
        check(Engine(args.env, read_environment(args.env_file, args.env), args.identity_root, args.public), args.wait)
    except CheckFailed as error:
        print(f"check_engine.py：{error}", file=sys.stderr)
        return 1
    except ProvisionError as error:
        print(f"check_engine.py：{error}", file=sys.stderr)
        return error.code
    except OSError as error:  # 连不上的在上面都已经换成了 CheckFailed，剩下的是读不了文件
        print(f"check_engine.py：读不了 {error.filename}（{error.strerror}）。rag 与 user 各自起来过一次才有证书，只有属主与 root 读得到",
              file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
