"""流水线的 Maven Central 镜像（ops/ci）：真的 Gradle 加本机假仓库，看 Central 一直限流、镜像缺文件、镜像坏了时会怎样。

只连本机回环地址；Gradle 用户目录、工程都在临时目录，用的是 wrapper 锁定的那个版本。"""
import http.server
import io
import os
import re
import shutil
import subprocess
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INSTALLER = ROOT / 'ops' / 'ci' / 'use_maven_mirror.sh'

# 和各仓库一样的写法：依赖仓库是 Maven Local、Central、另一个源；外层像多数服务，列了插件仓库，最后一个是插件门户；
# 被引入的构建像 user，插件仓库一个都没列。它的依赖仓库写在 settings 里，Gradle 的另一种写法也一起看。
OTHER = "maven { name = 'other'; url = 'BASE/other/'; allowInsecureProtocol = true }"
REPOSITORIES = "repositories { mavenLocal(); mavenCentral { url = 'BASE/central/'; allowInsecureProtocol = true }; " + OTHER + " }"
SETTINGS = {
    'root': "pluginManagement { repositories { mavenLocal(); " + OTHER + "; gradlePluginPortal() } }\n"
            "rootProject.name = 'root'\nincludeBuild 'nested'\n",
    'nested': "rootProject.name = 'nested'\ndependencyResolutionManagement { " + REPOSITORIES + " }\n",
}
BUILD = """
buildscript {
    repositories { gradlePluginPortal() }
    dependencies { classpath 'GROUP:NAME-classpath:1.0' }
}
plugins { id 'GROUP.NAME' version '1.0' apply false }
if (name == 'root') { """ + REPOSITORIES + """ }
configurations { pull }
dependencies { (1..3).each { pull "GROUP:NAME-$it:1.0" } }
tasks.register('fetch') {
    def pulled = configurations.pull
    doLast { println "NAME pulled ${pulled.files.size()}" }
}
gradle.includedBuilds.each { nested -> tasks.named('fetch') { dependsOn nested.task(':fetch') } }
"""
MARKER = '.gradle.plugin'
# 每个假仓库缺省回什么。插件门户只有插件标记，别的库自己没有，转去 Central。
HEALTHY = {'central': 200, 'mirror': 200, 'other': 404, 'portal': lambda module, _: 200 if module.endswith(MARKER) else 303}


def empty_jar():
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, 'w') as archive:
        archive.writestr('empty.txt', '')
    return buffer.getvalue()


class FakeRepositories(http.server.ThreadingHTTPServer):
    """一个端口上的四个假仓库：/central、/mirror、/portal、/other。answers 定各回什么，asked 记下谁被要过哪个模块。"""

    daemon_threads = True

    def __init__(self):
        super().__init__(('127.0.0.1', 0), FakeRepository)
        self.base = f'http://127.0.0.1:{self.server_port}'
        self.jar = empty_jar()
        self.answers, self.asked = HEALTHY, set()
        threading.Thread(target=self.serve_forever, daemon=True).start()

    def close(self):
        self.shutdown()
        self.server_close()


class FakeRepository(http.server.BaseHTTPRequestHandler):
    server: FakeRepositories

    def log_message(self, format, *args):
        pass

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        repository, _, path = self.path.lstrip('/').partition('/')
        *folders, module, _, name = path.split('/')
        kind = name.rsplit('.', 1)[-1]
        self.server.asked.add((repository, module))
        status = self.server.answers[repository]
        status = status(module, kind) if callable(status) else status
        if status == 303:
            return self.answer(303, {'Location': f'{self.server.base}/central/{path}'})
        if status == 200 and kind == 'pom':
            return self.answer(200, body=(f'<project><modelVersion>4.0.0</modelVersion><groupId>{".".join(folders)}</groupId>'
                                          f'<artifactId>{module}</artifactId><version>1.0</version></project>').encode())
        if status == 200 and kind == 'jar':
            return self.answer(200, body=self.server.jar)
        # 限流和停机时带上很长的 Retry-After：安装脚本的探测不能跟着等。
        return self.answer(404 if status == 200 else status, {'Retry-After': '3600'} if status in (429, 503) else {})

    def answer(self, status, headers=None, body=b''):
        self.send_response(status)
        for name, value in ((headers or {}) | {'Content-Length': str(len(body))}).items():
            self.send_header(name, value)
        self.end_headers()
        if self.command == 'GET':
            self.wfile.write(body)


def gradle_executable():
    """wrapper 锁定的那个版本。CI 里前面的步骤已经下载好；没有时让 wrapper 下载一次。"""
    properties = (ROOT / 'gradle' / 'wrapper' / 'gradle-wrapper.properties').read_text(encoding='utf-8')
    version = re.search(r'/gradle-([\d.]+)-', properties).group(1)
    home = Path(os.environ.get('GRADLE_USER_HOME') or Path.home() / '.gradle')
    pattern = f'wrapper/dists/gradle-{version}-*/*/gradle-{version}/bin/gradle'
    if not any(home.glob(pattern)):
        subprocess.run(['bash', str(ROOT / 'gradlew'), '--version'], cwd=ROOT, check=True, capture_output=True)
    return str(next(home.glob(pattern)))


class MavenMirrorTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        work = Path(tempfile.mkdtemp(prefix='maven-mirror-'))
        cls.addClassCleanup(shutil.rmtree, work, ignore_errors=True)
        cls.server = FakeRepositories()
        cls.addClassCleanup(cls.server.close)
        cls.mirror = f'{cls.server.base}/mirror/'
        home = work / 'home'
        cls.folders = {'root': work / 'project', 'nested': work / 'project' / 'nested'}
        for folder in (home, cls.folders['nested']):
            folder.mkdir(parents=True)
        for name, folder in cls.folders.items():
            (folder / 'settings.gradle').write_text(SETTINGS[name].replace('BASE', cls.server.base))
        (home / 'gradle.properties').write_text('org.gradle.jvmargs=-Xmx256m\norg.gradle.daemon.idletimeout=60000\n')
        cls.installed = home / 'init.d' / 'maven-central-mirror.init.gradle'
        # 去掉会影响结果的变量；带着 *_proxy 的话，探测本机假仓库的 curl 会绕出去。
        cls.environment = {key: value for key, value in os.environ.items()
                           if key not in ('GRADLE_OPTS', 'JAVA_OPTS', 'MAVEN_CENTRAL_MIRROR')
                           and not key.lower().endswith('_proxy')} | {'GRADLE_USER_HOME': str(home)}
        cls.command = [gradle_executable(), '--console=plain', f'-Dmaven.repo.local={work / "m2"}',
                       f'-Dorg.gradle.internal.plugins.portal.url.override={cls.server.base}/portal/',
                       '-Dorg.gradle.internal.repository.max.tentatives=2',
                       '-Dorg.gradle.internal.repository.initial.backoff=10']
        cls.addClassCleanup(subprocess.run, [cls.command[0], '--stop'], env=cls.environment, capture_output=True)

    def install(self, mirror):
        return subprocess.run(['bash', str(INSTALLER)], env=self.environment | {'MAVEN_CENTRAL_MIRROR': mirror},
                              capture_output=True, text=True, timeout=120)

    def install_mirror(self):
        self.server.answers = HEALTHY
        done = self.install(self.mirror)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        self.assertTrue(self.installed.exists(), done.stdout + done.stderr)

    def fetch(self, group, **answers):
        """跑一次构建。每次用一个新的 group，不会吃到上一次的缓存。answers 的值是状态码，或者按（模块，后缀）给状态码的函数。"""
        for name, folder in self.folders.items():
            text = BUILD.replace('BASE', self.server.base).replace('GROUP', group).replace('NAME', name)
            (folder / 'build.gradle').write_text(text)
        self.server.answers = HEALTHY | answers
        self.server.asked.clear()
        done = subprocess.run([*self.command, 'fetch'], cwd=self.folders['root'], env=self.environment,
                              capture_output=True, text=True, timeout=180)
        return done.returncode, done.stdout + done.stderr

    def assert_fetched(self, result):
        code, output = result
        self.assertEqual(code, 0, output)
        for name in self.folders:
            self.assertIn(f'{name} pulled 3', output)

    def asked(self, repository):
        return {module for name, module in self.server.asked if name == repository}

    def modules(self, group):
        """一次构建要的全部模块：插件标记、构建脚本的依赖、三个普通依赖，内外两个构建各一套。"""
        return {module for name in self.folders
                for module in (f'{group}.{name}{MARKER}', f'{name}-classpath', f'{name}-1', f'{name}-2', f'{name}-3')}

    def test_without_the_mirror_a_rate_limited_central_breaks_the_build(self):
        """装镜像之前的样子。这一条不失败，下面几条就什么也证明不了。"""
        self.assertEqual(self.install('off').returncode, 0)
        code, output = self.fetch('limited.off', central=429)
        self.assertNotEqual(code, 0, output)
        self.assertIn('Received status code 429', output)

    def test_central_is_never_asked_while_the_mirror_works(self):
        """依赖、构建插件、构建脚本的依赖、被引入的构建，都不向 Central 要文件；插件门户什么都转去 Central 时也一样。"""
        self.install_mirror()
        self.assert_fetched(self.fetch('limited.on', central=429, portal=303))
        self.assertEqual(self.asked('central'), set())
        self.assertEqual(self.asked('mirror'), self.modules('limited.on'))

    def test_what_the_mirror_lacks_comes_from_central(self):
        self.install_mirror()
        lacking = {'root-2', 'nested-classpath'}
        self.assert_fetched(self.fetch('lacking.some', mirror=lambda module, _: 404 if module in lacking else 200))
        self.assertEqual(self.asked('central'), lacking)
        self.assert_fetched(self.fetch('lacking.all', mirror=403))
        self.assertEqual(self.asked('central'), {module for module in self.modules('lacking.all') if not module.endswith(MARKER)})

    def test_a_jar_only_comes_from_the_repository_that_gave_the_pom(self):
        """镜像因此要排在 Central 前面。反过来也是已知边界：镜像有 POM 却没有 jar 时，构建失败。"""
        self.install_mirror()
        code, output = self.fetch('torn', mirror=lambda *asked: 404 if asked == ('root-1', 'jar') else 200)
        self.assertNotEqual(code, 0, output)
        self.assertEqual(self.asked('central'), set())

    def test_a_mirror_that_breaks_later_fails_the_build_and_the_rerun_goes_around_it(self):
        for status in (429, 503):
            with self.subTest(status=status):
                self.install_mirror()
                code, output = self.fetch(f'broken.s{status}', mirror=status)
                self.assertNotEqual(code, 0, output)
                self.assertEqual(len(self.asked('mirror')), 1, '第一个依赖重试完就该失败，不能一个一个接着等')
                # 重跑：镜像还坏着，探测不通，装过的也要撤掉。
                done = self.install(self.mirror)
                self.assertEqual(done.returncode, 0, done.stderr)
                self.assertIn('::warning::', done.stdout)
                self.assertFalse(self.installed.exists())
                self.assert_fetched(self.fetch(f'broken.s{status}.rerun', mirror=status))

    def test_off_removes_the_mirror_and_a_bad_address_is_an_error(self):
        self.install_mirror()
        self.assertEqual(self.install('off').returncode, 0)
        self.assertFalse(self.installed.exists())
        for mirror in ('maven.example.com/', 'https://maven.example.com', "https://maven.example.com/'/", 'http://maven.example.com/'):
            with self.subTest(mirror=mirror):
                self.assertEqual(self.install(mirror).returncode, 1)
                self.assertFalse(self.installed.exists())


if __name__ == '__main__':
    unittest.main()
