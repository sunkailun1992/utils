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
    两个属性名出自 Gradle 9.9.1 的 ErrorHandlingModuleComponentRepository；镜像的打包任务按设计不用依赖缓存，只能靠它。"""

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


if __name__ == '__main__':
    unittest.main()
