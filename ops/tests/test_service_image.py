"""服务镜像的检查：ops/image/ 的 Dockerfile 与核对脚本，以及构建和发布镜像的可复用工作流。

Dockerfile 与工作流按文本核对；其中的脚本（核对 agent 文件、检查输入、组装构建上下文、核对镜像）取出来用假文件真跑。
不需要 Docker，不联网。
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / 'scripts'))
from render_nacos import yaml_json

DOCKERFILE = OPS / 'image' / 'Dockerfile'
CHECK_IMAGE = OPS / 'image' / 'check_image.sh'
WORKFLOW = OPS.parent / '.github' / 'workflows' / 'service-image.yml'


def dockerfile_instructions():
    """去掉注释、接上续行，返回 [(指令, 参数)]。"""
    lines = DOCKERFILE.read_text(encoding='utf-8').splitlines()
    code = '\n'.join(line for line in lines if not line.lstrip().startswith('#'))
    joined = re.sub(r'\\\n\s*', '', code)
    return [tuple(line.split(None, 1)) for line in joined.splitlines() if line.strip()]


def agent_file_check():
    """第一阶段里核对 agent 文件并改名的那段脚本。"""
    return next(value for name, value in dockerfile_instructions() if name == 'RUN' and 'SHA256SUMS' in value)


class DockerfileTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        instructions = dockerfile_instructions()
        starts = [index for index, (name, _) in enumerate(instructions) if name == 'FROM']
        assert len(starts) == 2, '应当恰好两个阶段'
        cls.header = instructions[:starts[0]]
        cls.unpack = instructions[starts[0]:starts[1]]
        cls.final = instructions[starts[1]:]

    def test_base_image_is_pinned_once_and_can_be_replaced(self):
        (name, value), = self.header
        self.assertEqual(name, 'ARG')
        pinned = re.fullmatch(r'BASE_IMAGE=eclipse-temurin:21-jre-noble@sha256:([0-9a-f]{64})', value)
        self.assertIsNotNone(pinned, value)
        self.assertNotEqual(set(pinned.group(1)), {'0'}, '基础镜像的摘要还没填')
        # 第一阶段用构建机自己的架构，两个阶段都跟着 BASE_IMAGE 换。
        self.assertEqual(self.unpack[0][1], '--platform=$BUILDPLATFORM ${BASE_IMAGE} AS unpack')
        self.assertEqual(self.final[0][1], '${BASE_IMAGE}')

    def test_final_stage_only_copies_from_the_first(self):
        # 没有 RUN：出 arm64 镜像不用模拟器。没有 ENTRYPOINT：保留基础镜像的入口脚本。没有 ENV：运行时的值都由部署方给。
        self.assertEqual({name for name, _ in self.final}, {'FROM', 'WORKDIR', 'COPY', 'USER', 'CMD'})
        for name, value in self.final:
            if name == 'COPY':
                self.assertTrue(value.startswith('--from=unpack '), value)

    def test_layers_go_from_rarely_to_often_changed(self):
        copies = [value.split()[1:] for name, value in self.final if name == 'COPY']
        self.assertEqual(copies, [
            ['/unpack/agent/', '/opt/otel/'],
            ['/unpack/extracted/dependencies/', './'],
            ['/unpack/extracted/spring-boot-loader/', './'],
            ['/unpack/extracted/snapshot-dependencies/', './'],
            ['/unpack/extracted/application/', './'],
        ])

    def test_runs_the_extracted_jar_as_a_numeric_non_root_user(self):
        final = dict(self.final)
        self.assertEqual(final['WORKDIR'], '/application')
        self.assertEqual(final['USER'], '10001:10001')
        self.assertEqual(json.loads(final['CMD']), ['java', '-jar', 'application.jar'])

    def test_no_environment_address_or_credential(self):
        code = '\n'.join(' '.join(instruction) for instruction in dockerfile_instructions())
        self.assertNotRegex(code, r'APP_ENV|SPRING_|GITHUB_|FLEET_|https?://|\b\d{1,3}(?:\.\d{1,3}){3}\b')

    def test_official_agent_digest_is_the_one_in_the_agent_build(self):
        build = (OPS / 'observability' / 'agent-extension' / 'build.gradle').read_text(encoding='utf-8')
        pinned = dict(value.split('=', 1) for name, value in self.unpack if name == 'ARG')['OTEL_AGENT_SHA256']
        self.assertEqual(re.findall(r'"([0-9a-f]{64})"', build), [pinned])

    def test_agent_files_are_where_the_chart_looks_for_them(self):
        installed = re.findall(r'\.\./agent/(\S+\.jar)', agent_file_check())
        templates = ''.join(path.read_text(encoding='utf-8')
                            for path in (OPS / 'k8s' / 'fleet' / 'templates').glob('*.*'))
        self.assertEqual(set(re.findall(r'/opt/otel/([\w.-]+\.jar)', templates)), set(installed))


@unittest.skipUnless(sys.platform == 'linux', '用到 GNU 的 sha256sum 与 install')
class AgentFileCheckTests(unittest.TestCase):
    AGENT, EXTENSION = 'opentelemetry-javaagent-9.9.9.jar', 'fleet-privacy-extension-9.9.9.jar'

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.otel = self.root / 'otel'
        self.otel.mkdir()
        (self.otel / self.AGENT).write_bytes(b'official agent')
        (self.otel / self.EXTENSION).write_bytes(b'privacy extension')
        self.list_jars()

    def list_jars(self):
        """与 agent-extension 的 runtimeChecksums 任务写的格式相同。"""
        rows = ['%s  %s\n' % (hashlib.sha256(jar.read_bytes()).hexdigest(), jar.name)
                for jar in sorted(self.otel.glob('*.jar'))]
        (self.otel / 'SHA256SUMS').write_text(''.join(rows), encoding='utf-8')

    def accepted(self):
        environment = {'PATH': os.environ['PATH'], 'OTEL_AGENT_SHA256': hashlib.sha256(b'official agent').hexdigest()}
        return subprocess.run(['sh', '-c', agent_file_check()], cwd=self.root, env=environment,
                              capture_output=True).returncode == 0

    def test_expected_files_are_kept_under_names_without_a_version(self):
        self.assertTrue(self.accepted())
        kept = {path.name: path.read_bytes() for path in (self.root / 'agent').iterdir()}
        self.assertEqual(kept, {'opentelemetry-javaagent.jar': b'official agent',
                                'fleet-privacy-extension.jar': b'privacy extension'})

    def test_a_file_changed_after_it_was_listed_is_rejected(self):
        (self.otel / self.EXTENSION).write_bytes(b'tampered')
        self.assertFalse(self.accepted())

    def test_a_jar_that_is_not_listed_is_rejected(self):
        (self.otel / 'other.jar').write_bytes(b'other')
        self.assertFalse(self.accepted())

    def test_an_agent_other_than_the_official_one_is_rejected(self):
        (self.otel / self.AGENT).write_bytes(b'another agent')
        self.list_jars()
        self.assertFalse(self.accepted())

    def test_two_versions_of_the_extension_are_rejected(self):
        (self.otel / 'fleet-privacy-extension-9.9.8.jar').write_bytes(b'older')
        self.list_jars()
        self.assertFalse(self.accepted())


class WorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = yaml_json(WORKFLOW.read_text(encoding='utf-8'))
        cls.jobs = cls.workflow['jobs']

    def step(self, job, name):
        return next(step for step in self.jobs[job]['steps'] if step['name'] == name)

    def test_interface_is_the_one_the_service_repositories_call(self):
        # YAML 1.1 把键 on 读成布尔值 true。
        call = self.workflow['true']['workflow_call']
        self.assertEqual({name: value['type'] for name, value in call['inputs'].items()},
                         {'service': 'string', 'utils-ref': 'string', 'rpc-api-ref': 'string', 'push': 'boolean'})
        self.assertIs(call['inputs']['push']['default'], False)
        self.assertEqual(set(call['outputs']), {'digest'})

    def test_actions_are_pinned_to_commits(self):
        used = [step['uses'] for job in self.jobs.values() for step in job['steps'] if 'uses' in step]
        self.assertTrue(used)
        for action in used:
            self.assertRegex(action, r'^[\w.-]+/[\w./-]+@[0-9a-f]{40}$')

    def test_checkouts_are_locked_and_leave_no_credentials(self):
        locked = {'utils': '${{ inputs.utils-ref }}', 'rpc-api': '${{ inputs.rpc-api-ref }}'}
        checkouts = [step['with'] for job in self.jobs.values() for step in job['steps']
                     if step.get('uses', '').startswith('actions/checkout@')]
        for checkout in checkouts:
            self.assertIs(checkout['persist-credentials'], False)
            if 'repository' in checkout:
                owner, _, name = checkout['repository'].partition('/')
                self.assertEqual(owner, '${{ github.repository_owner }}')
                self.assertEqual(checkout['ref'], locked[name])

    def test_only_the_publish_job_can_write_and_it_runs_no_caller_code(self):
        self.assertEqual(self.workflow['permissions'], {'contents': 'read'})
        writers = {name for name, job in self.jobs.items() if 'write' in job.get('permissions', {}).values()}
        self.assertEqual(writers, {'publish'})
        for step in self.jobs['publish']['steps']:
            self.assertNotIn('gradlew', step.get('run', ''))
            if step.get('uses', '').startswith('actions/checkout@'):
                self.assertTrue(step['with']['repository'].endswith('/utils'))

    def test_every_run_checks_the_image_and_only_a_push_publishes_it(self):
        self.assertNotIn('if', self.jobs['verify'])
        self.assertIn('ops/image/check_image.sh', self.step('verify', 'Check image')['run'])
        self.assertEqual(self.jobs['publish']['if'], 'inputs.push')
        self.assertIn('verify', self.jobs['publish']['needs'])

    def test_published_image_has_both_platforms_a_bill_of_materials_and_signed_provenance(self):
        build = self.step('publish', 'Build and push both platforms')
        self.assertEqual(build['with']['platforms'], 'linux/amd64,linux/arm64')
        self.assertIs(build['with']['sbom'], True)
        self.assertEqual(build['with']['provenance'], 'mode=max')
        self.assertIn('push=true', build['with']['outputs'].split(','))
        # 两项缺一，没变的层就会换摘要：前者给时间，后者真正去改层里的文件时间。
        self.assertTrue(int(build['env']['SOURCE_DATE_EPOCH']))
        self.assertIn('rewrite-timestamp=true', build['with']['outputs'].split(','))
        attest = self.step('publish', 'Attest provenance')['with']
        self.assertEqual(attest['subject-digest'], '${{ steps.build.outputs.digest }}')
        self.assertIs(attest['push-to-registry'], True)

    def test_check_inputs_script(self):
        script = self.step('package', 'Check inputs')['run']
        commit = 'c0' * 20
        for service, utils_ref, rpc_api_ref, accepted in (
                ('user', commit, commit, True),
                ('report', commit, commit, False),
                ('user', 'main', commit, False),
                ('user', commit, commit[:12], False)):
            result = run_step(script, None, GITHUB_REPOSITORY='example/user', SERVICE=service,
                              UTILS_REF=utils_ref, RPC_API_REF=rpc_api_ref)
            self.assertEqual(result.returncode == 0, accepted, (service, utils_ref, rpc_api_ref))

    def test_assemble_context_script(self):
        script = self.step('package', 'Assemble image context')['run']
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            libs = root / 'service' / 'build' / 'libs'
            libs.mkdir(parents=True)
            write_jar(libs / 'user.jar', '1.8.0')
            write_jar(libs / 'user-plain.jar', '0.0.0')
            runtime = root / 'utils' / 'ops' / 'observability' / 'agent-extension' / 'build' / 'runtime'
            runtime.mkdir(parents=True)
            names = {'opentelemetry-javaagent-9.9.9.jar', 'fleet-privacy-extension-9.9.9.jar', 'SHA256SUMS'}
            for name in names:
                (runtime / name).write_text(name, encoding='utf-8')
            output = root / 'output'

            result = run_step(script, root, SERVICE='user', GITHUB_OUTPUT=str(output))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(output.read_text(encoding='utf-8'), 'version=1.8.0\n')
            context = root / 'image-context'
            self.assertEqual((context / 'application.jar').read_bytes(), (libs / 'user.jar').read_bytes())
            self.assertEqual({path.name for path in (context / 'otel').iterdir()}, names)

            write_jar(libs / 'user.jar', None)
            self.assertNotEqual(run_step(script, root, SERVICE='user', GITHUB_OUTPUT=str(output)).returncode, 0)


def run_step(script, directory, **environment):
    """与 GitHub 执行器的 shell: bash 用同样的选项。"""
    return subprocess.run(['bash', '--noprofile', '--norc', '-eo', 'pipefail', '-c', script], cwd=directory,
                          env={'PATH': os.environ['PATH'], **environment}, capture_output=True, encoding='utf-8')


def write_jar(path, version):
    lines = ['Manifest-Version: 1.0'] + (['Implementation-Version: ' + version] if version else [])
    with zipfile.ZipFile(path, 'w') as jar:
        jar.writestr('META-INF/MANIFEST.MF', '\r\n'.join(lines) + '\r\n\r\n')


# 按 $FAKE 目录里的文件回答，并把每次调用记进 calls。
FAKE_DOCKER = r'''#!/bin/sh
echo "$*" >> "$FAKE/calls"
case "$1 $2" in
  "image inspect") cat "$FAKE/config" ;;
  "run --rm") exit "$(cat "$FAKE/trust")" ;;
  "run --detach") echo started ;;
  "inspect --format") case "$3" in *Running*) echo false ;; *) cat "$FAKE/state" ;; esac ;;
  "logs "*) cat "$FAKE/log" ;;
  "rm --force") ;;
  *) exit 99 ;;
esac
'''


@unittest.skipUnless(shutil.which('jq') and shutil.which('openssl'), '核对脚本要用 jq 与 openssl')
class CheckImageScriptTests(unittest.TestCase):
    CONFIG = {
        'User': '10001:10001', 'Entrypoint': ['/__cacert_entrypoint.sh'],
        'Cmd': ['java', '-jar', 'application.jar'], 'Env': ['PATH=/usr/bin', 'JAVA_HOME=/opt/java/openjdk'],
    }

    def check(self, config=None, trust='0', state='exited 1', log='APPLICATION FAILED TO START'):
        with tempfile.TemporaryDirectory() as directory:
            fake = Path(directory)
            answers = {'config': json.dumps({**self.CONFIG, **(config or {})}), 'trust': trust, 'state': state, 'log': log}
            for name, content in answers.items():
                (fake / name).write_text(content + '\n', encoding='utf-8')
            (fake / 'docker').write_text(FAKE_DOCKER, encoding='utf-8')
            (fake / 'docker').chmod(0o755)
            result = subprocess.run(['bash', str(CHECK_IMAGE), 'example/user:check'],
                                    env={'PATH': directory + os.pathsep + os.environ['PATH'], 'FAKE': directory},
                                    capture_output=True, encoding='utf-8')
            return result, (fake / 'calls').read_text(encoding='utf-8').splitlines()

    def assert_rejected(self, **answers):
        result, _ = self.check(**answers)
        self.assertEqual(result.returncode, 1, (answers, result.stderr))
        self.assertIn('镜像核对没通过', result.stderr)

    def test_a_good_image_passes_under_the_limits_of_a_real_deployment(self):
        result, calls = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)
        runs = [call for call in calls if call.startswith('run ')]
        self.assertEqual(len(runs), 2)
        for run in runs:
            for option in ('--read-only', '--tmpfs /tmp:exec,', '--cap-drop ALL', '--security-opt no-new-privileges'):
                self.assertIn(option, run)

    def test_a_wrong_configuration_is_rejected(self):
        for config in ({'User': ''}, {'User': '0:0'}, {'Entrypoint': None}, {'Cmd': ['java', '-jar', 'other.jar']},
                       {'Env': ['APP_ENV=prod']}, {'Env': ['JAVA_TOOL_OPTIONS=-Xmx1g']}):
            self.assert_rejected(config=config)

    def test_an_entrypoint_that_does_not_import_the_certificate_is_rejected(self):
        self.assert_rejected(trust='1')

    def test_the_application_is_started_without_a_nacos_to_reach(self):
        # 引导配置里带着 Nacos 的缺省地址：不盖掉的话，在连得到那台 Nacos 的机器上核对会真的起一个实例。
        _, calls = self.check()
        started, = [call for call in calls if call.startswith('run --detach')]
        self.assertIn(' --env GITHUB_NACOS_SERVER_ADDR=127.0.0.1:1 ', started)

    def test_an_application_that_does_not_fail_without_nacos_is_rejected(self):
        self.assert_rejected(state='exited 0')
        self.assert_rejected(state='running 0')
        self.assert_rejected(log='Error: Unable to access jarfile application.jar')


if __name__ == '__main__':
    unittest.main()
