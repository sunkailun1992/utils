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
# 这是估算：计算器会把这几项当成上限交给 JVM，这里没有；写进 /tmp 内存盘的内容也没有算。真用到多少由 kellen-workspace 的端到端来量。
OUTSIDE_THE_HEAP = 10 + (5800 * 34_062 + 14_000_000) / 2 ** 20 + 240 + 250
# Kubernetes 里不带 i 的 M、G 按 1000 进位，看着一样其实小一截，所以不收。
COMPOSE_UNITS, KUBERNETES_UNITS = {'m': 1, 'g': 1024}, {'Mi': 1, 'Gi': 1024}


class MemoryLimitTests(unittest.TestCase):
    def assert_enough(self, limit, units, java_options):
        """堆只许由一个百分比决定：同一个参数写两遍，JVM 认后一个；另给 -Xmx，百分比就不起作用。"""
        number, unit = re.fullmatch(r'(\d+)([A-Za-z]+)', limit).groups()
        self.assertIn(unit, units)
        heap = re.findall(r'-Xmx\S+|-XX:MaxHeapSize=\S+|-XX:MaxRAM\S+', java_options)
        self.assertRegex(' '.join(heap), r'^-XX:MaxRAMPercentage=[\d.]+$')
        percentage = float(heap[0].partition('=')[2])
        self.assertGreaterEqual(int(number) * units[unit] * (1 - percentage / 100), OUTSIDE_THE_HEAP)

    def test_the_chart_leaves_enough_outside_the_heap(self):
        """服务自己写了 resources 或 javaToolOptions 就用它的；灰度实例沿用所属服务的那一份。"""
        values = yaml_json((OPS / 'k8s/fleet/values.yaml').read_text(encoding='utf-8'))
        defaults = values['defaults']
        for name, service in values['services'].items():
            with self.subTest(service=name):
                limits = {**defaults['resources']['limits'], **service['resources'].get('limits', {})}
                self.assert_enough(limits['memory'], KUBERNETES_UNITS, service.get('javaToolOptions', defaults['javaToolOptions']))

    def test_the_server_compose_leaves_enough_outside_the_heap(self):
        services = yaml_json((OPS / 'compose/services/compose.yaml').read_text(encoding='utf-8'))['services']
        for name, service in services.items():
            with self.subTest(service=name):
                default = re.fullmatch(r'\$\{FLEET_\w+:-(\w+)\}', service['mem_limit']).group(1)
                self.assert_enough(default, COMPOSE_UNITS, service['environment']['JAVA_TOOL_OPTIONS'])


if __name__ == '__main__':
    unittest.main()
