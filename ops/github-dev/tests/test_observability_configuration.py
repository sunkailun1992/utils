"""观测配置边界：旧链路不能复活，管理端点只增加受保护的指标。"""
import json
import sys
import unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
from render_nacos import yaml_json

ROOT = Path(__file__).resolve().parents[1]

class ObservabilityConfigurationTests(unittest.TestCase):
    def test_transit_sign_failure_alert_is_defined(self):
        # 设计稿：OpenBao 不可用时签不出新令牌，外部请求失败并告警。Timer fleet.identity.transit.sign 在 Prometheus 里是 *_seconds_count
        rules = {rule['alert']: rule for group in yaml_json((ROOT / 'observability/alerts.yaml').read_text())['groups']
                 for rule in group['rules']}
        rule = rules['FleetTransitSignFailures']
        self.assertEqual(rule['expr'], 'increase(fleet_identity_transit_sign_seconds_count{result="failure"}[5m]) > 0')
        self.assertEqual(rule['labels'], {'severity': 'warning'})
        self.assertTrue(rule['annotations']['summary'].strip())

    def test_txn_token_issuance_unavailable_alert_is_defined(self):
        # 终审 Important 2：FleetTransitSignFailures 只看签名这一步；签发先读钥（缓存 60 秒、失败不沿用），OpenBao 不可达 60 秒后每次
        # 都死在读钥，签名失败计数不再增长、告警 5 分钟后自行恢复。令牌端点的 fleet.tts.tokens{result="unavailable"} 读钥、签名失败与
        # 签发方公钥取不到都计，故障持续、请求不断时一直触发
        rules = {rule['alert']: rule for group in yaml_json((ROOT / 'observability/alerts.yaml').read_text())['groups']
                 for rule in group['rules']}
        rule = rules['FleetTxnTokenIssuanceUnavailable']
        self.assertEqual(rule['expr'], 'sum by (reason) (increase(fleet_tts_tokens_total{result="unavailable"}[5m])) > 0')
        self.assertEqual(rule['labels'], {'severity': 'warning'})
        self.assertNotIn('for', rule)
        self.assertTrue(rule['annotations']['summary'].strip())

    def test_retired_monitoring_has_no_template_or_active_catalog_entry(self):
        active = {row['dataId'] for row in json.loads((ROOT / 'nacos/catalog.json').read_text())['entries']}
        retired = {row['dataId'] for row in json.loads((ROOT / 'nacos/retired-dataids.json').read_text())['retired']}
        for name in ('admin.yaml', 'zipkin.yaml'):
            self.assertNotIn(name, active)
            self.assertIn(name, retired)
            self.assertFalse((ROOT / 'nacos/DEFAULT_GROUP' / name).exists())

    def test_metrics_exposure_keeps_token_and_safe_logging(self):
        config = ROOT / 'nacos/DEFAULT_GROUP'
        actuator = yaml_json((config / 'actuator.yaml').read_text())
        self.assertEqual(actuator['management']['endpoints']['web']['exposure']['include'], 'health,info,prometheus')
        self.assertEqual(actuator['security']['actuator']['token'], '${GITHUB_ACTUATOR_TOKEN:}')
        self.assertEqual(actuator['management']['metrics']['distribution']['percentiles-histogram'],
                         {'http.server.requests': True})
        complete_logging = yaml_json((config / 'logging.yml').read_text())['logging']
        for logger in ('org.springframework.ai.chat.model.MessageAggregator',
                       'org.springframework.ai.model.observation.ErrorLoggingObservationHandler'):
            self.assertEqual(complete_logging['level'][logger], 'OFF')
        logging = complete_logging['structured']
        # 控制台不设结构化格式，按 Spring Boot 默认文本输出（含异常堆栈），只在本机查看、不被采集；
        # 落盘 ECS 由运行环境的 LOGGING_FILE_NAME 与 LOGGING_STRUCTURED_FORMAT_FILE=ecs 开启，受下面白名单约束。
        self.assertNotIn('format', logging)
        fields = logging['json']['include'].split(',')
        self.assertNotIn('message', fields)
        self.assertNotIn('log.stack_trace', fields)
        self.assertNotIn('authorization', fields)
        self.assertIn('trace_id', fields)
        self.assertIn('span_id', fields)
