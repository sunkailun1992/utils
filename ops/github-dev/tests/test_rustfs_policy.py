"""RustFS（github-dev 的 S3 兼容存储）运维文件的静态检查：应用策略只限一个桶、初始化脚本不把密钥放进命令行。

只读文本，不连 RustFS，CI 也能跑；真实生效以 NAS 上初始化脚本的自查与控制台探针为准。
"""
import json
import re
import shutil
import subprocess
import unittest
from pathlib import Path

RUSTFS = Path(__file__).resolve().parents[1] / 'rustfs'
BUCKET = 'arn:aws:s3:::github-dev-files'


def policy_statements():
    return json.loads(RUSTFS.joinpath('app-policy.json').read_text(encoding='utf-8'))['Statement']


def as_list(value):
    return value if isinstance(value, list) else [value]


class RustfsPolicyTest(unittest.TestCase):
    def test_app_policy_is_bucket_scoped(self):
        resources = [resource for statement in policy_statements() for resource in as_list(statement['Resource'])]
        self.assertTrue(resources)
        self.assertLessEqual(set(resources), {BUCKET, BUCKET + '/*'})

    def test_app_policy_actions(self):
        statements = policy_statements()
        self.assertEqual({statement['Effect'] for statement in statements}, {'Allow'})
        actions = sorted(action for statement in statements for action in as_list(statement['Action']))
        self.assertEqual(actions, ['s3:DeleteObject', 's3:GetObject', 's3:ListBucket', 's3:PutObject'])


class RustfsInitScriptTest(unittest.TestCase):
    def script(self):
        return RUSTFS.joinpath('init-github-dev.sh').read_text(encoding='utf-8')

    def test_script_is_valid_shell(self):
        shell = shutil.which('sh')
        result = subprocess.run([shell, '-n', str(RUSTFS / 'init-github-dev.sh')], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_generated_secrets_never_reach_a_command_line(self):
        # 进程参数在宿主机的进程列表里看得到：真正的密钥只能走标准输入、环境变量或内存盘文件
        lines = [line for line in self.script().splitlines() if not line.lstrip().startswith('#')]
        leaking = [line for line in lines if re.search(r'\brc\b.*\$\{?\w*secret', line, re.IGNORECASE)]
        self.assertEqual(leaking, [])
        self.assertTrue(any('--password-from-env APP_SECRET' in line for line in lines))
        self.assertFalse(any(re.search(r'set\s+-[a-z]*x', line) for line in lines), '不许开命令回显')


if __name__ == '__main__':
    unittest.main()
