"""观测配置边界：旧链路不能复活，管理端点只增加受保护的指标；熔断限流的三条告警按次数判断，证书的四条按剩余时间判断。"""
import json
import re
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

    RESILIENCE_ALERTS = {
        # 熔断打开只有 10 秒，抓取可能错过，所以看次数、不看状态；or 后面那半接住“计数器第一次被抓到时已经大于 0”（熔断限流计划 Task 11）
        'FleetCircuitBreakerOpened':
            'sum by(application,target,lane) (increase(fleet_resilience_transitions_total{state="open"}[5m])) > 0'
            ' or sum by(application,target,lane) (fleet_resilience_transitions_total{state="open"}'
            ' unless fleet_resilience_transitions_total{state="open"} offset 5m) > 0',
        'FleetProviderConcurrencyLimited':
            'sum by(application,mode) (increase(fleet_resilience_rejections_total{reason="provider_limit"}[5m])) > 0'
            ' or sum by(application,mode) (fleet_resilience_rejections_total{reason="provider_limit"}'
            ' unless fleet_resilience_rejections_total{reason="provider_limit"} offset 5m) > 0',
        'FleetGatewayRedisUnavailable':
            'sum by(source) (increase(fleet_gateway_redis_unavailable_total[5m])) > 0'
            ' or sum by(source) (fleet_gateway_redis_unavailable_total'
            ' unless fleet_gateway_redis_unavailable_total offset 5m) > 0',
    }

    def test_resilience_alerts_count_events_and_fire_at_once(self):
        rules = {rule['alert']: rule for group in yaml_json((ROOT / 'observability/alerts.yaml').read_text())['groups']
                 for rule in group['rules']}
        for name, expr in self.RESILIENCE_ALERTS.items():
            with self.subTest(alert=name):
                rule = rules[name]
                self.assertEqual(rule['expr'], expr)
                self.assertEqual(rule['labels'], {'severity': 'warning'})
                self.assertNotIn('for', rule)
                self.assertTrue(rule['annotations']['summary'].strip())

    def test_each_resilience_alert_has_three_native_cases(self):
        # promtool 按真实规则跑（Observability configuration 工作流）：计数不变不响，增加就响，第一次被抓到就大于 0 也响
        fixture = json.loads((ROOT / 'observability/alerts-promql-tests.json').read_text())
        self.assertEqual(fixture['rule_files'], ['alerts.yaml'])
        cases = {case['name']: case for case in fixture['tests']}
        for name in self.RESILIENCE_ALERTS:
            for kind, fires in (('unchanged', False), ('increased', True), ('first_seen_above_zero', True)):
                with self.subTest(alert=name, case=kind):
                    checks = [check for check in cases[f'{name}_{kind}']['alert_rule_test'] if check['alertname'] == name]
                    self.assertTrue(checks)
                    self.assertEqual(any(check['exp_alerts'] for check in checks), fires)
            # 第一次被抓到时响，5 分钟后（有了 offset 的样本）不再响
            first_seen = [check for check in cases[f'{name}_first_seen_above_zero']['alert_rule_test']
                          if check['alertname'] == name]
            self.assertFalse(first_seen[-1]['exp_alerts'])
        workflow = (ROOT.parents[0] / '.github/workflows/observability-config.yml').read_text()
        self.assertIn('alerts-promql-tests.json', workflow)

    def certificate_alerts(self):
        # Collector 给出几张证书（transform/certificates 里的 server），“读不到”就要查几张；少查一张，那张出问题就没人知道
        statements = yaml_json((ROOT / 'observability/collector.yaml').read_text())[
            'processors']['transform/certificates']['metric_statements'][0]['statements']
        servers = [re.match(r'set\(attributes\["server"\], "([a-z-]+)"\) where ', line)[1] for line in statements[:-1]]
        self.assertEqual(servers, ['openbao', 'openbao-ui', 'keycloak', 'rustfs'])
        return {
            'OpenBaoServerCertificateExpiring': ('tlscheck_time_left_seconds{server="openbao"} < 72 * 3600', '30m'),
            'MiddlewareCertificateExpiring':
                ('tlscheck_time_left_seconds{server=~"' + '|'.join(servers[1:]) + '"} < 30 * 86400', '1h'),
            'MiddlewareCertificateUnmeasured':
                (' or '.join(f'absent(tlscheck_time_left_seconds{{server="{server}"}})' for server in servers), '15m'),
            'FleetServiceCertificateNotRenewed':
                ('fleet_identity_certificate_remaining_seconds < 6 * 3600', '15m'),
        }

    def test_certificate_alerts_use_remaining_time_and_wait(self):
        rules = {rule['alert']: rule for group in yaml_json((ROOT / 'observability/alerts.yaml').read_text())['groups']
                 for rule in group['rules']}
        for name, (expr, duration) in self.certificate_alerts().items():
            with self.subTest(alert=name):
                rule = rules[name]
                self.assertEqual((rule['expr'], rule['for']), (expr, duration))
                self.assertEqual(rule['labels'], {'severity': 'warning'})
                self.assertTrue(rule['annotations']['summary'].strip())

    def test_each_certificate_alert_has_a_firing_and_a_silent_native_case(self):
        # promtool 按真实规则跑；一个用例里有一次该响就算“响”的用例，从头到尾都不该响才算“不响”的用例
        fixture = json.loads((ROOT / 'observability/alerts-promql-tests.json').read_text())
        for name in self.certificate_alerts():
            checks = [[check for check in case['alert_rule_test'] if check['alertname'] == name] for case in fixture['tests']]
            with self.subTest(alert=name):
                self.assertEqual({any(check['exp_alerts'] for check in group) for group in checks if group}, {True, False})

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
