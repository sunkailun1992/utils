"""镜像锁定：compose.yaml 的读写、images.lock 的内容、向镜像仓库取摘要。用假的仓库应答，不联网。"""
import contextlib
import email.message
import hashlib
import http.client
import io
import json
import sys
import tempfile
import unittest
import urllib.error
import urllib.parse
from pathlib import Path
from unittest import mock

MIDDLEWARE = Path(__file__).resolve().parents[1] / "compose" / "middleware"
sys.path.insert(0, str(MIDDLEWARE))
import lock_images
from fleet_provision import ProvisionError
from lock_images import PLACEHOLDER, Registry, compose_images, image_ids, read_lock, reference_for, with_digests


def digest(content):
    return "sha256:" + hashlib.sha256(content if isinstance(content, bytes) else content.encode("utf-8")).hexdigest()


OLD, NEW = digest("old"), digest("new")
COMPOSE = f"""\
# 说明里写 image: 不算。
x-tool: &tool postgres:18.7@{OLD}
services:
  prepare:
    image: *tool
  postgres:
    image: *tool  # 与上面同一个
  redis:
    image: "redis:7.4.7"
    environment:
      image: 不是镜像
  keycloak:
    image: ${{MW_KEYCLOAK_IMAGE:-quay.io/keycloak/keycloak:26.8.2@{PLACEHOLDER}}}
networks:
  default:
    name: fleet
"""


class ComposeFileTests(unittest.TestCase):
    def test_every_service_has_a_name_a_digest_and_an_optional_override(self):
        self.assertEqual({
            "prepare": ("postgres:18.7", OLD, ""), "postgres": ("postgres:18.7", OLD, ""), "redis": ("redis:7.4.7", "", ""),
            "keycloak": ("quay.io/keycloak/keycloak:26.8.2", PLACEHOLDER, "MW_KEYCLOAK_IMAGE"),
        }, {service: (image.name, image.digest, image.variable) for service, image in compose_images(COMPOSE).items()})

    def test_only_the_digests_change(self):
        digests = {"postgres:18.7": NEW, "redis:7.4.7": NEW, "quay.io/keycloak/keycloak:26.8.2": NEW}
        changed = with_digests(COMPOSE, digests)
        self.assertEqual({NEW}, {image.digest for image in compose_images(changed).values()})
        self.assertEqual(COMPOSE.replace(OLD, NEW).replace(PLACEHOLDER, NEW).replace('"redis:7.4.7"', f'"redis:7.4.7@{NEW}"'),
                         changed)
        self.assertEqual(changed, with_digests(changed, digests))

    def test_what_cannot_be_locked_is_an_error(self):
        for text in ("services:\n  a:\n    image: postgres\n", "services:\n  a:\n    image: ${TAG}\n",
                     "services:\n  a:\n    build: .\n", "services:\n", "services:\n  a:\n    image: *missing\n"):
            with self.subTest(text=text), self.assertRaises(ProvisionError):
                compose_images(text)


class LockFileTests(unittest.TestCase):
    def test_an_image_can_show_up_under_three_ids(self):
        locked = {"a:1": {"index": "i", "platforms": {"linux/amd64": {"manifest": "m", "config": "c"}}}}
        self.assertEqual({"i", "m", "c"}, image_ids(locked, "a:1", "linux/amd64"))
        for name, platform in (("a:1", "linux/arm64"), ("a:2", "linux/amd64")):
            self.assertEqual(set(), image_ids(locked, name, platform))

    def test_an_unreadable_lock_is_an_error_and_a_missing_one_is_empty(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "images.lock"
            self.assertEqual({}, read_lock(path))
            for text in ("not json", "[]", '{"version": 2, "images": {}}', '{"version": 1}'):
                path.write_text(text)
                with self.subTest(text=text), self.assertRaises(ProvisionError):
                    read_lock(path)

    def test_what_to_ask_the_registry_for(self):
        locked = {"a:1": {"index": OLD, "platforms": {}}}
        self.assertEqual(NEW, reference_for("a:1", [NEW], locked))          # 写明了摘要就按摘要
        self.assertEqual(OLD, reference_for("a:1", [PLACEHOLDER], locked))  # 占位的用登记过的
        self.assertEqual("1", reference_for("a:1", [PLACEHOLDER], {}))      # 都没有按标签
        self.assertEqual("1", reference_for("a:1", [""], locked))           # 删掉摘要表示要跟标签走
        self.assertEqual("2", reference_for("a:2", [OLD], locked))          # 只改了版本号，摘要还是旧版本的
        self.assertEqual(OLD, reference_for("b:2", [OLD], locked))


class FakeRegistry:
    """每个版本一份锁定项；标签可以没有，也可以已经指向别处。"""

    def __init__(self, entries, tags=()):
        self.entries, self.tags, self.requests = entries, dict(tags), []

    def resolve(self, name, reference):
        self.requests.append((name, reference))
        return self.entries[name]

    def tag_digest(self, repository, tag):
        return self.tags.get(repository + ":" + tag, "")


def entry(index):
    return {"index": index, "platforms": {"linux/amd64": {"manifest": digest("m" + index), "config": digest("c" + index)}}}


def refuse(name, reference):
    raise ProvisionError("镜像仓库没有应答", 1)


class LockCommandTests(unittest.TestCase):
    NAMES = ("postgres:18.7", "quay.io/keycloak/keycloak:26.8.2", "redis:7.4.7")

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.compose, self.lock = self.directory / "compose.yaml", self.directory / "images.lock"
        self.compose.write_text(COMPOSE, encoding="utf-8")
        self.registry = FakeRegistry({"postgres:18.7": entry(OLD), "redis:7.4.7": entry(NEW),
                                      "quay.io/keycloak/keycloak:26.8.2": entry(digest("keycloak"))}, {"postgres:18.7": OLD})

    def run_command(self, *arguments):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            code = lock_images.main(list(arguments), directory=self.directory, registry=self.registry)
        return code, out.getvalue() + error.getvalue()

    def files(self):
        return [path.read_text(encoding="utf-8") for path in (self.compose, self.lock)]

    def test_both_files_are_written_and_a_second_run_changes_nothing(self):
        self.assertEqual(1, self.run_command("--check")[0])
        code, output = self.run_command()
        self.assertEqual(0, code, output)
        self.assertEqual(self.registry.entries, read_lock(self.lock))
        self.assertEqual({name: item["index"] for name, item in self.registry.entries.items()},
                         {image.name: image.digest for image in compose_images(self.files()[0]).values()})
        self.assertEqual({0o644}, {path.stat().st_mode & 0o777 for path in (self.compose, self.lock)})
        before = self.files()
        self.assertIn("没有变化", self.run_command()[1])
        self.assertEqual(before, self.files())
        self.assertEqual(0, self.run_command("--check")[0])

    def test_a_locked_digest_is_kept_even_when_the_tag_is_gone_or_has_moved(self):
        self.run_command()
        self.registry.requests.clear()
        self.registry.tags = {"postgres:18.7": NEW}
        output = self.run_command()[1]
        self.assertEqual({(name, self.registry.entries[name]["index"]) for name in self.NAMES}, set(self.registry.requests))
        self.assertIn("标签 18.7 现在指向别的摘要", output)
        self.assertIn("没有 7.4.7 这个标签，只能按摘要取", output)

    def test_a_new_version_is_looked_up_by_its_tag(self):
        self.run_command()
        self.compose.write_text(self.files()[0].replace("redis:7.4.7", "redis:7.4.8"), encoding="utf-8")
        self.registry.entries["redis:7.4.8"] = entry(digest("redis 7.4.8"))
        self.registry.requests.clear()
        self.assertEqual(0, self.run_command()[0])
        self.assertIn(("redis:7.4.8", "7.4.8"), self.registry.requests)
        self.assertEqual({"postgres:18.7", "quay.io/keycloak/keycloak:26.8.2", "redis:7.4.8"}, set(read_lock(self.lock)))

    def test_check_finds_a_difference_on_any_of_the_three_sides_and_writes_nothing(self):
        self.run_command()
        compose, lock = self.files()
        locked = json.loads(lock)["images"]
        for name, texts in {
            "compose.yaml 换了摘要": [compose.replace(OLD, digest("another")), lock],
            "images.lock 没填平台": [compose, lock_images.lock_text(dict(locked, **{"redis:7.4.7": {"index": NEW, "platforms": {}}}))],
            "images.lock 多一个镜像": [compose, lock_images.lock_text(dict(locked, **{"redis:7.4.6": entry(OLD)}))],
        }.items():
            self.compose.write_text(texts[0], encoding="utf-8")
            self.lock.write_text(texts[1], encoding="utf-8")
            with self.subTest(name=name):
                self.assertEqual(1, self.run_command("--check")[0])
                self.assertEqual(texts, self.files())
        self.compose.write_text(compose, encoding="utf-8")
        self.lock.write_text(lock, encoding="utf-8")
        self.registry.entries["redis:7.4.7"] = dict(entry(NEW), platforms={})
        self.assertEqual(1, self.run_command("--check")[0])

    def test_exit_codes_tell_a_bad_file_from_a_failing_registry(self):
        self.registry.resolve = refuse
        self.assertEqual(1, self.run_command()[0])
        self.assertEqual(COMPOSE, self.compose.read_text(encoding="utf-8"))
        self.compose.write_text("services:\n  a:\n    image: ${TAG}\n", encoding="utf-8")
        self.assertEqual(2, self.run_command()[0])
        self.compose.unlink()
        self.assertEqual(2, self.run_command()[0])


class Response(io.BytesIO):
    def __init__(self, body, headers=()):
        super().__init__(body)
        self.headers = dict(headers)


class FakeHub:
    """按 OCI distribution 规范应答：没有令牌一律 401，令牌从 realm 匿名领。links 是哪一页带着什么 Link 响应头。"""

    def __init__(self, documents, realm="https://auth.example.test/token", scheme="Bearer", status=0, links=()):
        self.documents, self.realm, self.scheme, self.status, self.requests = documents, realm, scheme, status, []
        self.links = dict(links)

    def open(self, request, timeout=None):
        url = urllib.parse.urlsplit(request.full_url)
        self.requests.append(request)
        if url.netloc == "auth.example.test":
            return Response(b'{"token": "anonymous"}')
        if request.get_header("Authorization") != "Bearer anonymous":
            challenge = f'{self.scheme} realm="{self.realm}",service="registry.example.test",scope="repository:library/postgres:pull"'
            raise self.error(request, 401, {"WWW-Authenticate": challenge})
        if self.status:
            raise self.error(request, self.status)
        place = url.path.rpartition("/")[2] + (url.query and "?" + url.query)
        body = self.documents.get(place)
        if body is None:
            raise self.error(request, 404)
        headers = {"Docker-Content-Digest": digest(body), **({"Link": self.links[place]} if place in self.links else {})}
        return Response(b"" if request.get_method() == "HEAD" else body, headers)

    @staticmethod
    def error(request, code, headers=()):
        message = email.message.Message()
        for name, value in dict(headers).items():
            message[name] = value
        return urllib.error.HTTPError(request.full_url, code, "refused", message, io.BytesIO())


def platform_image(architecture):
    """一个平台的镜像：(配置, 清单)。"""
    config = json.dumps({"os": "linux", "architecture": architecture}).encode("utf-8")
    return config, json.dumps({"schemaVersion": 2, "config": {"digest": digest(config)}, "layers": []}).encode("utf-8")


class RegistryTests(unittest.TestCase):
    def setUp(self):
        waiting = mock.patch.object(lock_images, "PAUSES", (0, 0))
        waiting.start()
        self.addCleanup(waiting.stop)
        self.images = {architecture: platform_image(architecture) for architecture in ("amd64", "arm64")}
        rows = [{"digest": digest(manifest), "platform": {"os": "linux", "architecture": architecture}}
                for architecture, (_, manifest) in self.images.items()]
        # 构建证明也列在索引里，平台写 unknown。
        rows.append({"digest": digest("attestation"), "platform": {"os": "unknown", "architecture": "unknown"}})
        self.index = json.dumps({"schemaVersion": 2, "manifests": rows}).encode("utf-8")
        self.documents = {"18.7": self.index, digest(self.index): self.index}
        for config, manifest in self.images.values():
            self.documents.update({digest(config): config, digest(manifest): manifest})
        self.expected = {"index": digest(self.index), "platforms": {
            "linux/" + architecture: {"manifest": digest(manifest), "config": digest(config)}
            for architecture, (config, manifest) in self.images.items()}}

    def failure(self, hub, reference="18.7"):
        with self.assertRaises(ProvisionError) as caught:
            Registry(hub).resolve("postgres:18.7", reference)
        self.assertEqual(1, caught.exception.code)
        return str(caught.exception)

    def test_an_index_gives_the_manifest_and_the_config_of_both_platforms(self):
        hub = FakeHub(self.documents)
        registry = Registry(hub)
        self.assertEqual(self.expected, registry.resolve("postgres:18.7", "18.7"))
        self.assertEqual(self.expected, registry.resolve("postgres:18.7", digest(self.index)))
        self.assertEqual("https://registry-1.docker.io/v2/library/postgres/manifests/18.7", hub.requests[0].full_url)
        self.assertIn("application/vnd.oci.image.index.v1+json", hub.requests[0].get_header("Accept"))
        asked = [request for request in hub.requests if request.full_url.startswith("https://auth.example.test/token?")]
        self.assertEqual(1, len(asked))
        self.assertIsNone(asked[0].get_header("Authorization"))
        self.assertEqual({"scope": "repository:library/postgres:pull", "service": "registry.example.test"},
                         dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(asked[0].full_url).query)))

    def test_the_token_does_not_follow_a_redirect(self):
        hub = FakeHub(self.documents)
        Registry(hub).resolve("postgres:18.7", "18.7")
        for request in hub.requests:
            self.assertNotIn("Authorization", request.headers)

    def test_an_image_without_an_index_is_locked_for_its_own_platform(self):
        config, manifest = self.images["amd64"]
        self.assertEqual({"index": digest(manifest),
                          "platforms": {"linux/amd64": {"manifest": digest(manifest), "config": digest(config)}}},
                         Registry(FakeHub(self.documents)).resolve("postgres:18.7", digest(manifest)))

    def test_the_content_must_match_the_digest_it_was_asked_for(self):
        wrong = dict(self.documents)
        wrong[digest(self.index)] = self.index + b"\n"
        self.assertIn("对不上", self.failure(FakeHub(wrong), digest(self.index)))

    def test_a_missing_tag_is_empty_and_a_missing_image_is_an_error(self):
        registry = Registry(FakeHub(self.documents))
        self.assertEqual("", registry.tag_digest("postgres", "18.8"))
        self.assertEqual(digest(self.index), registry.tag_digest("postgres", "18.7"))
        self.assertIn("没有", self.failure(FakeHub({})))

    def test_rate_limits_and_refusals_are_named(self):
        for status, word in ((429, "限流"), (403, "HTTP 403")):
            hub = FakeHub(self.documents, status=status)
            self.assertIn(word, self.failure(hub))
            self.assertEqual(3, len(hub.requests))  # 不带令牌的、领令牌的、带着令牌的各一次

    def test_a_connection_that_broke_off_is_made_again(self):
        """要查的镜像有十几个，断一次就从头再来不值得。仓库明说了不行的（上面那两种）不是断了，不再问。"""
        for times, expected in ((2, self.expected), (3, None)):
            hub, answer = FakeHub(self.documents), FakeHub(self.documents).open
            hub.open = mock.Mock(side_effect=[http.client.RemoteDisconnected("closed")] * times + [mock.DEFAULT] * 20, wraps=answer)
            with self.subTest(times=times):
                if expected:
                    self.assertEqual(expected, Registry(hub).resolve("postgres:18.7", "18.7"))
                else:
                    self.assertIn("连不上", self.failure(hub))
                    self.assertEqual(3, hub.open.call_count)

    def test_only_an_anonymous_token_over_https_is_asked_for(self):
        for hub in (FakeHub(self.documents, scheme="Basic"), FakeHub(self.documents, realm="http://auth.example.test/token")):
            self.assertIn("登录方式不支持", self.failure(hub))
            self.assertEqual(1, len(hub.requests))

    def test_a_login_only_goes_where_tokens_are_handed_out(self):
        """没有公开的镜像要带着登录去领令牌。登录只给领令牌的那个地址，不给镜像仓库，也不走明文。"""
        logins = {"registry-1.docker.io": "dXNlcjpwYXNz", "ghcr.io": "b3RoZXI="}
        hub = FakeHub(self.documents)
        self.assertEqual(self.expected, Registry(hub, logins=logins).resolve("postgres:18.7", "18.7"))
        self.assertEqual({("registry-1.docker.io", None), ("auth.example.test", "Basic dXNlcjpwYXNz"), ("registry-1.docker.io", "Bearer anonymous")},
                         {(urllib.parse.urlsplit(request.full_url).netloc, request.get_header("Authorization")) for request in hub.requests})
        for request in hub.requests:
            self.assertNotIn("Authorization", request.headers)  # 不跟着重定向走
        hub = FakeHub(self.documents, realm="http://auth.example.test/token")
        with self.assertRaises(ProvisionError):
            Registry(hub, logins=logins).resolve("postgres:18.7", "18.7")
        self.assertEqual(1, len(hub.requests))

    def test_every_tag_is_listed_however_many_pages_there_are(self):
        """一次给不完的，响应头 Link 写着下一页。只取它的查询串：跟着它去别的主机，令牌也就带过去了。"""
        hub = FakeHub({"list?n=1000": b'{"tags": ["1.9.0", "latest"]}', "list?last=latest&n=1000": b'{"tags": ["1.10.0"]}'},
                      links={"list?n=1000": '<https://elsewhere.example.test/v2/x/tags/list?last=latest&n=1000>; rel="next"'})
        self.assertEqual(["1.9.0", "latest", "1.10.0"], Registry(hub).tags("postgres"))
        self.assertEqual("https://registry-1.docker.io/v2/library/postgres/tags/list?last=latest&n=1000", hub.requests[-1].full_url)
        # 要清单时写的那几种类型它给不了，有的镜像仓库会因此拒绝。
        self.assertEqual("application/json", hub.requests[-1].get_header("Accept"))
        # 指回自己的不会没完没了；一个标签都没有时，有的镜像仓库给的是 null。
        circle = FakeHub({"list?n=1000": b'{"tags": ["1.9.0"]}'}, links={"list?n=1000": '</v2/library/postgres/tags/list?n=1000>; rel="next"'})
        self.assertEqual(["1.9.0"], Registry(circle).tags("postgres"))
        self.assertEqual([], Registry(FakeHub({"list?n=1000": b'{"tags": null}'})).tags("postgres"))
        with self.assertRaises(ProvisionError) as caught:
            Registry(FakeHub({})).tags("postgres")
        self.assertIn("没有 postgres", str(caught.exception))

    def test_repository_names_resolve_the_way_docker_resolves_them(self):
        for repository, expected in (("postgres", ("registry-1.docker.io", "library/postgres")),
                                     ("apache/rocketmq", ("registry-1.docker.io", "apache/rocketmq")),
                                     ("docker.io/library/redis", ("registry-1.docker.io", "library/redis")),
                                     ("quay.io/keycloak/keycloak", ("quay.io", "keycloak/keycloak")),
                                     ("localhost:5000/tools", ("localhost:5000", "tools"))):
            with self.subTest(repository=repository):
                self.assertEqual(expected, lock_images.endpoint(repository))


class DeliveredFileTests(unittest.TestCase):
    """仓库里的 compose.yaml 与 images.lock 互相对得上，离线就能查；仓库一侧由 lock_images.py --check 查。"""

    def test_the_compose_file_and_the_lock_agree(self):
        images = compose_images((MIDDLEWARE / "compose.yaml").read_text(encoding="utf-8")).values()
        locked = read_lock(MIDDLEWARE / "images.lock")
        self.assertEqual({(name, item["index"]) for name, item in locked.items()}, {(image.name, image.digest) for image in images})
        for name, item in locked.items():
            with self.subTest(name=name):
                self.assertNotEqual(PLACEHOLDER, item["index"])
                self.assertIn("linux/amd64", item["platforms"])


if __name__ == "__main__":
    unittest.main()
