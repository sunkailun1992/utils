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
sys.path[:0] = [str(OPS / 'scripts'), str(OPS / 'compose' / 'middleware')]
import fleet_provision as provision
from render_nacos import yaml_json
from test_fleet_provision import ENGINE, GATEWAY, MONITORING, SERVER, WEB, certificate, compose_values

COMPOSE = OPS / 'compose' / 'services' / 'compose.yaml'
OVERLAY = OPS / 'compose' / 'services' / 'compose.monitoring.yaml'
ENGINE_OVERLAY = OPS / 'compose' / 'services' / 'compose.engine.yaml'
WEB_OVERLAY = OPS / 'compose' / 'services' / 'compose.web.yaml'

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

    def test_a_changed_configuration_recreates_whoever_reads_it_at_startup(self):
        """Nacos 的配置、挂进来的 CA 换了内容，Compose 都看不出来。安装程序把它们的指纹写进这个标签，变了就重建；自己起的留空，不受影响。"""
        engine = yaml_json(ENGINE_OVERLAY.read_text(encoding='utf-8'))['services']
        web = yaml_json(WEB_OVERLAY.read_text(encoding='utf-8'))['services']
        labelled = {name for services in (self.services, engine, web) for name, service in services.items()
                    if service.get('labels') == {'fleet.config-revision': '${FLEET_CONFIG_REVISION:-}'}}
        # 灰度实例也带着：不替人重建它，但看得出它用的是哪一份。OCR、入口与后台启动时不读这些，不用跟着重启。
        self.assertEqual(labelled, set(HEALTH_PORTS) | CANARIES | {'rag-engine', 'rag-engine-agent'})
        self.assertEqual({name for services in (engine, web) for name, service in services.items() if 'labels' in service},
                         {'rag-engine', 'rag-engine-agent'})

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


class EngineOverlayTests(unittest.TestCase):
    """compose.engine.yaml：带上它，同一台机器上才有 RAG 引擎、它的文字识别（OCR）与双向 TLS 入口。"""

    ENVOY, AGENT, OCR, CONFIG = 'rag-engine-envoy', 'rag-engine-agent', 'rag-ocr', 'rag-engine-config'

    @classmethod
    def setUpClass(cls):
        text = ENGINE_OVERLAY.read_text(encoding='utf-8')
        cls.code = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))
        cls.overlay = yaml_json(text)
        cls.services = cls.overlay['services']
        cls.middleware = yaml_json((OPS / 'compose/middleware/compose.yaml').read_text(encoding='utf-8'))['services']

    def volumes(self, name):
        """具名卷挂在哪里：{容器里的目录: (卷名, 选项)}。"""
        mounts = [volume.split(':') for volume in self.services[name].get('volumes', []) if isinstance(volume, str)]
        return {target: (volume, set(options[0].split(',')) if options else set()) for volume, target, *options in mounts}

    def binds(self, name):
        return {volume['target']: volume for volume in self.services[name].get('volumes', []) if isinstance(volume, dict)}

    def files(self, name):
        return [re.sub(r'^\$\{FLEET_SERVICE_ENV_DIR:\?[^{}]+\}/', '', path) for path in self.services[name].get('env_file', [])]

    def test_it_only_adds_containers_of_its_own(self):
        """带上监控时它们和中间件在同一个网络里，重名就不知道问到的是谁。"""
        self.assertEqual(set(self.services), {'rag-engine', self.ENVOY, self.AGENT, self.OCR, self.CONFIG})
        self.assertEqual(set(self.services) & (set(compose_services()) | set(self.middleware)), set())

    def test_the_engine_is_only_reached_through_its_entrance(self):
        """引擎听的是明文，绕过入口直接连它就没有身份核对。OCR 只有引擎用，也不需要连任何地方。"""
        self.assertEqual({name: service['ports'] for name, service in self.services.items() if 'ports' in service},
                         {self.ENVOY: ['${FLEET_RAG_ENGINE_PUBLISH:-18091}:8443']})
        networks = {name: set(service.get('networks', [])) for name, service in self.services.items()}
        self.assertEqual(networks, {self.CONFIG: set(), self.AGENT: {'rag-engine'}, self.OCR: {'rag-ocr'},
                                    'rag-engine': {'rag-engine', 'rag-ocr'}, self.ENVOY: {'rag-engine', 'default'}})
        self.assertEqual(self.services[self.CONFIG]['network_mode'], 'none')
        self.assertIs(self.overlay['networks']['rag-ocr']['internal'], True)

    def test_every_image_can_be_named_on_a_server_without_a_registry(self):
        """导入的镜像有的只剩标签，编排里写死带摘要的引用就用不上。每个容器都有一个变量能指过去；第三方的缺省照旧带摘要。"""
        for name, variable in (('rag-engine', 'ENGINE'), (self.CONFIG, 'ENGINE'), (self.OCR, 'OCR'),
                               (self.AGENT, 'ENGINE_AGENT'), (self.ENVOY, 'ENGINE_ENVOY')):
            image = self.services[name]['image']
            self.assertTrue(image.startswith('${FLEET_RAG_%s_IMAGE:-' % variable), name)
            if name in (self.AGENT, self.ENVOY):
                self.assertRegex(image, r':-[a-z/]+:[a-z0-9.-]+@sha256:[0-9a-f]{64}\}$', name)

    def test_rag_and_prometheus_look_for_it_where_it_is(self):
        for kind in ('linux', 'nas'):
            sample = (OPS / ('compose/middleware/hosts/%s.env.example' % kind)).read_text(encoding='utf-8')
            self.assertIn('\nMW_RAG_ENGINE_PORT=18091\n', sample, '两边的缺省端口要相同')
        scrape = (OPS / 'compose/middleware/init/observability/prometheus.yml').read_text(encoding='utf-8')
        self.assertIn('targets: ["%s:8443"]' % self.ENVOY, scrape)

    def test_containers_are_restricted_and_bounded(self):
        for name, service in self.services.items():
            self.assertIs(service['read_only'], True, name)
            self.assertEqual((service['cap_drop'], service['security_opt']), (['ALL'], ['no-new-privileges:true']), name)
            self.assertTrue(service['mem_limit'] and service['pids_limit'], name)
            self.assertEqual(service['restart'], 'no' if name == self.CONFIG else 'unless-stopped')
            # 入口的镜像没有外壳，check_engine.py 从外面核对它；一次性任务看退出码。
            self.assertEqual('healthcheck' in service, name not in (self.CONFIG, self.ENVOY), name)
            for mount in self.binds(name).values():
                self.assertEqual((mount['read_only'], mount['bind']), (True, {'create_host_path': False}), name)

    def test_each_container_reads_only_its_own_file(self):
        files = {name: self.files(name) for name in self.services}
        self.assertEqual(files, {'rag-engine': ['rag-engine.env'], self.OCR: ['rag-ocr.env'], self.AGENT: ['rag-engine-agent.env'],
                                 self.CONFIG: ['rag-engine-agent.env'], self.ENVOY: []})
        self.assertEqual({file for names in files.values() for file in names}, set(provision.GROUP_FILES['engine']))

    def test_addresses_and_secrets_only_come_from_service_env(self):
        """编排里写的会盖掉 env_file 里的，所以两边不能有同一个键；私有值与地址只在后一处。"""
        server = {**SERVER, **GATEWAY, **MONITORING, **ENGINE, **WEB, 'MW_RUSTFS_PORT': '18900', 'MW_PROFILES': 'all'}
        values = provision.build_environment('demo-a', {}, provision.derived_values('demo-a', server), {}, '0')[0]
        given = provision.compose_service_files('demo-a', values, certificate(b'root'))
        for name, service in self.services.items():
            written = set(service.get('environment', {}))
            for file in self.files(name):
                self.assertEqual(written & set(compose_values(given[file])), set(), name)
            self.assertEqual({key for key in written if re.search(r'KEY|PASSWORD|SECRET|TOKEN', key)}, set(), name)
        self.assertLessEqual(set(re.findall(r'\b\d{1,3}(?:\.\d{1,3}){3}\b', self.code)), {'127.0.0.1'})
        self.assertNotRegex(self.code, r'github-[a-z]')

    def test_the_agent_gets_what_it_needs_to_log_in(self):
        """它和中间件里的那几个代理是同一个程序，要的东西也一样：连哪里、信谁、按什么名字核对、自己的凭据。"""
        agent = self.services[self.AGENT]
        self.assertEqual(agent['image'], '${FLEET_RAG_ENGINE_AGENT_IMAGE:-%s}' % self.middleware['openbao-agent']['image'])
        given = set(agent['environment']) | {'BAO_ADDR', 'BAO_TLS_SERVER_NAME', 'RAG_ENGINE_TRUST_DOMAIN'}  # 后三个在 rag-engine-agent.env 里
        self.assertLessEqual({key for key in self.middleware['openbao-agent']['environment'] if key.startswith('BAO_')}, given)
        binds = self.binds(self.AGENT)
        self.assertEqual(set(binds), {'/openbao/agent/auth', agent['environment']['BAO_CACERT']})
        self.assertIn('FLEET_RAG_ENGINE_AGENT_DIR', binds['/openbao/agent/auth']['source'])
        self.assertIn('FLEET_TRUST_BUNDLE_FILE', binds[agent['environment']['BAO_CACERT']]['source'])

    def test_the_configuration_comes_with_the_engine_image(self):
        """入口与证书代理的配置由引擎镜像写进两个卷。Compose 看不出卷里的文件换了内容，换了引擎镜像要连它们一起重建。"""
        image = self.services['rag-engine']['image']
        self.assertEqual(self.services[self.CONFIG]['image'], image)
        # 另一种模式只在日志里记下本该拒绝的，并不拦。
        self.assertEqual(self.services[self.CONFIG]['environment'], {'RAG_ENGINE_TLS_MODE': 'strict'})
        written = self.volumes(self.CONFIG)
        folder = self.services[self.CONFIG]['command'][-1]
        for name, part, argument in ((self.ENVOY, 'envoy', '/etc/envoy/envoy.yaml'),
                                     (self.AGENT, 'openbao-agent', '-config=/openbao/agent/config/agent.hcl')):
            service = self.services[name]
            self.assertIn(argument, service['command'])
            volume, options = self.volumes(name)[argument.removeprefix('-config=').rpartition('/')[0]]
            # 入口的镜像自带一份 /etc/envoy：不写 nocopy，Docker 会先把它连同属主拷进空卷。写它的那一头也一样，两处都要。
            self.assertEqual((written[folder + '/' + part], options), ((volume, {'nocopy'}), {'ro', 'nocopy'}), name)
            self.assertEqual(service['environment']['FLEET_CONFIG_FROM'], image)

    def test_the_private_key_stays_in_memory(self):
        volume = self.overlay['volumes']['rag-engine-certs']
        self.assertEqual((volume['driver'], volume['driver_opts']['type']), ('local', 'tmpfs'))
        self.assertEqual({name: self.volumes(name)['/certs'] for name in (self.AGENT, self.ENVOY)},
                         {self.AGENT: ('rag-engine-certs', set()), self.ENVOY: ('rag-engine-certs', {'ro'})})
        # 证书代理以 100:1000 跑，私钥是 0640：入口靠主组读，有些 NAS 上附加组不管用。
        self.assertIn('uid=100,gid=1000,mode=0750', volume['driver_opts']['o'])
        self.assertEqual(self.services[self.ENVOY]['user'], '65532:1000')

    def test_the_entrance_waits_for_its_certificate_but_not_for_the_graph_store(self):
        """图库连不上时引擎一直不健康，检索与解析却还能用，不能把入口也挡住。"""
        needs = {name: {dependency: rule['condition'] for dependency, rule in service.get('depends_on', {}).items()}
                 for name, service in self.services.items()}
        self.assertEqual({name: rules for name, rules in needs.items() if rules}, {
            self.AGENT: {self.CONFIG: 'service_completed_successfully'},
            self.ENVOY: {self.AGENT: 'service_healthy', 'rag-engine': 'service_started'}})

    def test_the_engine_trusts_the_certificate_of_keycloak(self):
        engine = self.services['rag-engine']
        self.assertEqual(set(self.binds('rag-engine')), {engine['environment']['SSL_CERT_FILE']})
        self.assertIn('FLEET_EXTRA_CA_FILE', self.binds('rag-engine')[engine['environment']['SSL_CERT_FILE']]['source'])

    def test_whoever_connects_to_the_public_address_can_resolve_it(self):
        """对外地址是个只在这里指定的域名时，9 个服务靠 FLEET_EXTRA_HOST；引擎与证书代理连的是同一个地址。"""
        for name in ('rag-engine', self.AGENT):
            self.assertEqual(self.services[name]['extra_hosts'], compose_services()['rag']['extra_hosts'], name)


class WebOverlayTests(unittest.TestCase):
    """compose.web.yaml：带上它，浏览器只打开管理后台，登录与接口由它转给网关。"""

    @classmethod
    def setUpClass(cls):
        text = WEB_OVERLAY.read_text(encoding='utf-8')
        cls.code = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))
        cls.services = yaml_json(text)['services']
        cls.web = cls.services['admin-web']

    def test_it_adds_one_container_and_one_setting_of_the_gateway(self):
        """网关只有前面站着后台时才能信它转来的来源地址；不带这一份的，客户端自己写的 X-Forwarded-* 不能算数。"""
        self.assertEqual(set(self.services), {'admin-web', 'gateway'})
        middleware = yaml_json((OPS / 'compose/middleware/compose.yaml').read_text(encoding='utf-8'))['services']
        self.assertNotIn('admin-web', {**compose_services(), **middleware})
        self.assertEqual(self.services['gateway'], {'environment': {'SERVER_FORWARDHEADERSSTRATEGY': 'native'}})
        for file in (COMPOSE, OVERLAY, ENGINE_OVERLAY):
            self.assertNotIn('FORWARDHEADERS', file.read_text(encoding='utf-8'))

    def test_browsers_find_it_where_the_environment_file_says(self):
        self.assertEqual(self.web['ports'], ['${FLEET_WEB_PUBLISH:-443}:8443'])
        sample = (OPS / 'compose/middleware/hosts/linux.env.example').read_text(encoding='utf-8')
        self.assertIn('\nMW_WEB_PORT=443\n', sample, '两边的缺省端口要相同')

    def test_it_is_restricted_and_bounded(self):
        self.assertIs(self.web['read_only'], True)
        self.assertEqual((self.web['cap_drop'], self.web['security_opt'], self.web['restart']),
                         (['ALL'], ['no-new-privileges:true'], 'unless-stopped'))
        self.assertTrue(self.web['mem_limit'] and self.web['pids_limit'])
        target, _, options = self.web['tmpfs'][0].partition(':')
        self.assertEqual((1, '/tmp', True), (len(self.web['tmpfs']), target, 'size=' in options))
        # 健康检查在镜像里，这里另写一份，两边迟早不一样。
        self.assertNotIn('healthcheck', self.web)

    def test_it_can_read_the_certificate_the_middleware_made_for_it(self):
        """证书与私钥由 tls-init 放好，只给一个用户读。整个目录挂进去：换证书是换掉文件，挂单个文件看不见新的。"""
        script = (OPS / 'compose/middleware/init/tls/init.sh').read_text(encoding='utf-8')
        self.assertIn('\nWEB_OWNER=%s\n' % self.web['user'], script)
        mount, = self.web['volumes']
        self.assertEqual((mount['type'], mount['target'], mount['read_only'], mount['bind']),
                         ('bind', '/etc/nginx/tls', True, {'create_host_path': False}))
        self.assertRegex(mount['source'], r'^\$\{FLEET_WEB_TLS_DIR:\?[^{}]+\}$')

    def test_it_does_not_wait_for_the_gateway_to_be_healthy(self):
        """网关没好时页面照样打得开，接口回 502；反过来等它，一个服务起不来就连页面都没有。"""
        self.assertEqual(self.web['depends_on'], {'gateway': {'condition': 'service_started'}})

    def test_its_image_is_named_like_the_others(self):
        self.assertRegex(self.web['image'], r'^\$\{FLEET_ADMIN_WEB_IMAGE:-\$\{FLEET_IMAGE_REGISTRY:\?[^{}]+\}/admin-web:\$\{FLEET_IMAGE_TAG:\?[^{}]+\}\}$')
        self.assertNotRegex(self.code, r'\b\d{1,3}(?:\.\d{1,3}){3}\b|github-[a-z]|https?://')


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
            for name in (*HEALTH_PORTS, 'rag-engine', 'rag-ocr', 'rag-engine-agent'):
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

    def test_the_engine_overlay_adds_its_containers_with_or_without_monitoring(self):
        ours = {'FLEET_RAG_ENGINE_AGENT_DIR': '/srv/fleet/data/agents/rag-engine',
                'FLEET_TRUST_BUNDLE_FILE': '/srv/fleet/data/public/trust-bundle.pem'}
        added = set(yaml_json(ENGINE_OVERLAY.read_text(encoding='utf-8'))['services'])
        for files, network in (((COMPOSE, ENGINE_OVERLAY), 'fleet-services_default'), ((COMPOSE, ENGINE_OVERLAY, OVERLAY), 'fleet-mw_default')):
            result = self.config(files=files, FLEET_LOG_DIR='/srv/fleet/data/service-logs', FLEET_RAG_ENGINE_PUBLISH='28091', **ours)
            self.assertEqual(result.returncode, 0, result.stderr)
            document = json.loads(result.stdout)
            services = document['services']
            self.assertEqual(set(services), set(HEALTH_PORTS) | added)
            self.assertEqual(document['networks']['default']['name'], network)
            self.assertEqual(services['rag-engine']['image'], 'registry.example/fleet/rag-engine:check')
            self.assertEqual([port['published'] for port in services['rag-engine-envoy']['ports']], ['28091'])
            self.assertEqual({name: services[name]['environment'].get('OWN_FILE') for name in ('rag-engine', 'rag-ocr', 'rag-engine-agent')},
                             {name: name for name in ('rag-engine', 'rag-ocr', 'rag-engine-agent')})
        for name in ours:
            result = self.config(files=(COMPOSE, ENGINE_OVERLAY), **{**ours, name: None})
            self.assertNotEqual(result.returncode, 0, name)
            self.assertIn(name, result.stderr)

    def test_the_web_overlay_goes_with_every_other_one(self):
        ours = {'FLEET_WEB_TLS_DIR': '/srv/fleet/data/tls/web', 'FLEET_GATEWAY_PUBLISH': '127.0.0.1:7100'}
        others = {'FLEET_LOG_DIR': '/srv/fleet/data/service-logs', 'FLEET_RAG_ENGINE_AGENT_DIR': '/srv/fleet/data/agents/rag-engine',
                  'FLEET_TRUST_BUNDLE_FILE': '/srv/fleet/data/public/trust-bundle.pem'}
        engine = set(yaml_json(ENGINE_OVERLAY.read_text(encoding='utf-8'))['services'])
        for files, more in (((COMPOSE, WEB_OVERLAY), set()), ((COMPOSE, WEB_OVERLAY, ENGINE_OVERLAY, OVERLAY), engine)):
            result = self.config(files=files, **ours, **others)
            self.assertEqual(result.returncode, 0, result.stderr)
            services = json.loads(result.stdout)['services']
            self.assertEqual(set(services), set(HEALTH_PORTS) | {'admin-web'} | more)
            gateway, web = services['gateway'], services['admin-web']
            self.assertEqual((gateway['environment']['SERVER_FORWARDHEADERSSTRATEGY'], gateway['environment']['OWN_FILE']), ('native', 'gateway'))
            self.assertEqual([(port['host_ip'], port['published']) for port in gateway['ports']], [('127.0.0.1', '7100')])
            self.assertEqual((web['image'], [port['published'] for port in web['ports']]), ('registry.example/fleet/admin-web:check', ['443']))
        missing = self.config(files=(COMPOSE, WEB_OVERLAY), **{**ours, 'FLEET_WEB_TLS_DIR': None})
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn('FLEET_WEB_TLS_DIR', missing.stderr)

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
