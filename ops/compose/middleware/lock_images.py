#!/usr/bin/env python3
"""锁定中间件镜像：读 compose.yaml 里的 image:，到镜像仓库取多架构索引摘要与各平台的镜像 ID，写 images.lock，
并把摘要写回 compose.yaml。--check 只比对、不写文件。

升级一个镜像：改 compose.yaml 里的版本号，跑一次本脚本，两个文件一起提交。
同一个版本号被重新构建过、要跟过去：删掉那一行的 @sha256:… 再跑一次。
仓库里没有版本标签、只能按摘要取的镜像（apache/seata-server:2.7.0），靠两个文件里已有的摘要去取。

退出码：0 成功或一致；1 --check 不一致，或镜像仓库一侧失败；2 compose.yaml、images.lock 的写法有问题。
"""
import argparse
import collections
import hashlib
import http.client
import json
from pathlib import Path
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

from fleet_provision import ProvisionError, write_private

DIRECTORY = Path(__file__).resolve().parent
# 起草 compose.yaml 时占位的摘要，表示还没锁定。
PLACEHOLDER = "sha256:" + "0" * 64
PLATFORMS = ("linux/amd64", "linux/arm64")
# 向镜像仓库查东西，连接断了隔这么久再问，秒。
PAUSES = (2, 10)


# ---------------------------------------------------------------- compose.yaml 与 images.lock

# line 是写着镜像的那一行（从 0 数）；variable 是可以换掉这个镜像的 .env 键，没有就是空串。
Image = collections.namedtuple("Image", "service name digest variable line")

_SERVICE = re.compile(r"  ([A-Za-z0-9][A-Za-z0-9._-]*):\s*(?:&\S+\s*)?(?:#.*)?")
_IMAGE = re.compile(r"    image:\s+(\S.*)")
_ANCHOR = re.compile(r"\s*[A-Za-z0-9_.-]+:\s+&(\S+)\s+(\S.*)")
_OVERRIDE = re.compile(r"\$\{([A-Z0-9_]+):-(.+)\}")
_REFERENCE = re.compile(r"([a-z0-9][a-z0-9._-]*(?::[0-9]+)?(?:/[a-z0-9][a-z0-9._-]*)*:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})"
                        r"(?:@(sha256:[0-9a-f]{64}))?")


def _scalar(text):
    """YAML 单行标量：去引号与行尾注释。"""
    quoted = re.fullmatch(r"""(["'])(.*?)\1\s*(?:#.*)?""", text)
    return quoted.group(2) if quoted else re.split(r"\s#", text, maxsplit=1)[0].strip()


def compose_images(text):
    """每个服务用的镜像 {服务名: Image}。只认这份 compose.yaml 用到的写法（两格缩进的服务名、四格缩进的 image:、
    ${变量:-缺省镜像}、标量锚点），别的写法报错，不猜。"""
    images, anchors = collections.OrderedDict(), {}
    section = service = None
    for number, line in enumerate(text.splitlines()):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        anchor = _ANCHOR.fullmatch(line)
        if anchor:
            anchors[anchor.group(1)] = (anchor.group(2), number)
        if not line[0].isspace():
            section, service = line.partition(":")[0], None
            continue
        if section != "services":
            continue
        header = _SERVICE.fullmatch(line)
        if header:
            service = header.group(1)
            images[service] = None
            continue
        match = _IMAGE.fullmatch(line)
        if not match or service is None:
            continue
        value, holder = match.group(1), number
        if value.startswith("*"):
            value, holder = anchors.get(_scalar(value)[1:], ("", number))
        elif value.startswith("&"):
            value = value.partition(" ")[2].strip()
        value = _scalar(value)
        override = _OVERRIDE.fullmatch(value)
        reference = _REFERENCE.fullmatch(override.group(2) if override else value)
        if not reference:
            raise ProvisionError("compose.yaml 里 {} 的镜像要写成 仓库:版本@sha256:摘要".format(service))
        images[service] = Image(service, reference.group(1), reference.group(2) or "",
                                override.group(1) if override else "", holder)
    missing = [name for name, image in images.items() if image is None]
    if missing or not images:
        raise ProvisionError("compose.yaml 里这些服务没有写 image：" + ("、".join(missing) or "（一个服务都没有）"))
    return images


def with_digests(text, digests):
    """把 {仓库:版本: 摘要} 写回 compose.yaml 的正文，别的一个字都不动。"""
    lines = text.splitlines(keepends=True)
    for image in compose_images(text).values():
        if image.name in digests:
            lines[image.line] = re.sub(re.escape(image.name) + r"(?:@sha256:[0-9a-f]{64})?",
                                       image.name + "@" + digests[image.name], lines[image.line], count=1)
    return "".join(lines)


def read_lock(path):
    """images.lock 的内容：{仓库:版本: {"index": 摘要, "platforms": {平台: {"manifest": 摘要, "config": 摘要}}}}。"""
    try:
        document = json.loads(Path(path).read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    except ValueError:
        raise ProvisionError("images.lock 不是 JSON") from None
    if not isinstance(document, dict) or document.get("version") != 1 or not isinstance(document.get("images"), dict):
        raise ProvisionError("images.lock 的格式不认识")
    return document["images"]


def lock_text(images):
    return json.dumps({"version": 1, "images": images}, indent=2, sort_keys=True) + "\n"


def image_ids(locked, name, platform):
    """这个镜像在一个平台上可能显示的镜像 ID；锁文件没有这个平台时是空集。

    Docker 的经典存储用镜像配置的摘要当 ID，save、load 前后不变；containerd 镜像存储（Docker 29 起全新安装的缺省）
    用平台清单或多架构索引的摘要当 ID。"""
    entry = locked.get(name) or {}
    found = (entry.get("platforms") or {}).get(platform)
    return {found["config"], found["manifest"], entry["index"]} if found else set()


# ---------------------------------------------------------------- 镜像仓库

_INDEXES = ("application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json")
_MANIFESTS = ("application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json")
_LIMIT = 8 * 1024 * 1024


def endpoint(repository):
    """仓库名拆成 (主机, 路径)，规则与 docker pull 相同：第一段带点、冒号或就是 localhost 才算主机。"""
    first, _, rest = repository.partition("/")
    if not rest or not ("." in first or ":" in first or first == "localhost"):
        first, rest = "docker.io", repository
    if first == "docker.io":
        return "registry-1.docker.io", rest if "/" in rest else "library/" + rest
    return first, rest


def _scheme(host):
    # 本机的仓库走 http，与 Docker 对 localhost 的处理相同；其余一律 https。
    return "http" if host.partition(":")[0] in ("localhost", "127.0.0.1") else "https"


class Registry:
    """镜像仓库的只读客户端。logins 是 {主机: 用户名与口令的 Base64}，有这台主机的就带着它去领令牌，没有就匿名领。

    清单接口见 OCI distribution 规范；匿名令牌的流程见 https://distribution.github.io/distribution/spec/auth/token/ ：
    先不带令牌请求，401 的 WWW-Authenticate 写明去哪里领。Docker Hub、quay.io、ghcr.io 都是这一套。
    """

    def __init__(self, opener=None, timeout=60, logins=None):
        self.opener = opener or urllib.request.build_opener()
        self.timeout = timeout
        self.logins = logins or {}
        self.tokens = {}

    def _open(self, url, headers, method="GET", authorization=None):
        request = urllib.request.Request(url, headers=dict(headers, **{"User-Agent": "image-lock/1"}), method=method)
        if authorization:
            # 取 blob 会被转到对象存储，令牌只给仓库自己，不跟着重定向走。
            request.add_unredirected_header("Authorization", authorization)
        for pause in PAUSES + (None,):
            try:
                with self.opener.open(request, timeout=self.timeout) as response:
                    return response.headers, response.read(_LIMIT)
            except urllib.error.HTTPError:
                raise  # 仓库给了答复，不是断了
            except (OSError, http.client.HTTPException):
                if pause is None:
                    raise
                time.sleep(pause)

    def _get(self, repository, path, method="GET"):
        """返回 (响应头, 正文)；仓库说没有时返回 None。"""
        host, name = endpoint(repository)
        url = "{}://{}/v2/{}/{}".format(_scheme(host), host, name, path)
        # 不写明接受哪些类型，有的仓库（quay.io）会退回单平台的旧格式清单。标签列表是普通的 JSON。
        headers = {"Accept": "application/json" if path.startswith("tags/") else ", ".join(_INDEXES + _MANIFESTS)}
        while True:
            token = self.tokens.get((host, name))
            try:
                return self._open(url, headers, method, "Bearer " + token if token else None)
            except urllib.error.HTTPError as error:
                status, challenge = error.code, error.headers.get("WWW-Authenticate") or ""
                error.close()
            except (OSError, http.client.HTTPException):
                raise ProvisionError("连不上镜像仓库 {}".format(host), 1) from None
            if status == 404:
                return None
            if status != 401 or token:
                raise ProvisionError("镜像仓库 {} 对 {} 返回 HTTP {}{}".format(
                    host, name, status, "，被限流，过一会儿再跑" if status == 429 else ""), 1)
            self.tokens[host, name] = self._token(challenge, host, name)

    def _token(self, challenge, host, name):
        scheme, _, rest = challenge.partition(" ")
        fields = dict(re.findall(r'(\w+)="([^"]*)"', rest))
        realm = urllib.parse.urlsplit(fields.get("realm", ""))
        if scheme.lower() != "bearer" or not realm.hostname or realm.scheme != _scheme(realm.netloc):
            raise ProvisionError("镜像仓库 {} 要求的登录方式不支持".format(host), 1)
        query = {"scope": fields.get("scope") or "repository:{}:pull".format(name)}
        if fields.get("service"):
            query["service"] = fields["service"]
        url = fields["realm"] + ("&" if realm.query else "?") + urllib.parse.urlencode(query)
        login = "Basic " + self.logins[host] if host in self.logins else None
        try:
            payload = json.loads(self._open(url, {"Accept": "application/json"}, authorization=login)[1].decode("utf-8"))
            token = payload.get("token") or payload.get("access_token")
        except (OSError, http.client.HTTPException, ValueError, AttributeError):
            token = None
        if not isinstance(token, str) or not token:
            raise ProvisionError("向 {} 领 {} 的令牌没有成功：没有这个镜像，或者它没有公开、{}".format(
                realm.netloc, name, "这份登录看不到它" if login else "又没有登录"), 1)
        return token

    def _document(self, repository, kind, reference):
        """取一份 JSON，返回 (摘要, 内容)。摘要按收到的原文算，不信响应头；按摘要取时必须对得上。"""
        found = self._get(repository, kind + "/" + reference)
        if found is None:
            raise ProvisionError("镜像仓库里没有 {}（按 {} 取）".format(repository, reference), 1)
        digest = "sha256:" + hashlib.sha256(found[1]).hexdigest()
        if reference.startswith("sha256:") and digest != reference:
            raise ProvisionError("{} 的内容与摘要对不上".format(repository), 1)
        try:
            return digest, json.loads(found[1].decode("utf-8"))
        except ValueError:
            raise ProvisionError("{} 返回的不是 JSON 清单".format(repository), 1) from None

    def tags(self, repository):
        """全部标签。一次给不完的，照响应头 Link 接着取；只认它的查询串，不跟着它去别的地址。"""
        found, path, seen = [], "tags/list?n=1000", set()
        while path and path not in seen:
            seen.add(path)
            answer = self._get(repository, path)
            if answer is None:
                raise ProvisionError("镜像仓库里没有 {}".format(repository), 1)
            try:
                found += json.loads(answer[1].decode("utf-8")).get("tags") or []
            except (ValueError, AttributeError):
                raise ProvisionError("{} 的标签列表不是认识的格式".format(repository), 1) from None
            link = re.match(r'\s*<([^>]*)>\s*;\s*rel="?next"?', answer[0].get("Link") or "")
            path = "tags/list?" + urllib.parse.urlsplit(link.group(1)).query if link else ""
        return found

    def tag_digest(self, repository, tag):
        """标签现在指向的摘要；仓库里没有这个标签或没给摘要时返回空串。只发 HEAD，不占拉取配额。"""
        found = self._get(repository, "manifests/" + tag, "HEAD")
        return (found[0].get("Docker-Content-Digest") or "") if found else ""

    def resolve(self, name, reference):
        """一个镜像的锁定项。reference 是摘要或版本标签。"""
        repository = name.rpartition(":")[0]
        index, document = self._document(repository, "manifests", reference)
        platforms = {}
        try:
            if "manifests" in document:
                for entry in document["manifests"]:
                    platform = entry.get("platform") or {}
                    key = "{}/{}".format(platform.get("os"), platform.get("architecture"))
                    if key in PLATFORMS and key not in platforms:
                        manifest = self._document(repository, "manifests", entry["digest"])[1]
                        platforms[key] = {"manifest": entry["digest"], "config": manifest["config"]["digest"]}
            else:  # 只有一个平台的镜像，平台写在镜像配置里。
                config = document["config"]["digest"]
                platform = self._document(repository, "blobs", config)[1]
                platforms["{}/{}".format(platform["os"], platform["architecture"])] = {"manifest": index, "config": config}
        except (KeyError, TypeError, AttributeError):
            raise ProvisionError("{} 的清单不是认识的格式".format(name), 1) from None
        if not platforms:
            raise ProvisionError("{} 没有 {} 的镜像".format(name, "、".join(PLATFORMS)), 1)
        return {"index": index, "platforms": platforms}


# ---------------------------------------------------------------- 锁定与比对

def reference_for(name, digests, locked):
    """按什么去仓库里取：compose.yaml 写明的摘要；占位的用 images.lock 登记过的；都没有按版本标签。"""
    repository = name.rpartition(":")[0]
    # 只改了版本号、摘要还是旧版本的：这个摘要在 images.lock 里登记在同一仓库的另一个版本名下。
    outdated = {entry.get("index") for other, entry in locked.items()
                if other != name and other.rpartition(":")[0] == repository}
    for digest in digests:
        if digest and digest != PLACEHOLDER and digest not in outdated:
            return digest
    if PLACEHOLDER in digests and (locked.get(name) or {}).get("index"):
        return locked[name]["index"]
    return name.rpartition(":")[2]


def lock(directory, registry, say=print):
    """重新锁定全部镜像，写两个文件。"""
    compose_path, lock_path = Path(directory) / "compose.yaml", Path(directory) / "images.lock"
    text, locked, digests = compose_path.read_text(encoding="utf-8"), read_lock(lock_path), collections.OrderedDict()
    for image in compose_images(text).values():
        digests.setdefault(image.name, []).append(image.digest)
    result = {}
    for name, found in digests.items():
        repository, _, tag = name.rpartition(":")
        reference = reference_for(name, found, locked)
        result[name] = registry.resolve(name, reference)
        absent = [platform for platform in PLATFORMS if platform not in result[name]["platforms"]]
        say("{}：已锁定{}".format(name, "，没有 " + "、".join(absent) if absent else ""))
        if reference != tag:
            current = registry.tag_digest(repository, tag)
            if not current:
                say("  仓库里没有 {} 这个标签，只能按摘要取".format(tag))
            elif current != result[name]["index"]:
                say("  标签 {} 现在指向别的摘要，锁定的不变；要跟过去就删掉 compose.yaml 里它的 @sha256:… 再跑一次".format(tag))
    changed = [path.name for path, content in (
        (compose_path, with_digests(text, {name: entry["index"] for name, entry in result.items()})),
        (lock_path, lock_text(result))) if write_private(path, content, 0o644)]
    say("已更新：" + "、".join(changed) if changed else "没有变化")
    return 0


def check(directory, registry, say=print):
    """compose.yaml、images.lock 与镜像仓库三方一致才返回 0。"""
    text, locked = (Path(directory) / "compose.yaml").read_text(encoding="utf-8"), read_lock(Path(directory) / "images.lock")
    digests = collections.OrderedDict()
    for image in compose_images(text).values():
        digests.setdefault(image.name, set()).add(image.digest)
    problems = [name + "：images.lock 里多出来的，compose.yaml 没有用到" for name in sorted(set(locked) - set(digests))]
    for name, found in digests.items():
        entry = locked.get(name) or {}
        if not entry.get("platforms"):
            problems.append(name + "：images.lock 里没有，或还没填各平台的镜像 ID")
        elif found != {entry.get("index")}:
            problems.append(name + "：compose.yaml 的摘要与 images.lock 不同")
        elif registry.resolve(name, entry["index"]) != entry:
            problems.append(name + "：镜像仓库里各平台的镜像与 images.lock 不同")
        else:
            say(name + "：一致")
    for problem in problems:
        say(problem)
    if problems:
        say("不一致，跑一次 lock_images.py 再提交")
    return 1 if problems else 0


def main(arguments=None, directory=DIRECTORY, registry=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="只比对，不写文件")
    args = parser.parse_args(arguments)
    try:
        return (check if args.check else lock)(directory, registry or Registry())
    except ProvisionError as error:
        print("lock_images.py：{}".format(error), file=sys.stderr)
        return error.code
    except OSError as error:
        print("lock_images.py：读写不了 {}".format(error.filename), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
