"""ops/compose/services/compose.yaml 的检查：9 个服务与 8 份灰度实例齐全、必填项没有缺省、没有写死的地址与环境名、健康检查与容器限制。

大部分只读文件；入口守卫取出来用本机的 sh 真跑；装了 Docker Compose 的机器（CI 的执行器有）再用 docker compose config 核对插值。
不起任何容器。
"""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / 'scripts'))
from render_nacos import yaml_json

COMPOSE = OPS / 'compose' / 'services' / 'compose.yaml'
OVERLAY = OPS / 'compose' / 'services' / 'compose.monitoring.yaml'

# 服务名 → 健康检查打的端口。gateway 的主端口是明文的浏览器入口，打独立的管理端口；其余打主端口。
HEALTH_PORTS = {
    'gateway': 17100, 'user': 7500, 'message': 7400, 'report': 7600, 'mcp': 7700,
    'ai': 7300, 'ai-agent': 7310, 'ai-memory': 7301, 'rag': 7200,
}
REQUIRED_SETTINGS = ('FLEET_IMAGE_REGISTRY', 'FLEET_IMAGE_TAG', 'FLEET_SERVICE_ENV_DIR',
                     'FLEET_IDENTITY_ROOT', 'FLEET_EXTRA_CA_FILE')
START_COMMAND = 'exec java -jar application.jar'
# 灰度实例：网关按规则选路，自己没有；其余 8 个各有一份，缺省不起。
CANARIES = {name + '-canary' for name in HEALTH_PORTS if name != 'gateway'}


def compose_services():
    return yaml_json(COMPOSE.read_text(encoding='utf-8'))['services']


def service_of(name):
    return name.removesuffix('-canary')


def variable_of(name):
    return 'FLEET_' + name.upper().replace('-', '_') + '_IMAGE'


def compose_available():
    if not shutil.which('docker'):
        return False
    return subprocess.run(['docker', 'compose', 'version'], capture_output=True).returncode == 0


class ServicesComposeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        lines = COMPOSE.read_text(encoding='utf-8').splitlines()
        cls.code = '\n'.join(line for line in lines if not line.lstrip().startswith('#'))
        cls.services = compose_services()

    def test_all_nine_services_and_their_canaries_are_present(self):
        self.assertEqual(set(self.services), set(HEALTH_PORTS) | CANARIES)

    def test_a_canary_is_the_same_service_in_canary_form_and_only_starts_when_asked_for(self):
        for name, service in self.services.items():
            canary = name in CANARIES
            # 归到一个 profile 下，docker compose up 不会顺带把它起起来。
            self.assertEqual(service.get('profiles'), ['canary'] if canary else None, name)
            self.assertEqual(service['environment']['APP_ENV'], 'prod,canary' if canary else 'prod', name)
        for name in sorted(CANARIES):
            stable, canary = (dict(self.services[key], environment=dict(self.services[key]['environment']))
                              for key in (service_of(name), name))
            for service in (stable, canary):
                service.pop('image')
                service['environment'].pop('APP_ENV')
            canary.pop('profiles')
            self.assertEqual(canary, stable, name)

    def test_required_settings_fail_when_missing(self):
        for name in REQUIRED_SETTINGS:
            operators = re.findall(r'\$\{' + name + r'(\W{0,2})', self.code)
            self.assertTrue(operators, name)
            self.assertEqual(set(operators), {':?'}, name)

    def test_every_other_setting_has_a_default(self):
        # 前面多一个 $ 的是容器里的 shell 变量，不归 Compose 插值。
        used = re.findall(r'(?<!\$)\$\{([A-Z0-9_]+)(\W{0,2})', self.code)
        optional = [(name, operator) for name, operator in used if name not in REQUIRED_SETTINGS]
        self.assertTrue(optional)
        for name, operator in optional:
            self.assertTrue(name.startswith('FLEET_'), name)
            self.assertEqual(operator, ':-', name)

    def test_no_address_environment_name_or_credential_is_hard_coded(self):
        self.assertNotRegex(self.code, r'\b\d{1,3}(?:\.\d{1,3}){3}\b')
        self.assertNotRegex(self.code, r'github-[a-z]')
        self.assertEqual(set(re.findall(r'https?://([^:/"]+)', self.code)), {'localhost'})
        for name, service in self.services.items():
            # Nacos 引导与各服务的私有值只从 env_file 来，写在这里会盖掉它。
            given = [key for key in service['environment'] if key.startswith(('GITHUB_', 'AI_'))]
            self.assertEqual(given, [], name)

    def test_images_share_a_prefix_and_can_be_pinned_one_by_one(self):
        for name in HEALTH_PORTS:
            expected = (r'\$\{' + variable_of(name) + r':-\$\{FLEET_IMAGE_REGISTRY:\?[^{}]+\}/'
                        + re.escape(name) + r':\$\{FLEET_IMAGE_TAG:\?[^{}]+\}\}')
            self.assertRegex(self.services[name]['image'], '^' + expected + '$')

    def test_a_canary_without_an_image_cannot_start_as_the_normal_version(self):
        # 用 :? 不行：Compose 对没启用的服务也做插值，不用灰度的人会被它拦住。缺省写成一个拉不到的名字，报错里看得出要给哪个变量。
        for name in CANARIES:
            self.assertEqual(self.services[name]['image'],
                             '${' + variable_of(name) + ':-image.invalid/' + variable_of(name).lower() + '-is-not-set}')

    def test_each_service_reads_the_common_file_and_only_its_own(self):
        for name, service in self.services.items():
            files = [re.sub(r'^\$\{FLEET_SERVICE_ENV_DIR:\?[^{}]+\}/', '', path) for path in service['env_file']]
            self.assertEqual(files, ['common.env', service_of(name) + '.env'])

    def test_health_checks_use_https_on_the_readiness_path(self):
        for name, service in self.services.items():
            check = service['healthcheck']
            self.assertEqual(check['test'][:2], ['CMD', 'curl'], name)
            self.assertEqual(check['test'][-1],
                             'https://localhost:%d/actuator/health/readiness' % HEALTH_PORTS[service_of(name)])
            # 没有 -f，403 和 503 也会被当成健康。
            self.assertRegex(check['test'][2], r'^-[a-zA-Z]*f', name)
            self.assertTrue(check['start_period'], name)

    def test_gateway_management_port_is_the_one_in_the_nacos_template(self):
        template = yaml_json((OPS / 'nacos' / 'DEFAULT_GROUP' / 'gateway-spring.yaml').read_text(encoding='utf-8'))
        self.assertEqual(template['management']['server']['port'], HEALTH_PORTS['gateway'])

    def test_containers_are_restricted_and_bounded(self):
        for name, service in self.services.items():
            self.assertIs(service['read_only'], True, name)
            self.assertEqual(service['cap_drop'], ['ALL'], name)
            self.assertIn('no-new-privileges:true', service['security_opt'], name)
            self.assertNotIn('privileged', service, name)
            self.assertTrue(service['mem_limit'], name)
            self.assertEqual(service['restart'], 'unless-stopped', name)

    def test_tmp_is_a_bounded_tmpfs_that_allows_native_libraries(self):
        for name, service in self.services.items():
            self.assertEqual(len(service['tmpfs']), 1, name)
            target, _, options = service['tmpfs'][0].partition(':')
            self.assertEqual(target, '/tmp', name)
            self.assertIn('exec', options.split(','), name)
            self.assertIn('size=', options, name)

    def test_client_files_go_to_tmp_and_cannot_fill_it(self):
        for name, service in self.services.items():
            options = service['environment']['JAVA_TOOL_OPTIONS'].split()
            # 根文件系统只读，客户端缺省写的家目录不可写；它们的滚动日志按缺省上限会超过内存盘的大小。
            for option in ('-Duser.home=/tmp', '-DJM.LOG.FILE.SIZE=2MB', '-DJM.LOG.RETAIN.COUNT=1',
                           '-Drocketmq.log.file.maxIndex=1'):
                self.assertIn(option, options, name)

    def test_heap_follows_the_memory_limit_and_running_out_of_it_ends_the_process(self):
        for name, service in self.services.items():
            options = service['environment']['JAVA_TOOL_OPTIONS'].split()
            self.assertIn('-XX:MaxRAMPercentage=50.0', options, name)
            self.assertIn('-XX:+ExitOnOutOfMemoryError', options, name)

    def test_only_the_identity_directory_is_a_writable_mount(self):
        for name, service in self.services.items():
            mounts = {mount['target']: mount for mount in service['volumes']}
            self.assertEqual(set(mounts), {'/identity', '/certificates/fleet-extra-ca.crt'}, name)
            self.assertFalse(mounts['/identity'].get('read_only', False), name)
            self.assertIs(mounts['/certificates/fleet-extra-ca.crt']['read_only'], True, name)
            for mount in mounts.values():
                # 路径写错时要报错，不能让 Docker 在宿主机上建一个空目录。
                self.assertIs(mount['bind']['create_host_path'], False, name)
            self.assertEqual(service['environment']['FLEET_SECURITY_IDENTITY_DIRECTORY'], '/identity', name)
            self.assertEqual(service['environment']['USE_SYSTEM_CA_CERTS'], '1', name)

    def test_only_the_gateway_entrance_is_published(self):
        published = {name: service['ports'] for name, service in self.services.items() if 'ports' in service}
        self.assertEqual(set(published), {'gateway'})
        self.assertEqual(len(published['gateway']), 1)
        self.assertTrue(published['gateway'][0].endswith(':7100'))

    def test_dubbo_port_is_fixed(self):
        for name, service in self.services.items():
            self.assertEqual(service['environment']['DUBBO_PROTOCOL_PORT'], '20880', name)

    def test_start_order_begins_with_user_and_ends_with_the_gateway(self):
        needs = {name: self.services[name].get('depends_on', {}) for name in HEALTH_PORTS}
        for name, dependencies in needs.items():
            for dependency in dependencies.values():
                self.assertEqual(dependency['condition'], 'service_healthy', name)
        order = []
        while len(order) < len(needs):
            ready = sorted(name for name in needs if name not in order and set(needs[name]) <= set(order))
            self.assertTrue(ready, '启动顺序有环')
            order += ready
        self.assertEqual(order[0], 'user')
        self.assertEqual(order[-1], 'gateway')
        self.assertEqual(set(needs['gateway']), set(HEALTH_PORTS) - {'gateway'})


class MonitoringOverlayTests(unittest.TestCase):
    """compose.monitoring.yaml：带上它，服务才把日志、链路与指标交给同一台机器上的监控。"""

    @classmethod
    def setUpClass(cls):
        text = OVERLAY.read_text(encoding='utf-8')
        cls.code = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))
        cls.overlay = yaml_json(text)
        cls.services = cls.overlay['services']

    def options(self, name):
        return self.services[name]['environment']['JDK_JAVA_OPTIONS'].split()

    def test_every_instance_is_covered_and_nothing_is_replaced(self):
        plain = compose_services()
        self.assertEqual(set(self.services), set(plain))
        for name, service in self.services.items():
            self.assertEqual(set(service), {'environment', 'env_file', 'volumes'}, name)
            self.assertEqual(set(service['environment']) & set(plain[name]['environment']), set(), name)

    def test_the_tracing_options_are_those_of_the_chart(self):
        """图表里写着随环境变的三项（服务名、资源属性、地址）从环境变量来，其余同一套；网关另有成对的两项。"""
        helpers = (OPS / 'k8s/fleet/templates/_helpers.tpl').read_text(encoding='utf-8')
        body = helpers.partition('{{- define "fleet.otelOptions" -}}')[2].partition('{{- define')[0]
        common, gateway = (re.findall(r'"(-[^"%]+)"', part) for part in body.split('{{- if eq .name "gateway" -}}'))
        self.assertEqual((12, 2), (len(common), len(gateway)))
        for name in self.services:
            tracing = [option for option in self.options(name) if not option.startswith('-Dlogging.')]
            self.assertEqual(tracing, common + (gateway if name == 'gateway' else []), name)
            self.assertEqual(self.services[name]['environment']['OTEL_SERVICE_NAME'], service_of(name))

    def test_every_instance_logs_to_a_file_of_its_own_that_the_agent_reads(self):
        """两个进程写同一个文件，滚动时会互相盖掉。"""
        agent = yaml_json((OPS / 'observability/collector-agent.yaml').read_text(encoding='utf-8'))
        self.assertIn('${env:FLEET_LOG_DIR}/*.json', agent['receivers']['filelog/runtime']['include'])
        for name, service in self.services.items():
            self.assertEqual(service['environment']['LOGGING_FILE_NAME'], '/logs/%s.json' % name)
            self.assertEqual([option for option in self.options(name) if option.startswith('-Dlogging.')], [
                '-Dlogging.structured.format.file=ecs', '-Dlogging.logback.rollingpolicy.max-file-size=10MB',
                '-Dlogging.logback.rollingpolicy.max-history=3', '-Dlogging.logback.rollingpolicy.total-size-cap=40MB'], name)
            mount, = service['volumes']
            self.assertEqual((mount['type'], mount['target'], mount['bind']), ('bind', '/logs', {'create_host_path': False}), name)
            self.assertRegex(mount['source'], r'^\$\{FLEET_LOG_DIR:\?[^{}]+\}$')

    def test_the_address_and_the_token_only_come_from_service_env(self):
        for name, service in self.services.items():
            self.assertEqual([re.sub(r'^\$\{FLEET_SERVICE_ENV_DIR:\?[^{}]+\}/', '', path) for path in service['env_file']], ['monitoring.env'])
            self.assertEqual(set(service['environment']), {'JDK_JAVA_OPTIONS', 'OTEL_SERVICE_NAME', 'LOGGING_FILE_NAME'}, name)
        self.assertNotRegex(self.code, r'\b\d{1,3}(?:\.\d{1,3}){3}\b|github-[a-z]|https?://')

    def test_services_join_the_network_of_the_middleware(self):
        """管理端口不发布，Prometheus 在同一个网络里才抓得到。缺省的网络名就是 ../middleware 建的那个。"""
        middleware = yaml_json((OPS / 'compose/middleware/compose.yaml').read_text(encoding='utf-8'))
        project = re.fullmatch(r'\$\{MW_PROJECT:-([a-z-]+)\}', middleware['name']).group(1)
        self.assertEqual(self.overlay['networks'],
                         {'default': {'name': '${FLEET_MIDDLEWARE_NETWORK:-%s_default}' % project, 'external': True}})
        self.assertEqual(set(middleware['services']) & set(self.services), set(), '同一个网络里两个服务重名，就不知道问到的是谁')


class StartGuardTests(unittest.TestCase):
    """容器入口的守卫：把 Compose 的转义还原，启动命令换成 echo，用 sh 真跑。"""

    COMPLETE = {
        'GITHUB_NACOS_SERVER_ADDR': 'nacos.invalid:8848', 'GITHUB_NACOS_NAMESPACE': 'example',
        'GITHUB_NACOS_USERNAME': 'example-app', 'GITHUB_NACOS_PASSWORD': 'not-a-real-password',
        'FLEET_SECURITY_IDENTITY_BUNDLE_SHA256': 'ab' * 32,
    }

    @classmethod
    def setUpClass(cls):
        commands = {tuple(service['command']) for service in compose_services().values()}
        assert len(commands) == 1, '各服务应当用同一段入口'
        cls.command = commands.pop()

    def run_guard(self, **changes):
        shell, option, script = self.command
        self.assertEqual((shell, option), ('sh', '-c'))
        script = script.replace('$$', '$')
        self.assertEqual(script.rstrip().splitlines()[-1], START_COMMAND)
        environment = {**self.COMPLETE, 'PATH': os.environ['PATH'], **changes}
        environment = {key: value for key, value in environment.items() if value is not None}
        return subprocess.run([shell, option, script.replace(START_COMMAND, 'echo started')], env=environment,
                              capture_output=True, encoding='utf-8', errors='replace')

    def test_a_complete_environment_starts(self):
        result = self.run_guard()
        self.assertEqual((result.returncode, result.stdout), (0, 'started\n'), result.stderr)

    def test_missing_or_empty_bootstrap_value_is_named_and_never_printed(self):
        for name in self.COMPLETE:
            for value in (None, ''):
                result = self.run_guard(**{name: value})
                self.assertNotEqual(result.returncode, 0, name)
                self.assertNotIn('started', result.stdout, name)
                self.assertIn(name, result.stderr)
                self.assertNotIn(self.COMPLETE['GITHUB_NACOS_PASSWORD'], result.stdout + result.stderr)


@unittest.skipUnless(compose_available(), '这台机器没有 docker compose')
class ComposeInterpolationTests(unittest.TestCase):
    SETTINGS = {
        'FLEET_IMAGE_REGISTRY': 'registry.example/fleet', 'FLEET_IMAGE_TAG': 'check',
        'FLEET_IDENTITY_ROOT': '/srv/fleet/identity', 'FLEET_EXTRA_CA_FILE': '/srv/fleet/ca.pem',
    }

    def config(self, *options, files=(COMPOSE,), **changes):
        with tempfile.TemporaryDirectory() as directory:
            # service-env 的值要用单引号写：Compose 会对不加引号和双引号的值再做一次 $ 替换，还把 # 当注释。
            # 以前生成的文件里还有 APP_ENV，编排里写明的要压过它。
            Path(directory, 'common.env').write_text(
                "APP_ENV='test'\nGITHUB_NACOS_PASSWORD='a$b #c'\n", encoding='utf-8')
            Path(directory, 'monitoring.env').write_text('OTEL_EXPORTER_OTLP_ENDPOINT=http://collector.invalid:4318\n', encoding='utf-8')
            for name in HEALTH_PORTS:
                Path(directory, name + '.env').write_text("OWN_FILE='%s'\n" % name, encoding='utf-8')
            settings = {**self.SETTINGS, 'FLEET_SERVICE_ENV_DIR': directory, **changes}
            environment = {key: value for key, value in settings.items() if value is not None}
            environment.update(PATH=os.environ['PATH'], HOME=os.environ.get('HOME', directory))
            # --env-file 指到空文件，免得读到开发者放在编排旁边的 .env。
            return subprocess.run(
                ['docker', 'compose', '--env-file', os.devnull, *(word for file in files for word in ('--file', str(file))),
                 *options, 'config', '--format', 'json'],
                env=environment, capture_output=True, encoding='utf-8')

    def test_complete_settings_resolve(self):
        result = self.config()
        self.assertEqual(result.returncode, 0, result.stderr)
        services = json.loads(result.stdout)['services']
        self.assertEqual(set(services), set(HEALTH_PORTS))
        for name, service in services.items():
            self.assertEqual(service['image'], 'registry.example/fleet/%s:check' % name)
            self.assertEqual(service['environment']['APP_ENV'], 'prod')
            self.assertEqual(service['environment']['OWN_FILE'], name)
            # config 的输出还能再喂给 Compose，所以值里的 $ 写成 $$。
            self.assertEqual(service['environment']['GITHUB_NACOS_PASSWORD'].replace('$$', '$'), 'a$b #c')

    def test_canaries_resolve_when_their_profile_is_on(self):
        image = 'registry.example/fleet/message@sha256:' + 'c' * 64
        result = self.config('--profile', 'canary', FLEET_MESSAGE_CANARY_IMAGE=image)
        self.assertEqual(result.returncode, 0, result.stderr)
        services = json.loads(result.stdout)['services']
        self.assertEqual(set(services), set(HEALTH_PORTS) | CANARIES)
        self.assertEqual(services['message-canary']['image'], image)
        self.assertEqual(services['message']['image'], 'registry.example/fleet/message:check')
        self.assertEqual(services['user-canary']['image'], 'image.invalid/fleet_user_canary_image-is-not-set')
        for name in CANARIES:
            self.assertEqual(services[name]['environment']['APP_ENV'], 'prod,canary')
            self.assertEqual(services[name]['environment']['OWN_FILE'], service_of(name))

    def test_the_monitoring_overlay_adds_to_the_same_services(self):
        result = self.config('--profile', 'canary', files=(COMPOSE, OVERLAY), FLEET_LOG_DIR='/srv/fleet/data/service-logs')
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)
        self.assertEqual(list(document['networks']), ['default'])
        network = document['networks']['default']
        self.assertEqual((network['name'], network['external']), ('fleet-mw_default', True))
        for name, service in document['services'].items():
            self.assertEqual([service['environment'][key] for key in ('OWN_FILE', 'OTEL_EXPORTER_OTLP_ENDPOINT', 'LOGGING_FILE_NAME')],
                             [service_of(name), 'http://collector.invalid:4318', '/logs/%s.json' % name])
            self.assertIn('-Duser.home=/tmp', service['environment']['JAVA_TOOL_OPTIONS'])
            self.assertEqual({mount['target'] for mount in service['volumes']}, {'/identity', '/certificates/fleet-extra-ca.crt', '/logs'})
        missing = self.config(files=(COMPOSE, OVERLAY))
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn('FLEET_LOG_DIR', missing.stderr)

    def test_each_required_setting_is_named_when_missing(self):
        for name in REQUIRED_SETTINGS:
            result = self.config(**{name: None})
            self.assertNotEqual(result.returncode, 0, name)
            self.assertIn(name, result.stderr)

    def test_an_image_pinned_by_digest_replaces_prefix_and_tag(self):
        pinned = 'registry.example/other/user@sha256:' + 'a' * 64
        result = self.config(FLEET_USER_IMAGE=pinned)
        self.assertEqual(result.returncode, 0, result.stderr)
        services = json.loads(result.stdout)['services']
        self.assertEqual(services['user']['image'], pinned)
        self.assertEqual(services['report']['image'], 'registry.example/fleet/report:check')


if __name__ == '__main__':
    unittest.main()
