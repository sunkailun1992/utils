"""验证公开模板只传递私有认证引用，不连接 ES 或读取任何真实凭据。"""
from pathlib import Path
import json
import re
import sys
import unittest
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT.parent / 'scripts'))
from render_nacos import yaml_json


class GrafanaReadAuthorizationTest(unittest.TestCase):
    def test_tmpfs_options_cannot_be_parsed_as_another_mount(self):
        services = yaml_json((ROOT / 'compose.yaml').read_text())['services']
        for name, service in services.items():
            for mount in service.get('tmpfs', []):
                with self.subTest(service=name, mount=mount):
                    target, _, options = mount.partition(':')
                    self.assertTrue(target.startswith('/'), 'tmpfs target must be an absolute path')
                    if name == 'grafana' and target == '/tmp':
                        self.assertIn('size=32m', options.split(','))
                        self.assertIn('mode=1777', options.split(','))

    def test_read_authorization_is_private_provisioning_and_separate_from_writer(self):
        compose = yaml_json((ROOT / 'compose.yaml').read_text())
        services = compose['services']
        grafana = services['grafana']['environment']
        collector = services['collector']['environment']
        self.assertEqual(grafana['GITHUB_ES_READ_AUTHORIZATION'], '${GITHUB_ES_READ_AUTHORIZATION:-}')
        self.assertNotIn('GITHUB_ES_API_KEY', grafana)
        self.assertEqual(collector['GITHUB_ES_API_KEY'], '${GITHUB_ES_API_KEY:-}')
        self.assertNotIn('GITHUB_ES_READ_AUTHORIZATION', collector)
        for name, service in services.items():
            if name != 'grafana':
                self.assertNotIn('GITHUB_ES_READ_AUTHORIZATION', service.get('environment', {}))
        datasources = yaml_json((ROOT / 'grafana/provisioning/datasources/fleet.yaml').read_text())['datasources']
        elasticsearch = next(item for item in datasources if item['type'] == 'elasticsearch')
        self.assertFalse(elasticsearch['editable'])
        self.assertEqual(elasticsearch['jsonData']['httpHeaderName1'], 'Authorization')
        self.assertEqual(elasticsearch['secureJsonData'], {'httpHeaderValue1': '$GITHUB_ES_READ_AUTHORIZATION'})
        self.assertNotIn('httpHeaderValue1', elasticsearch['jsonData'])
        self.assertIn('\nGITHUB_ES_READ_AUTHORIZATION=\n', (ROOT / '.env.example').read_text())


class PrometheusMtlsTest(unittest.TestCase):
    """服务身份第二期：Prometheus 以 prometheus 身份 HTTPS 抓取，证书由 OpenBao Agent 签发续签、写进两者共用的内存盘。"""

    def services(self):
        return yaml_json((ROOT / 'compose.yaml').read_text())['services']

    def test_agent_only_runs_in_the_mtls_profile_with_a_pinned_image(self):
        agent = self.services()['openbao-agent']
        self.assertEqual(agent['profiles'], ['mtls'])
        self.assertIn('@sha256:', agent['image'])
        self.assertIn('prometheus-certs:/etc/prometheus/certs', agent['volumes'])

    def test_prometheus_reads_the_certificates_read_only_once_they_exist(self):
        prometheus = self.services()['prometheus']
        self.assertIn('prometheus-certs:/etc/prometheus/certs:ro', prometheus['volumes'])
        # 镜像以 nobody 运行；Agent 写的 key.pem 是 0640、组 1000
        self.assertEqual(prometheus['group_add'], ['1000'])
        dependency = prometheus['depends_on']['openbao-agent']
        self.assertEqual(dependency['condition'], 'service_healthy')
        self.assertIs(dependency['required'], False, 'off 不开 mtls profile 时 Prometheus 照常起')

    def test_certificate_volume_is_memory_backed_and_owned_by_the_agent(self):
        volume = yaml_json((ROOT / 'compose.yaml').read_text())['volumes']['prometheus-certs']
        self.assertEqual(volume['driver_opts']['type'], 'tmpfs')
        self.assertEqual(set(volume['driver_opts']['o'].split(',')),
                         {'size=1m', 'uid=100', 'gid=1000', 'mode=0750'})

    def test_off_mode_does_not_need_mtls_only_variables(self):
        """Compose 对未启用 profile 的服务也做插值（NAS 上 2.29.7 实测）：mtls 专用变量写成必填会让 off 解析失败。"""
        self.assertNotIn(':?', json.dumps(self.services()['openbao-agent'], ensure_ascii=False))

    def test_agent_issues_the_prometheus_identity_into_the_certificate_directory(self):
        text = (ROOT / 'openbao-agent' / 'agent.hcl').read_text()
        self.assertIn('pkiCert "pki/issue/prometheus"', text)
        self.assertIn('"uri_sans=spiffe://github-dev/prometheus"', text)
        self.assertIn('destination = "/etc/prometheus/certs/agent-cache.pem"', text)
        for name in ('cert.pem', 'key.pem', 'ca.pem'):
            self.assertIn(f'writeToFile "/etc/prometheus/certs/{name}"', text)


class CertificateMetricsTest(unittest.TestCase):
    """量四张证书还剩多久：给 Prometheus 的标签只有 server，签发者、CN 与地址都不带。"""

    TARGETS = {
        'openbao': '${env:CERT_OPENBAO_ADDR:-orb-openbao:8200}',
        'openbao-ui': '${env:CERT_OPENBAO_UI_ADDR:-orb-openbao:8210}',
        'keycloak': '${env:CERT_KEYCLOAK_ADDR:-orb-keycloak:8443}',
        'rustfs': '${env:CERT_RUSTFS_ADDR:-orb-rustfs:9000}',
    }

    def setUp(self):
        self.config = yaml_json((ROOT / 'collector.yaml').read_text())

    def test_receiver_measures_the_four_certificates_every_minute(self):
        receiver = self.config['receivers']['tls_check']
        self.assertEqual(receiver['collection_interval'], '60s')
        self.assertEqual([target['endpoint'] for target in receiver['targets']], list(self.TARGETS.values()))

    def test_addresses_can_be_changed_from_the_private_environment(self):
        environment = yaml_json((ROOT / 'compose.yaml').read_text())['services']['collector']['environment']
        example = (ROOT / '.env.example').read_text()
        for endpoint in self.TARGETS.values():
            variable, default = re.fullmatch(r'\$\{env:(\w+):-(.+)\}', endpoint).groups()
            with self.subTest(variable=variable):
                self.assertEqual(environment[variable], f'${{{variable}:-{default}}}')
                self.assertIn(f'\n{variable}={default}\n', example)

    def test_only_the_certificate_name_survives_as_a_label(self):
        self.assertEqual(self.config['processors']['transform/certificates']['metric_statements'], [
            {'context': 'datapoint', 'statements': [
                *(f'set(attributes["server"], "{name}") where resource.attributes["tlscheck.target"] == "{endpoint}"'
                  for name, endpoint in self.TARGETS.items()),
                'keep_keys(attributes, ["server"])']}])

    def test_readings_are_exposed_only_inside_the_compose_network(self):
        self.assertEqual(self.config['exporters']['prometheus/certificates'],
                         {'endpoint': '0.0.0.0:8889', 'without_scope_info': True})
        self.assertEqual(self.config['service']['pipelines']['metrics'], {
            'receivers': ['tls_check'], 'processors': ['memory_limiter', 'transform/certificates'],
            'exporters': ['prometheus/certificates']})
        ports = yaml_json((ROOT / 'compose.yaml').read_text())['services']['collector']['ports']
        self.assertFalse([port for port in ports if '8889' in port])


class JaegerCompatibilityTest(unittest.TestCase):
    def test_persistent_badger_has_headroom_beyond_the_go_soft_limit(self):
        jaeger = yaml_json((ROOT / 'compose.yaml').read_text())['services']['jaeger']
        self.assertEqual(jaeger['mem_limit'], '1536m',
                         'the previous 768 MiB container limit caused persistent Badger OOM restarts')
        self.assertEqual((jaeger.get('environment') or {}).get('GOMEMLIMIT'), '768MiB',
                         'Go needs a soft budget below the whole-container hard limit')
        self.assertIn('jaeger-data:/tmp', jaeger['volumes'])
        storage = yaml_json((ROOT / 'jaeger.yaml').read_text())['extensions']['jaeger_storage']
        badger = storage['backends']['primary']['badger']
        self.assertFalse(badger['ephemeral'])
        self.assertEqual(badger['directories'],
                         {'keys': '/tmp/jaeger/keys', 'values': '/tmp/jaeger/values'})
        self.assertEqual(badger['ttl']['spans'], '24h')

    def test_v3_mode_and_native_ui_preserve_internal_query_and_storage(self):
        services = yaml_json((ROOT / 'compose.yaml').read_text())['services']
        self.assertEqual(set(services), {'collector', 'jaeger', 'prometheus', 'grafana', 'openbao-agent'})
        self.assertEqual(
            services['grafana']['environment'].get('GF_FEATURE_TOGGLES_ENABLE'),
            'jaegerEnableGrpcEndpoint',
        )
        jaeger = services['jaeger']
        self.assertEqual(jaeger['ports'], [
            '${OBS_BIND_IP:-127.0.0.1}:${JAEGER_UI_PORT:-16686}:16686',
        ])
        self.assertIn('jaeger-data:/tmp', jaeger['volumes'])
        self.assertEqual(jaeger['image'], '${JAEGER_IMAGE:-jaegertracing/jaeger:2.23.0}')
        self.assertNotIn('ports', services['prometheus'])
        datasources = yaml_json((ROOT / 'grafana/provisioning/datasources/fleet.yaml').read_text())['datasources']
        datasource = next(item for item in datasources if item['type'] == 'jaeger')
        self.assertEqual(datasource['url'], 'http://jaeger:16686')

    def test_native_search_link_resolves_a_configurable_browser_address(self):
        dashboard = json.loads((ROOT / 'grafana/dashboards/fleet.json').read_text())
        variables = dashboard.get('templating', {}).get('list', [])
        self.assertTrue(variables, 'native Jaeger search needs a browser-reachable URL')
        variable = next(item for item in variables if item['name'] == 'jaeger_ui_url')
        self.assertEqual(variable['type'], 'textbox')
        self.assertEqual(variable['query'], 'http://localhost:16686')
        self.assertEqual(variable['current']['value'], variable['query'])
        link = next(item for item in dashboard['links'] if item['type'] == 'link')
        self.assertTrue(link['targetBlank'])
        self.assertFalse(link['keepTime'])
        token = '${jaeger_ui_url:raw}'
        self.assertIn(token, link['url'])
        for address in [variable['query'], 'http://private-test.example:17686']:
            parsed = urlsplit(link['url'].replace(token, address))
            expected = urlsplit(address)
            self.assertEqual((parsed.scheme, parsed.hostname, parsed.port),
                             (expected.scheme, expected.hostname, expected.port))
            self.assertEqual(parsed.path, '/search')
            self.assertEqual(parsed.query, '')
        self.assertIn('\nJAEGER_UI_PORT=16686\n', (ROOT / '.env.example').read_text())

    def test_log_navigation_opens_bounded_logs_in_the_current_dashboard_time_window(self):
        from urllib.parse import parse_qs
        dashboard = json.loads((ROOT / 'grafana/dashboards/fleet.json').read_text())
        links = [link for link in dashboard.get('links', []) if 'Elasticsearch' in link.get('title', '')]
        self.assertEqual(len(links), 1, 'a direct runtime log entry is required')
        link = links[0]
        url = link['url'].replace('${__from}', '1794312000000').replace('${__to}', '1794315600000')
        parsed = urlsplit(url)
        self.assertFalse(parsed.scheme or parsed.netloc, 'keep the current authenticated Grafana origin')
        self.assertEqual(parsed.path, '/explore')
        query = parse_qs(parsed.query)
        self.assertEqual(query['schemaVersion'], ['1'])
        panes = json.loads(query['panes'][0])
        self.assertEqual(len(panes), 1)
        pane = next(iter(panes.values()))
        self.assertEqual(pane['datasource'], 'fleet-elasticsearch')
        self.assertEqual(pane['range'], {'from': '1794312000000', 'to': '1794315600000'})
        target = pane['queries'][0]
        self.assertEqual(target['datasource'], {'type': 'elasticsearch', 'uid': 'fleet-elasticsearch'})
        self.assertEqual(target['query'], 'Resource.deployment.environment.name:"github-dev"')
        self.assertEqual(target['metrics'], [{'id': '1', 'type': 'logs', 'settings': {'limit': '500'}}])
        self.assertEqual(target['bucketAggs'], [])
        self.assertEqual(len(dashboard['panels']), 13)


class CollectorRetryBudgetTest(unittest.TestCase):
    def test_retry_intervals_fit_the_bounded_elapsed_budget(self):
        def seconds(value):
            self.assertTrue(value.endswith('s'), 'retry budget uses explicit seconds')
            return float(value[:-1])

        for filename, budget in {'collector-agent.yaml': 15, 'collector.yaml': 300}.items():
            exporters = yaml_json((ROOT / filename).read_text())['exporters']
            for name, exporter in exporters.items():
                retry = exporter.get('retry_on_failure')
                if not retry or not retry.get('enabled'):
                    continue
                with self.subTest(config=filename, exporter=name):
                    # Collector 0.164.0 的默认 initial/max interval 分别为 5s/30s。
                    initial = seconds(retry.get('initial_interval', '5s'))
                    maximum = seconds(retry.get('max_interval', '30s'))
                    elapsed = seconds(retry['max_elapsed_time'])
                    self.assertLessEqual(initial, maximum)
                    self.assertLessEqual(maximum, elapsed)
                    self.assertEqual(elapsed, budget)


class ElasticsearchMappingTest(unittest.TestCase):
    def test_static_runtime_index_uses_only_effective_raw_mapping(self):
        config = yaml_json((ROOT / 'collector.yaml').read_text())
        exporter = config['exporters']['elasticsearch/runtime']
        self.assertEqual(exporter['logs_index'], 'github_dev_runtime_log')
        # 0.164 忽略 mapping.mode；允许 otel/bodymap 等模式会改变已审计的输出合同。
        self.assertEqual(exporter['mapping'], {'allowed_modes': ['raw']})
        self.assertNotIn('pipeline', exporter)
        privacy = config['processors']['transform/privacy']['log_statements']
        log_statements = next(item['statements'] for item in privacy if item['context'] == 'log')
        self.assertIn('set(body, "")', log_statements)

    def test_existing_error_panel_includes_document_rejections(self):
        dashboard = json.loads((ROOT / 'grafana/dashboards/fleet.json').read_text())
        self.assertEqual(len(dashboard['panels']), 13)
        panel = next(item for item in dashboard['panels'] if item['id'] == 5)
        self.assertEqual(len({target['refId'] for target in panel['targets']}), len(panel['targets']))
        expressions = [target['expr'] for target in panel['targets']]
        self.assertTrue(any('otelcol_exporter_send_failed_spans' in expr for expr in expressions))
        self.assertTrue(any('__name__="otelcol.elasticsearch.docs.processed"' in expr and
                            'outcome!="success"' in expr and 'rate(' in expr
                            for expr in expressions),
                        'bulk HTTP success must not hide individual document rejections')


class DashboardSemanticsTest(unittest.TestCase):
    def setUp(self):
        self.dashboard = json.loads((ROOT / 'grafana/dashboards/fleet.json').read_text())
        self.panels = {panel['id']: panel for panel in self.dashboard['panels']}

    def test_expected_targets_keep_failure_and_absence_visibly_distinct(self):
        panel = self.panels[1]
        expected = {'gateway', 'user', 'message', 'ai', 'ai-agent', 'ai-memory',
                    'rag', 'report', 'mcp', 'rag-engine'}
        self.assertEqual({target['legendFormat'] for target in panel['targets']}, expected)
        self.assertEqual(len(panel['targets']), len(expected))
        for target in panel['targets']:
            service = target['legendFormat']
            self.assertEqual(
                target['expr'],
                f'min(up{{job="fleet-{service}",environment="github-dev"}}) or vector(-1)',
            )
            self.assertTrue(target['instant'], 'state must use the current scrape, not a time average')
            self.assertFalse(target['range'])
        self.assertEqual(panel['options']['reduceOptions']['calcs'], ['lastNotNull'])
        mappings = panel['fieldConfig']['defaults']['mappings'][0]['options']
        self.assertEqual({value: mapping['color'] for value, mapping in mappings.items()},
                         {'-1': 'red', '0': 'red', '1': 'green'})
        self.assertNotEqual(mappings['-1']['text'], mappings['0']['text'])

    def test_missing_business_samples_and_latency_are_not_invented_as_zero(self):
        for panel_id in [2, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13]:
            panel = self.panels[panel_id]
            with self.subTest(panel=panel['title']):
                self.assertIn('description', panel)
                for target in panel['targets']:
                    self.assertNotIn('or vector(0)', target['expr'])
                    self.assertNotIn('0 *', target['expr'])
        for panel_id in [3, 9]:
            self.assertIn('不能', self.panels[panel_id]['description'])
            self.assertIn('0 秒', self.panels[panel_id]['description'])

    def test_native_promql_fixtures_cover_the_actual_dashboard_queries(self):
        fixture = json.loads((ROOT / 'dashboard-promql-tests.json').read_text())
        self.assertTrue(fixture['fuzzy_compare'], 'rate extrapolation can differ by the final float bit')
        cases = {case['name']: case for case in fixture['tests']}
        actual = {target['expr'] for panel in self.dashboard['panels']
                  for target in panel['targets']}
        for case in cases.values():
            for query in case['promql_expr_test']:
                self.assertIn(query['expr'], actual, 'native fixture must exercise deployed queries')
        expected_states = {'healthy': 1, 'scrape_failure': 0,
                           'stale_target': -1, 'missing_targets': -1,
                           'one_failed_duplicate_is_not_hidden': 0}
        for name, value in expected_states.items():
            self.assertEqual(cases[name]['promql_expr_test'][0]['exp_samples'][0]['value'], value)
        missing = cases['missing_targets']['promql_expr_test']
        self.assertEqual({query['expr'] for query in missing},
                         {target['expr'] for target in self.panels[1]['targets']})
        for query in cases['missing_business_samples_stay_unknown']['promql_expr_test']:
            self.assertEqual(query['exp_samples'], [])

    def test_resilience_row_shows_each_caller_target_and_lane(self):
        # 熔断限流计划 Task 11：y=37 一行四个面板；调用量、耗时、失败率与熔断状态都按 调用方 → 目标 → 泳道 分开，拒绝按原因分
        layout = {10: 0, 11: 6, 12: 12, 13: 18}
        for panel_id, x in layout.items():
            panel = self.panels[panel_id]
            with self.subTest(panel=panel['title']):
                self.assertEqual(panel['type'], 'timeseries')
                self.assertEqual(panel['datasource'], {'type': 'prometheus', 'uid': 'fleet-prometheus'})
                self.assertEqual(panel['gridPos'], {'x': x, 'y': 37, 'w': 6, 'h': 8})
                self.assertEqual(len({target['refId'] for target in panel['targets']}), len(panel['targets']))
                for target in panel['targets']:
                    self.assertIn('by(application,target,', target['expr'])
        self.assertIn('resilience4j_circuitbreaker_calls_seconds_count', self.panels[10]['targets'][0]['expr'])
        self.assertIn('resilience4j_circuitbreaker_calls_seconds_sum', self.panels[11]['targets'][0]['expr'])
        self.assertIn('kind="failed"', self.panels[12]['targets'][0]['expr'])
        state, rejections = self.panels[13]['targets']
        self.assertIn('resilience4j_circuitbreaker_state{state="open"}', state['expr'])
        self.assertIn('by(application,target,reason)', rejections['expr'])
        self.assertIn('fleet_resilience_rejections_total', rejections['expr'])
        # 没有调用时耗时与失败率不显示，不当成 0 秒、0%
        for panel_id in [11, 12]:
            self.assertIn('不当成', self.panels[panel_id]['description'])

    def test_native_promql_fixtures_cover_every_resilience_query(self):
        fixture = json.loads((ROOT / 'dashboard-promql-tests.json').read_text())
        cases = {case['name']: case for case in fixture['tests']}
        queries = [target['expr'] for panel_id in [10, 11, 12, 13] for target in self.panels[panel_id]['targets']]
        with_traffic = {query['expr']: query['exp_samples'] for query in cases['resilience_with_traffic']['promql_expr_test']}
        idle = {query['expr']: query['exp_samples'] for query in cases['resilience_idle_target']['promql_expr_test']}
        missing = {query['expr'] for query in cases['missing_business_samples_stay_unknown']['promql_expr_test']}
        for query in queries:
            with self.subTest(query=query):
                self.assertTrue(with_traffic[query], 'a busy target must produce a value')
                self.assertIn(query, idle)
                self.assertIn(query, missing)
        # 闲着的目标：调用量是真实的 0，耗时与失败率没有值
        self.assertEqual(idle[self.panels[10]['targets'][0]['expr']][0]['value'], 0)
        for panel_id in [11, 12]:
            self.assertEqual(idle[self.panels[panel_id]['targets'][0]['expr']], [])

    def test_collector_failure_fallback_needs_current_health_and_real_output_baseline(self):
        panel = self.panels[5]
        for target in panel['targets']:
            self.assertIn('job="collector"', target['expr'])
            self.assertIn('and on() (min(up{job="collector"}) == 1)', target['expr'])
            self.assertNotIn('or vector(0)', target['expr'])
        self.assertIn('otelcol_exporter_sent_spans', panel['targets'][0]['expr'])
        self.assertIn('and on(exporter) sum by(exporter)(otelcol_exporter_sent_spans{job="collector"})',
                      panel['targets'][0]['expr'])
        self.assertIn('outcome="success"', panel['targets'][1]['expr'])
        self.assertIn('and on() sum({__name__="otelcol.elasticsearch.docs.processed",'
                      'job="collector",outcome="success"})', panel['targets'][1]['expr'])
        self.assertNotIn('otelcol_elasticsearch_docs_processed', panel['targets'][1]['expr'])
        fixture = json.loads((ROOT / 'dashboard-promql-tests.json').read_text())
        cases = {case['name']: case for case in fixture['tests']}
        for query in cases['collector_no_failures_with_success_baseline']['promql_expr_test']:
            self.assertEqual(query['exp_samples'][0]['value'], 0)
        for query in cases['collector_failures_are_not_hidden']['promql_expr_test']:
            self.assertEqual(query['exp_samples'][0]['value'], 1)
        for query in cases['collector_stale_success_does_not_hide_real_failures']['promql_expr_test']:
            self.assertEqual(query['exp_samples'][0]['value'], 1)
        for name in ['collector_down_does_not_reuse_old_success',
                     'collector_missing_does_not_reuse_old_success',
                     'collector_missing_output_baseline_is_unknown',
                     'collector_insufficient_output_samples_is_unknown',
                     'collector_stale_success_baseline_is_unknown']:
            for query in cases[name]['promql_expr_test']:
                self.assertEqual(query['exp_samples'], [], name)
        rule = yaml_json((ROOT / 'alerts.yaml').read_text())['groups'][0]['rules']
        exporter_rule = next(item for item in rule if item['alert'] == 'CollectorDroppedSpans')
        self.assertIn('__name__="otelcol.elasticsearch.docs.processed"', exporter_rule['expr'])
        self.assertIn('outcome!="success"', exporter_rule['expr'])


class StructuredIoContractTest(unittest.TestCase):
    def test_both_boundaries_use_identical_typed_log_contract(self):
        from privacy_contract import LOG_FIELDS, log_statements, span_statements
        for name, include_resource in [('collector-agent.yaml', True), ('collector.yaml', False)]:
            data = yaml_json((ROOT / name).read_text())
            statements = next(item['statements'] for item in data['processors']['transform/privacy']['log_statements']
                              if item['context'] == 'log')
            for statement in log_statements(include_resource):
                self.assertIn(statement, statements)
        for forbidden in ('message', 'error.message', 'error.stack_trace', 'password', 'authorization', 'ai_input', 'ai_output'):
            self.assertNotIn(forbidden, LOG_FIELDS)
        data = yaml_json((ROOT / 'collector.yaml').read_text())
        statements = next(item['statements'] for item in data['processors']['transform/privacy']['trace_statements']
                          if item['context'] == 'span')
        for statement in span_statements():
            self.assertIn(statement, statements)

    def test_additive_schema_never_changes_existing_index_or_audit_fields(self):
        from privacy_contract import LOG_FIELDS, ROUTING_LOG_ENUMS
        addition = json.loads((ROOT / 'es/runtime-log-additive-mapping.json').read_text())
        self.assertEqual(set(addition), {'properties'})
        fields = addition['properties']
        self.assertLessEqual(set(fields), set(LOG_FIELDS))
        self.assertFalse(set(fields) & {'@timestamp', 'Resource', 'TraceId', 'SpanId', 'trace_id', 'span_id'})
        self.assertEqual(fields['request_body'], {'type': 'text', 'index': False})
        self.assertEqual(fields['response_body_complete'], {'type': 'boolean'})
        self.assertEqual(fields['ai_input_tokens'], {'type': 'long'})
        template = json.loads((ROOT / 'es/runtime-log-index-template.json').read_text())
        template_fields = template['template']['mappings']['properties']
        for key in ROUTING_LOG_ENUMS:
            self.assertEqual(fields[key], {'type': 'keyword', 'ignore_above': 32})
            self.assertEqual(template_fields[key], fields[key])

    def test_grafana_displays_generated_summary_and_keeps_trace_join(self):
        sources = yaml_json((ROOT / 'grafana/provisioning/datasources/fleet.yaml').read_text())['datasources']
        source = next(item for item in sources if item['type'] == 'elasticsearch')
        self.assertEqual(source['jsonData']['logMessageField'], 'summary')
        self.assertTrue(any(item['field'] == 'trace_id' for item in source['jsonData']['dataLinks']))
