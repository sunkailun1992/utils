"""在固定官方 Collector 中回放合成数据；无网络、无 ES/NAS 或真实日志。"""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import time
import uuid
import os
import threading
from privacy_contract import LOG_FIELDS, ROUTING_LOG_ENUMS

ROOT = Path(__file__).resolve().parent
IMAGE = 'otel/opentelemetry-collector-contrib:0.164.0'
TRACE = '0123456789abcdef0123456789abcdef'
SPAN = '0123456789abcdef'
SECRET = 'SYNTHETIC_SECRET_MUST_DISAPPEAR'
COLLECTOR_BIN = None
EXPECTED = {
    'java-call': ('fixture-java', '1.2.3', True),
    'python-call': ('fixture-python', '0.2.4', True),
    'java-startup': ('fixture-java', '1.2.3', False),
    'route-selected': ('fixture-java', '1.2.3', True),
    'route-invalid': ('fixture-java', '1.2.3', True),
}
# 合成证书各用哪个地址变量、有效几天；天数各不相同，标签贴错就对不上。
CERTIFICATES = {'openbao': ('CERT_OPENBAO_ADDR', 3), 'openbao-ui': ('CERT_OPENBAO_UI_ADDR', 40),
                'keycloak': ('CERT_KEYCLOAK_ADDR', 50), 'rustfs': ('CERT_RUSTFS_ADDR', 60)}
ROUTING_LOG_FIELDS = {'traffic_route_mode': 'canary', 'traffic_route_decision': 'selected',
                      'traffic_route_hop': 'gateway'}
ROUTING_SPAN_FIELDS = {'traffic.route.mode': 'canary', 'traffic.route.decision': 'unavailable',
                       'traffic.route.hop': 'dubbo_consumer'}

# 与 rag_engine.observability 的 ObservationBoundary/operation 一致；名称和结果只取生产有限集合。
PYTHON_CASES = [
    ('POST /v1/retrievals', {'http.route': '/v1/retrievals', 'http.request.method': 'POST',
                            'http.response.status_code': 200, 'rag.result': result})
    for result in ('success', 'empty', 'degraded')
] + [
    ('rag.' + stage, {'rag.stage': stage, 'rag.result': result})
    for stage in ('retrieval', 'graph_build')
    for result in ('success', 'empty', 'degraded', 'cancelled', 'timeout', 'failed')
]
MODEL_FIELDS = {'gen_ai.operation.name': 'chat', 'gen_ai.provider.name': 'gcp.gemini',
                'gen_ai.request.model': 'fixture-model-v1', 'gen_ai.usage.input_tokens': '17',
                'gen_ai.usage.output_tokens': '11', 'gen_ai.usage.reasoning.output_tokens': '3',
                'fleet.ai.usage.available': True, 'fleet.ai.usage.final': True,
                'fleet.ai.reasoning.present': False, 'fleet.ai.reasoning.kind': 'none',
                'rpc.system.name': 'apache_dubbo', 'rpc.service': 'com.kellen.rpc.user.UserRpcService',
                'rpc.method': 'findUser', 'gen_ai.response.finish_reasons': ['stop']}
TRACE_EXPECTED = {
    ('fixture-java', 'ai.model.call', ''): MODEL_FIELDS,
    ('fixture-java', 'rag.retrieve', ''): {'business.outcome': 'matched'},
    ('fixture-java', 'mcp.protocol', ''): {'business.outcome': 'protocol_error'},
    ('fixture-java', 'canary-routing', ''): ROUTING_SPAN_FIELDS,
    **{('fixture-python', name, fields['rag.result']): fields for name, fields in PYTHON_CASES},
}


def value(item):
    if isinstance(item, bool):
        return {'boolValue': item}
    if isinstance(item, list):
        return {'arrayValue': {'values': [value(v) for v in item]}}
    if isinstance(item, dict):
        return {'kvlistValue': {'values': attributes(item)}}
    if isinstance(item, int):
        return {'intValue': str(item)}
    return {'stringValue': item}


def attributes(items):
    return [{'key': key, 'value': value(item)} for key, item in items.items()]


def decoded(items):
    def item_value(item):
        if 'arrayValue' in item:
            return [item_value(value) for value in item['arrayValue'].get('values', [])]
        return next(iter(item.values()))
    return {entry['key']: item_value(entry['value']) for entry in items}


def input_logs():
    events = []
    for stage, (service, version, traced) in EXPECTED.items():
        event = {'@timestamp': '2026-11-06T00:00:00.000000000Z',
                 'service': {'name': service, 'version': version, 'environment': 'github-dev', 'private': SECRET},
                 'stage': stage, 'event': 'execution', 'log': {'level': 'INFO'},
                 'elapsed_ms': 7, 'result': 'success', 'message': SECRET, 'private': SECRET}
        if stage == 'java-call':
            event.update(event='http.server.exchange', summary='POST /api/rag/retrievals 200 7ms success',
                         http_method='POST', http_route='/api/rag/retrievals', http_status=200,
                         request_bytes=54, response_bytes=99, request_body_complete=True,
                         response_body_complete=True, request_body='{"topK":3}',
                         response_body='{"code":"200","success":true,"data":{"sourceCount":1}}')
        elif stage == 'python-call':
            event.update(event='ai.model.call', summary='AI patient_analysis finished: success',
                         ai_provider='gcp.gemini', ai_model='fixture-model', ai_usage_available=True,
                         ai_output_tokens=11, ai_input_tokens=SECRET, ai_reasoning_present=False,
                         request_bytes=SECRET, request_body_complete=SECRET,
                         ai_input_summary='prompt_source=nacos; system_characters=100; content_capture=disabled')
        elif stage == 'route-selected':
            event.update(event='traffic.route.decision', summary='traffic route gateway canary selected',
                         **ROUTING_LOG_FIELDS)
        elif stage == 'route-invalid':
            event.update(event='traffic.route.decision', summary=SECRET, traffic_route_mode=SECRET,
                         traffic_route_decision=123, traffic_route_hop='unknown')
        elif stage == 'java-startup':
            # 合法枚举放在其它事件上也不能伪造选路记录。
            event.update(**ROUTING_LOG_FIELDS)
        if traced:
            event.update(trace_id=TRACE, span_id=SPAN)
        events.append(event)
    return events


def prepare(directory):
    directory = Path(directory)
    if directory.is_symlink() or (directory.exists() and any(directory.iterdir())):
        raise ValueError('Synthetic fixture directory must be empty and must not be a symlink')
    directory.mkdir(parents=True, exist_ok=True)
    # 仅放宽本次合成挂载根，不能遍历修改宿主私有目录；bind mount 内非 root UID 需要 x。
    directory.chmod(0o755)
    logs = directory / 'logs'
    logs.mkdir(parents=True)
    logs.chmod(0o755)
    events = input_logs()
    (logs / 'runtime.jsonl').write_text(''.join(json.dumps(event) + '\n' for event in events))
    records = [{'timeUnixNano': '1793923200000000000', 'body': value(SECRET),
                'attributes': attributes(event)} for event in events]
    # 多个服务明确在同一个原始 ResourceLogs 中，不能靠 receiver 预先分服务规避串号。
    grouping = {'resourceLogs': [{'resource': {}, 'scopeLogs': [{'logRecords': records}]}]}
    (directory / 'grouping.jsonl').write_text(json.dumps(grouping) + '\n')
    spans = []
    for name, outcome in (('rag.retrieve', 'matched'), ('mcp.protocol', 'protocol_error')):
        spans.append({'traceId': TRACE, 'spanId': SPAN, 'name': name,
                      'startTimeUnixNano': '1793923200000000000', 'endTimeUnixNano': '1793923200007000000',
                      'attributes': attributes({'business.outcome': outcome, 'private': SECRET, 'gen_ai.response.finish_reasons': [SECRET],
                        'http.request.method': {'secret': SECRET}, 'rpc.service': {'secret': SECRET},
                        'rag.stage': [SECRET], 'db.system.name': SECRET, 'error.type': SECRET,
                        'traffic.route.mode': SECRET, 'traffic.route.decision': 123,
                        'traffic.route.hop': 'unknown', 'traffic.route.grant': SECRET}),
                      'status': {'code': 2, 'message': SECRET},
                      'events': [{'name': SECRET, 'timeUnixNano': '1793923200000000000',
                                  'attributes': attributes({'exception.message': SECRET})}]})
    model_fields = {key: (int(item) if key.startswith('gen_ai.usage.') else item) for key, item in MODEL_FIELDS.items()}
    spans.append({'traceId': TRACE, 'spanId': SPAN, 'name': 'ai.model.call',
                  'startTimeUnixNano': '1793923200000000000', 'endTimeUnixNano': '1793923200007000000',
                  'attributes': attributes({**model_fields, 'gen_ai.input.messages': SECRET,
                                            'gen_ai.output.messages': SECRET, 'gen_ai.usage.cache_read.input_tokens': SECRET,
                                            'fleet.ai.prompt.key': 'https://' + SECRET})})
    spans.append({'traceId': TRACE, 'spanId': SPAN, 'name': 'canary-routing',
                  'startTimeUnixNano': '1793923200000000000', 'endTimeUnixNano': '1793923200007000000',
                  'attributes': attributes({**ROUTING_SPAN_FIELDS, 'traffic.route.grant': SECRET})})
    traces = {'resourceSpans': [{'resource': {'attributes': attributes({
        'service.name': 'fixture-java', 'service.version': '1.2.3',
        'deployment.environment.name': 'github-dev', 'private': SECRET})},
        'scopeSpans': [{'spans': spans}]}]}
    python_spans = []
    for name, fields in PYTHON_CASES:
        python_spans.append({'traceId': TRACE, 'spanId': SPAN, 'name': name,
                             'startTimeUnixNano': '1793923200000000000',
                             'endTimeUnixNano': '1793923200007000000',
                             'attributes': attributes({**fields, 'private': SECRET, 'url.full': SECRET}),
                             'status': {'code': 2 if fields['rag.result'] in {'failed', 'timeout'} else 0}})
    traces['resourceSpans'].append({'resource': {'attributes': attributes({
        'service.name': 'fixture-python', 'service.version': '0.2.4',
        'deployment.environment.name': 'github-dev', 'private': SECRET})},
        'scopeSpans': [{'spans': python_spans}]})
    (directory / 'traces.jsonl').write_text(json.dumps(traces) + '\n')
    (directory / 'otlp_token').write_text('synthetic-fixture-only')
    for path in (logs / 'runtime.jsonl', directory / 'grouping.jsonl',
                 directory / 'traces.jsonl', directory / 'otlp_token'):
        path.chmod(0o644)
    return directory


def read_batches(path):
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def assert_logs(path):
    batches = read_batches(path)
    assert SECRET not in json.dumps(batches), 'secret survived privacy processor'
    seen = {}
    for batch in batches:
        for resource in batch.get('resourceLogs', []):
            metadata = decoded(resource.get('resource', {}).get('attributes', []))
            for scope in resource.get('scopeLogs', []):
                for record in scope.get('logRecords', []):
                    fields = decoded(record.get('attributes', []))
                    stage = fields['stage']
                    name, version, traced = EXPECTED[stage]
                    assert metadata == {'service.name': name, 'service.version': version,
                                        'deployment.environment.name': 'github-dev'}, (stage, metadata)
                    assert not (set(metadata) & set(fields)), 'grouping fields stayed on record'
                    assert record.get('body', {}).get('stringValue', '') == '', 'raw body survived'
                    assert set(fields) <= set(LOG_FIELDS)
                    assert str(fields['duration_ms']) == '7' and fields['outcome'] == 'success'
                    assert fields.get('trace_id') == (TRACE if traced else None)
                    assert fields.get('span_id') == (SPAN if traced else None)
                    assert record.get('traceId', '') == (TRACE if traced else ''), 'missing native TraceID'
                    assert record.get('spanId', '') == (SPAN if traced else ''), 'missing native SpanID'
                    assert int(record.get('severityNumber', 0)) == 9, 'INFO must have native severity 9'
                    assert record.get('severityText') == 'INFO'
                    assert record.get('timeUnixNano') == '1793923200000000000'
                    assert record.get('flags', 0) == 0, 'filelog must not invent trace flags'
                    if stage == 'java-call':
                        assert fields['summary'] == 'POST /api/rag/retrievals 200 7ms success'
                        assert fields['request_body'] == '{"topK":3}'
                        assert fields['http_status'] == '200' and fields['request_body_complete'] is True
                    if stage == 'python-call':
                        assert fields['ai_usage_available'] is True and fields['ai_output_tokens'] == '11'
                        assert not {'ai_input_tokens', 'request_bytes', 'request_body_complete'} & fields.keys()
                    routing = {key: fields[key] for key in ROUTING_LOG_ENUMS if key in fields}
                    if stage == 'route-selected':
                        assert routing == ROUTING_LOG_FIELDS
                        assert fields['event'] == 'traffic.route.decision'
                        assert fields['summary'] == 'traffic route gateway canary selected'
                    else:
                        assert not routing, (stage, routing)
                    if stage == 'route-invalid':
                        assert 'summary' not in fields
                    seen[stage] = seen.get(stage, 0) + 1
    assert seen == {stage: 1 for stage in EXPECTED}, seen


def assert_traces(path):
    batches = read_batches(path)
    assert SECRET not in json.dumps(batches), 'secret survived span cleanup'
    seen = {}
    for batch in batches:
        for resource in batch.get('resourceSpans', []):
            metadata = decoded(resource['resource']['attributes'])
            service = metadata['service.name']
            assert service in {'fixture-java', 'fixture-python'}
            assert metadata == {'service.name': service,
                                'service.version': '1.2.3' if service == 'fixture-java' else '0.2.4',
                                'deployment.environment.name': 'github-dev'}
            for scope in resource.get('scopeSpans', []):
                for span in scope.get('spans', []):
                    fields = decoded(span.get('attributes', []))
                    # OTLP JSON 的 intValue 是字符串；保持整数比较明确。
                    if 'http.response.status_code' in fields:
                        fields['http.response.status_code'] = int(fields['http.response.status_code'])
                    key = (service, span['name'], fields.get('rag.result', ''))
                    assert key not in seen, 'duplicate fixture span'
                    seen[key] = fields
                    assert span.get('status', {}).get('message', '') == ''
                    assert all(event['name'] == 'event' and not event.get('attributes')
                               for event in span.get('events', []))
    assert seen == TRACE_EXPECTED, seen


def boundary_inputs():
    """字面量期望覆盖等级、非法关联和缺关联；不读取任何应用文件。"""
    cases = [
        ('trace', TRACE, SPAN, 'TRACE', True, 1),
        ('debug', TRACE, SPAN, 'DEBUG', True, 5),
        ('info', TRACE, SPAN, 'INFO', True, 9),
        ('warn', TRACE, SPAN, 'WARN', True, 13),
        ('error', TRACE, SPAN, 'ERROR', True, 17),
        ('fatal', TRACE, SPAN, 'FATAL', True, 21),
        ('unknown-level', TRACE, SPAN, SECRET, True, 0),
        ('level-type', TRACE, SPAN, 123, True, 0),
        ('short-trace', '0123', SPAN, 'INFO', False, 9),
        ('long-span', TRACE, SPAN + '0', 'INFO', False, 9),
        ('non-hex', 'g' * 32, SPAN, 'INFO', False, 9),
        ('upper-hex', TRACE.upper(), SPAN, 'INFO', False, 9),
        ('zero-trace', '0' * 32, SPAN, 'INFO', False, 9),
        ('zero-span', TRACE, '0' * 16, 'INFO', False, 9),
        ('missing-span', TRACE, None, 'INFO', False, 9),
        ('wrong-type', 123, SPAN, 'INFO', False, 9),
        ('startup', None, None, 'INFO', False, 9),
    ]
    events, expected = [], {}
    for stage, trace, span, level, traced, severity in cases:
        event = offset_event(stage)
        event['log']['level'] = level
        if trace is not None:
            event['trace_id'] = trace
        if span is not None:
            event['span_id'] = span
        events.append(event)
        expected[stage] = (TRACE if traced else '', SPAN if traced else '', severity,
                           level if severity else '', traced, 0)
    return events, expected


def assert_boundaries(batches, expected):
    assert SECRET not in json.dumps(batches), 'unknown level/body leaked'
    seen = {}
    for batch in batches:
        for resource in batch.get('resourceLogs', []):
            metadata = decoded(resource.get('resource', {}).get('attributes', []))
            assert metadata == {'service.name': 'fixture-java', 'service.version': '1.2.3',
                                'deployment.environment.name': 'github-dev'}
            for scope in resource.get('scopeLogs', []):
                for record in scope.get('logRecords', []):
                    fields = decoded(record.get('attributes', []))
                    stage = fields['stage']
                    trace, span, severity, text, aliases, flags = expected[stage]
                    assert record.get('traceId', '') == trace, (stage, 'native trace')
                    assert record.get('spanId', '') == span, (stage, 'native span')
                    assert fields.get('trace_id') == (trace if aliases else None), (stage, 'trace alias')
                    assert fields.get('span_id') == (span if aliases else None), (stage, 'span alias')
                    assert int(record.get('severityNumber', 0)) == severity, (stage, 'severity number')
                    assert record.get('severityText', '') == text, (stage, 'severity text')
                    assert int(record.get('flags', 0)) == flags, (stage, 'flags')
                    assert record.get('timeUnixNano') == '1794182400000000000', (stage, 'timestamp')
                    assert record.get('body', {}).get('stringValue', '') == ''
                    assert set(fields) <= set(LOG_FIELDS)
                    seen[stage] = seen.get(stage, 0) + 1
    assert seen == {stage: 1 for stage in expected}, seen


def run_log_boundaries(directory):
    events, expected = boundary_inputs()
    source = directory / 'logs' / 'boundaries.jsonl'
    source.write_text(''.join(json.dumps(event) + '\n' for event in events))
    source.chmod(0o644)
    overlay = {'receivers': {'filelog/runtime': {
        'include': ['/fixture/logs/boundaries.jsonl'], 'start_at': 'beginning'}},
        'service': {'pipelines': {'logs': {'exporters': ['file/assertion']}}}}
    captured, server, thread = [], None, None
    if COLLECTOR_BIN is not None:
        # 本机二进制另验真实 OTLP/HTTP JSON 出站；只绑定本次随机 loopback 端口。
        class Sink(BaseHTTPRequestHandler):
            def do_POST(self):
                assert self.path == '/v1/logs'
                assert self.headers.get('Content-Type') == 'application/json'
                captured.append(json.loads(self.rfile.read(int(self.headers['Content-Length']))))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{}')

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(('127.0.0.1', 0), Sink)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        overlay['exporters'] = {'otlp_http/assertion': {
            'endpoint': 'http://127.0.0.1:' + str(server.server_port),
            'encoding': 'json', 'compression': 'none', 'timeout': '1s',
            'sending_queue': {'enabled': False}, 'retry_on_failure': {'enabled': False}}}
        overlay['service']['pipelines']['logs']['exporters'].append('otlp_http/assertion')

    def assertion(path):
        assert_boundaries(read_batches(path), expected)
        if server is not None:
            assert_boundaries(captured, expected)

    try:
        native_case(directory, 'log-boundaries', 'collector-agent.yaml', overlay, assertion)
    finally:
        if server is not None:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
    records = [{'timeUnixNano': '1794182400000000000', 'attributes': attributes(event)} for event in events]
    for stage, top_trace, top_span, alias_trace, alias_span, aliases in [
            ('native-match', TRACE, SPAN, TRACE, SPAN, True),
            ('native-mismatch', TRACE, SPAN, '1' * 32, '2' * 16, True),
            ('native-invalid-alias', TRACE, SPAN, '0' * 32, SPAN, True),
            ('partial-native', '1' * 32, '', TRACE, SPAN, True)]:
        event = offset_event(stage)
        event.update(trace_id=alias_trace, span_id=alias_span)
        records.append({'timeUnixNano': '1794182400000000000', 'traceId': top_trace, 'spanId': top_span,
                        'flags': 1, 'attributes': attributes(event)})
        expected[stage] = (TRACE, SPAN, 9, 'INFO', aliases, 1)
    grouping = directory / 'boundaries-grouping.jsonl'
    grouping.write_text(json.dumps({'resourceLogs': [{'resource': {}, 'scopeLogs': [{'logRecords': records}]}]}) + '\n')
    grouping.chmod(0o644)
    native_case(directory, 'log-boundaries-native', 'collector-agent.yaml', {
        'receivers': {'otlp_json_file/fixture': {'include': ['/fixture/boundaries-grouping.jsonl'], 'start_at': 'beginning'}},
        'service': {'pipelines': {'logs': {'receivers': ['otlp_json_file/fixture'],
                                         'exporters': ['file/assertion']}}}},
        lambda path: assert_boundaries(read_batches(path), expected))


def assert_certificates(path):
    batches = read_batches(path)
    assert SECRET not in json.dumps(batches), 'certificate subject or issuer survived'
    seen = {}
    for batch in batches:
        for resource in batch.get('resourceMetrics', []):
            for scope in resource.get('scopeMetrics', []):
                for metric in scope.get('metrics', []):
                    assert (metric['name'], metric['unit']) == ('tlscheck.time_left', 's'), metric['name']
                    for point in metric['gauge']['dataPoints']:
                        fields = decoded(point.get('attributes', []))
                        assert set(fields) == {'server'}, fields
                        seen[fields['server']] = int(point['asInt'])
    assert set(seen) == set(CERTIFICATES), seen
    for name, (_, days) in CERTIFICATES.items():
        assert days * 86400 - 600 < seen[name] <= days * 86400, (name, seen[name])


def run_certificates(directory):
    """四个只在回环上的 TLS 端口各用一张合成证书，按正式配置去量：标签只剩 server，剩余时间与各自的证书一致。"""
    # 四个探测口同时占着再一起放开，保证端口互不相同。
    probes = [socket.create_server(('127.0.0.1', 0)) for _ in CERTIFICATES]
    addresses = [f'127.0.0.1:{probe.getsockname()[1]}' for probe in probes]
    for probe in probes:
        probe.close()
    servers, variables = {}, {}
    for (name, (variable, days)), address in zip(CERTIFICATES.items(), addresses):
        certificate, key = directory / f'{name}.pem', directory / f'{name}.key'
        subprocess.run(['openssl', 'req', '-x509', '-nodes', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
                        '-subj', '/CN=' + SECRET, '-days', str(days), '-out', str(certificate), '-keyout', str(key)],
                       check=True, capture_output=True)
        for path in (certificate, key):
            path.chmod(0o644)
        variables[variable] = address
        servers['otlp/' + name] = {'protocols': {'http': {'endpoint': address, 'tls': {
            'cert_file': f'/fixture/{name}.pem', 'key_file': f'/fixture/{name}.key'}}}}
    idle = {'receivers': list(servers), 'exporters': ['file/unused']}
    native_case(directory, 'certificates', 'collector.yaml', {
        'receivers': {**servers, 'tls_check': {'collection_interval': '1s'}},
        'exporters': {'file/unused': {'path': '/output/unused.jsonl', 'format': 'json'}},
        'service': {'pipelines': {'traces': idle, 'logs': idle, 'metrics': {'exporters': ['file/assertion']}}}},
        assert_certificates, variables=variables)


def native_case(directory, case, base, overlay, assertion, *, offsets=None, after_start=None, variables=None):
    overlay.setdefault('service', {}).setdefault('telemetry', {})['metrics'] = {'level': 'none'}
    output = directory / f'output-{case}'
    output.mkdir(mode=0o777)
    output.chmod(0o777)  # 仅临时合成输出，允许固定镜像的非 root UID 写入。
    overlay.setdefault('exporters', {})['file/assertion'] = {
        'path': '/output/events.jsonl', 'format': 'json', 'flush_interval': '100ms'}
    overlay_path = directory / f'{case}.json'
    overlay_path.write_text(json.dumps(overlay))
    overlay_path.chmod(0o644)
    offsets = offsets or directory / f'offsets-{case}'
    offsets.mkdir(mode=0o700, exist_ok=True)
    name = 'fleet-observability-fixture-' + uuid.uuid4().hex[:12]
    common = ['docker', 'run', '--rm', '--name', name, '--network', 'none', '--read-only',
              '--user', f'{os.getuid()}:{os.getgid()}',
              '--cap-drop', 'ALL', '-e', 'FLEET_LOG_DIR=/fixture/logs',
              '-e', 'FLEET_LOG_STATE_DIR=/offsets',
              '-e', 'OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:9', '-e', 'FLEET_OTLP_TOKEN=synthetic',
              '-e', 'GITHUB_ES_URL=http://127.0.0.1:9', '-e', 'GITHUB_ES_API_KEY=synthetic',
              *(part for key, item in (variables or {}).items() for part in ('-e', f'{key}={item}')),
              '-v', f'{ROOT}:/config:ro', '-v', f'{directory}:/fixture:ro',
              '-v', f'{directory / "otlp_token"}:/run/secrets/otlp_token:ro',
              '-v', f'{offsets}:/offsets:rw',
              '-v', f'{output}:/output:rw']
    command = common + [IMAGE, '--config=/config/' + base, '--config=/fixture/' + overlay_path.name]
    environment = None
    if COLLECTOR_BIN is not None:
        # 已安装固定版本也可回放；仅文件receiver/exporter启动，不读取用户应用日志。
        environment = dict(os.environ, FLEET_LOG_DIR=str(directory / 'logs'),
                           FLEET_LOG_STATE_DIR=str(offsets),
                           OTEL_EXPORTER_OTLP_ENDPOINT='http://127.0.0.1:9', FLEET_OTLP_TOKEN='synthetic',
                           GITHUB_ES_URL='http://127.0.0.1:9', GITHUB_ES_API_KEY='synthetic', **(variables or {}))
        local_base = directory / f'{case}-base.yaml'
        local_base.write_text((ROOT / base).read_text().replace('/run/secrets/otlp_token', str(directory / 'otlp_token')))
        overlay_path.write_text(json.dumps(overlay).replace('/output/', str(output) + '/').replace('/fixture/', str(directory) + '/'))
        command = [str(COLLECTOR_BIN), '--config=' + str(local_base), '--config=' + str(overlay_path)]
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=environment)
    deadline = time.monotonic() + 30
    failed = False
    try:
        if after_start is not None:
            after_start(process)
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise AssertionError('Collector exited: ' + process.communicate()[0])
            try:
                assertion(output / 'events.jsonl')
                print('PASS native Collector:', case)
                return
            except (FileNotFoundError, json.JSONDecodeError, AssertionError):
                time.sleep(0.1)
        raise AssertionError(f'Collector fixture {case} produced no valid output')
    except Exception:
        failed = True
        raise
    finally:
        if COLLECTOR_BIN is None:
            subprocess.run(['docker', 'stop', '--time', '3', name], capture_output=True, timeout=10)
        else:
            process.terminate()
        try:
            logs, _ = process.communicate(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            logs, _ = process.communicate()
        # 回放失败后主动停止可能正常退出，仍需保留合成 fixture 的 processor 诊断。
        if failed or process.returncode not in (0, None):
            print(logs)


def offset_event(stage):
    """仅合成文件输入；stage 能区分初装历史、在线和停机期间追加的记录。"""
    return {'@timestamp': '2026-11-09T00:00:00.000000000Z',
            'service': {'name': 'fixture-java', 'version': '1.2.3', 'environment': 'github-dev'},
            'stage': stage, 'event': 'http.server.exchange', 'log': {'level': 'INFO'},
            'summary': 'GET /api/fixture 200 7ms success', 'elapsed_ms': 7, 'result': 'success',
            'http_method': 'GET', 'http_route': '/api/fixture', 'http_status': 200,
            'private': SECRET, 'message': SECRET}


def assert_offset_records(path, expected):
    batches = read_batches(path)
    assert SECRET not in json.dumps(batches), 'secret survived resumed filelog'
    stages = []
    for batch in batches:
        for resource in batch.get('resourceLogs', []):
            assert decoded(resource.get('resource', {}).get('attributes', [])) == {
                'service.name': 'fixture-java', 'service.version': '1.2.3',
                'deployment.environment.name': 'github-dev'}
            for scope in resource.get('scopeLogs', []):
                for record in scope.get('logRecords', []):
                    assert record.get('body', {}).get('stringValue', '') == ''
                    fields = decoded(record.get('attributes', []))
                    assert fields['event'] == 'http.server.exchange'
                    stages.append(fields['stage'])
    assert sorted(stages) == sorted(expected), 'resumed filelog duplicated, skipped or replayed records'


def run_offset_resume(directory):
    logs = directory / 'restart-logs'
    logs.mkdir(mode=0o755)
    source = logs / 'runtime.jsonl'
    # 首段超过默认 fingerprint 长度，停机追加不能改变既有文件身份。
    initial = ''.join(json.dumps(offset_event(f'initial-history-{i}')) + '\n' for i in range(8))
    assert len(initial.encode()) > 2048
    source.write_text(initial)
    source.chmod(0o644)
    offsets = directory / 'offsets-restart'

    def overlay():
        return {'receivers': {'filelog/runtime': {'include': ['/fixture/restart-logs/*.jsonl'], 'poll_interval': '100ms'}},
                'service': {'pipelines': {'logs': {'exporters': ['file/assertion']}}}}

    def append_live(process):
        # 等固定 receiver 的初次扫描；若首轮尚未识别文件，后面的 online 断言会失败而不能假绿。
        time.sleep(1)
        assert process.poll() is None, 'initial offset collector exited'
        with source.open('a') as stream:
            stream.write(json.dumps(offset_event('online-before-stop')) + '\n')

    native_case(directory, 'offset-seed', 'collector-agent.yaml', overlay(),
                lambda path: assert_offset_records(path, ['online-before-stop']),
                offsets=offsets, after_start=append_live)
    files = list(offsets.iterdir())
    assert files and all(path.is_file() and path.stat().st_mode & 0o077 == 0 for path in files), 'offset files must remain private'
    # native_case 已正常停止 Collector 并释放 storage；离线追加尚未被任何 receiver 读取。
    unread = ['offline-first', 'offline-second']
    with source.open('a') as stream:
        for stage in unread:
            stream.write(json.dumps(offset_event(stage)) + '\n')
    native_case(directory, 'offset-resume', 'collector-agent.yaml', overlay(),
                lambda path: assert_offset_records(path, unread), offsets=offsets)
    print('PASS persisted offsets: initial history skipped; offline records=2; duplicates=0')


def run_native(directory):
    native_case(directory, 'filelog', 'collector-agent.yaml', {
        'receivers': {'filelog/runtime': {'start_at': 'beginning'}},
        'service': {'pipelines': {'logs': {'exporters': ['file/assertion']}}}}, assert_logs)
    native_case(directory, 'same-batch', 'collector-agent.yaml', {
        'receivers': {'otlp_json_file/fixture': {'include': ['/fixture/grouping.jsonl'], 'start_at': 'beginning'}},
        'service': {'pipelines': {'logs': {'receivers': ['otlp_json_file/fixture'],
                                         'exporters': ['file/assertion']}}}}, assert_logs)
    # 回放实际 filelog 输出，另外只在合成反例上恢复非法字段，分别验证两道边界。
    batches = read_batches(directory / 'output-filelog' / 'events.jsonl')
    for batch in batches:
        for resource in batch['resourceLogs']:
            for scope in resource['scopeLogs']:
                for record in scope['logRecords']:
                    stage = decoded(record['attributes'])['stage']
                    if stage == 'route-invalid':
                        record['attributes'] += attributes({'summary': SECRET, 'traffic_route_mode': SECRET,
                                                            'traffic_route_decision': False, 'traffic_route_hop': 'unknown'})
                    elif stage == 'java-startup':
                        record['attributes'] += attributes(ROUTING_LOG_FIELDS)
    central_logs = directory / 'central-logs.jsonl'
    central_logs.write_text(''.join(json.dumps(batch) + '\n' for batch in batches))
    central_logs.chmod(0o644)
    native_case(directory, 'central-logs', 'collector.yaml', {
        'receivers': {'otlp_json_file/fixture': {'include': ['/fixture/central-logs.jsonl'], 'start_at': 'beginning'}},
        'exporters': {'file/unused': {'path': '/output/unused-traces.jsonl', 'format': 'json'}},
        'service': {'pipelines': {'logs': {'receivers': ['otlp_json_file/fixture'], 'exporters': ['file/assertion']},
                                  'traces': {'receivers': ['otlp_json_file/fixture'], 'exporters': ['file/unused']}}}}, assert_logs)
    native_case(directory, 'business-spans', 'collector.yaml', {
        'receivers': {'otlp_json_file/fixture': {'include': ['/fixture/traces.jsonl'], 'start_at': 'beginning'}},
        'exporters': {'file/unused': {'path': '/output/unused-logs.jsonl', 'format': 'json'}},
        'service': {'pipelines': {'traces': {'receivers': ['otlp_json_file/fixture'],
                                           'exporters': ['file/assertion']},
                                  'logs': {'receivers': ['otlp_json_file/fixture'],
                                           'exporters': ['file/unused']}}}}, assert_traces)
    run_certificates(directory)
    run_offset_resume(directory)
    run_log_boundaries(directory)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--prepare-only', type=Path, help='只生成合成 fixture；不代表原生验证通过')
    parser.add_argument('--collector-bin', type=Path, help='复用已核固定0.164.0的本机二进制；不安装工具')
    args = parser.parse_args()
    if args.collector_bin:
        COLLECTOR_BIN = args.collector_bin.resolve(strict=True)
        version = subprocess.run([str(COLLECTOR_BIN), '--version'], check=True, text=True, capture_output=True).stdout
        if '0.164.0' not in version:
            raise ValueError('Collector fixture requires pinned 0.164.0')
    if args.prepare_only:
        prepare(args.prepare_only)
        print('Prepared synthetic fixtures only; native Collector was not run')
    else:
        with tempfile.TemporaryDirectory(prefix='fleet-collector-fixture-') as temporary:
            run_native(prepare(temporary))
