"""几份流水线共同遵守的约定，按文本核对。不联网。"""
import sys
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / 'scripts'))
from render_nacos import yaml_json

WORKFLOWS = OPS.parent / '.github' / 'workflows'
# 8 次、退避从 2 秒起翻倍：一次请求最多等 2+4+…+128 = 254 秒。
RETRY = ('-Dorg.gradle.internal.repository.max.tentatives=8', '-Dorg.gradle.internal.repository.initial.backoff=2000')


class GradleRetryTests(unittest.TestCase):
    """Maven Central 对 GitHub 的公用出口限流，冷着解析依赖时会收到 429（2026-12-25 一天两次）。

    Gradle 把 429 当暂时性错误重试，但缺省只试 3 次、总共等 3 秒就放弃，这一次运行里那个仓库随即被停用。
    两个属性名出自 Gradle 9.9.4 的 ErrorHandlingModuleComponentRepository。现在依赖先问镜像（见 GradleMirrorTests），
    镜像里没有的文件还得向 Central 要，那几次靠它。"""

    def test_every_workflow_that_runs_gradle_waits_out_a_rate_limit(self):
        checked = []
        for path in sorted(WORKFLOWS.glob('*.yml')):
            text = path.read_text(encoding='utf-8')
            if 'gradlew' not in text:
                continue
            checked.append(path.name)
            options = ((yaml_json(text).get('env') or {}).get('GRADLE_OPTS') or '').split()
            with self.subTest(workflow=path.name):
                for option in RETRY:
                    self.assertIn(option, options)
        self.assertIn('service-image.yml', checked)
        self.assertIn('ci.yml', checked)


class GradleMirrorTests(unittest.TestCase):
    """跑 Gradle 的任务都要先装 Maven Central 的镜像，并且能用仓库变量停用或换掉它。

    光靠重试不够：限流有时超过 4 分钟（2026-12-25、12-27 各一次）。"""

    def test_every_job_that_runs_gradle_asks_the_mirror_first(self):
        checked = []
        for path in sorted(WORKFLOWS.glob('*.yml')):
            for name, job in yaml_json(path.read_text(encoding='utf-8'))['jobs'].items():
                steps = job.get('steps') or []
                gradle = [number for number, step in enumerate(steps) if 'gradlew' in (step.get('run') or '')]
                if not gradle:
                    continue
                checked.append(f'{path.name}:{name}')
                mirror = [number for number, step in enumerate(steps) if 'ops/ci/use_maven_mirror.sh' in (step.get('run') or '')]
                with self.subTest(job=checked[-1]):
                    self.assertTrue(mirror, '没有装镜像')
                    self.assertLess(mirror[0], gradle[0], '要在第一次跑 Gradle 之前装')
                    self.assertEqual((steps[mirror[0]].get('env') or {}).get('MAVEN_CENTRAL_MIRROR'), '${{ vars.MAVEN_CENTRAL_MIRROR }}')
        self.assertIn('service-image.yml:package', checked)
        self.assertIn('ci.yml:build-test-security', checked)


class TimeoutTests(unittest.TestCase):
    """整个任务超时算取消，后面收集日志的步骤就不会跑了：任务的上限要比各步的上限加起来大。"""

    def test_a_job_outlasts_its_steps(self):
        checked = []
        for path in sorted(WORKFLOWS.glob('*.yml')):
            for name, job in yaml_json(path.read_text(encoding='utf-8'))['jobs'].items():
                limits = [step['timeout-minutes'] for step in job.get('steps') or [] if 'timeout-minutes' in step]
                if not limits:
                    continue
                checked.append(f'{path.name}:{name}')
                with self.subTest(job=checked[-1]):
                    self.assertGreater(job.get('timeout-minutes', 360), sum(limits))
        self.assertIn('middleware-rehearsal.yml:rehearsal', checked)


class UploadTests(unittest.TestCase):
    """同一次运行里产物不能重名，后传的那一份会失败。有矩阵的任务，名字里要带上是哪一路，不然几路都没过时只留得下一路的现场。"""

    def test_an_upload_from_a_matrix_says_which_one_it_is(self):
        checked = []
        for path in sorted(WORKFLOWS.glob('*.yml')):
            for name, job in yaml_json(path.read_text(encoding='utf-8'))['jobs'].items():
                for step in job.get('steps') or []:
                    if 'matrix' in (job.get('strategy') or {}) and 'actions/upload-artifact@' in (step.get('uses') or ''):
                        checked.append(f'{path.name}:{name}')
                        with self.subTest(job=checked[-1]):
                            self.assertIn('${{ matrix.', step['with']['name'])
        self.assertIn('middleware-rehearsal.yml:installer', checked)


if __name__ == '__main__':
    unittest.main()
