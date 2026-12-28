"""两份部署清单缺省给每个容器的内存，够不够装下堆以外的部分。只读文件，不需要 helm 与 docker。

堆外不够时服务照样起得来，平时也看不出来：等堆长大，或者编译线程一次性多占一点，容器才被内核结束。
"""
import re
import sys
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / 'scripts'))
from render_nacos import yaml_json

# 堆以外要留多少（MiB），算法取自 Paketo 与 Cloud Foundry 的内存计算器（https://paketo.io/docs/reference/java-reference）：
# 直接内存 10，元空间 5800 字节 × 类数 + 14,000,000 字节，代码缓存 240，250 个线程的栈各 1。
# 类数取最多的 user：启动后处理过请求，加载 34,062 个。
OUTSIDE_THE_HEAP = 10 + (5800 * 34_062 + 14_000_000) / 2 ** 20 + 240 + 250


def mebibytes(quantity):
    """1536m、2g 是 Compose 的写法，1536Mi、2Gi 是 Kubernetes 的。"""
    number, unit = re.fullmatch(r'(\d+)([MG])i?', quantity, re.IGNORECASE).groups()
    return int(number) * (1024 if unit in 'gG' else 1)


def left_outside_the_heap(limit, java_options):
    percentage = float(re.search(r'-XX:MaxRAMPercentage=([\d.]+)', java_options).group(1))
    return mebibytes(limit) * (1 - percentage / 100)


class MemoryLimitTests(unittest.TestCase):
    def test_the_chart_leaves_enough_outside_the_heap(self):
        defaults = yaml_json((OPS / 'k8s/fleet/values.yaml').read_text(encoding='utf-8'))['defaults']
        self.assertGreaterEqual(left_outside_the_heap(defaults['resources']['limits']['memory'], defaults['javaToolOptions']),
                                OUTSIDE_THE_HEAP)

    def test_the_server_compose_leaves_enough_outside_the_heap(self):
        services = yaml_json((OPS / 'compose/services/compose.yaml').read_text(encoding='utf-8'))['services']
        for name, service in services.items():
            with self.subTest(service=name):
                default = re.fullmatch(r'\$\{FLEET_\w+:-(\w+)\}', service['mem_limit']).group(1)
                self.assertGreaterEqual(left_outside_the_heap(default, service['environment']['JAVA_TOOL_OPTIONS']), OUTSIDE_THE_HEAP)


if __name__ == '__main__':
    unittest.main()
