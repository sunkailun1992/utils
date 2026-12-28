"""OpenBao（服务身份签发方，第一期）运维文件的静态检查：服务端配置模板、两种监听、离线根给中间 CA 签名用的扩展。

只读文本，不连 OpenBao、不跑 terraform，CI 也能跑；真实生效以 NAS 上 bao status、读回与 terraform plan 无差异为准。
"""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

OPENBAO = Path(__file__).resolve().parents[1] / 'openbao'


def text(*parts):
    return OPENBAO.joinpath(*parts).read_text(encoding='utf-8')


def has_stanza(source, header):
    return re.search(re.escape(header) + r'\s*\{', source) is not None


def stanza(source, header) -> str:
    """返回以 header 开头的 HCL 块正文（按花括号配对）；没有就判失败。"""
    match = re.search(re.escape(header) + r'\s*\{', source)
    if not match:
        raise AssertionError('缺少 ' + header)
    depth, start = 1, match.end()
    for index in range(start, len(source)):
        depth += {'{': 1, '}': -1}.get(source[index], 0)
        if depth == 0:
            return source[start:index]
    raise AssertionError(header + ' 的花括号不配对')


def setting(block, name) -> str:
    match = re.search(r'(?m)^\s*' + name + r'\s*=\s*(.+?)\s*$', block)
    return match.group(1) if match else ''


class OpenBaoServerConfigTests(unittest.TestCase):
    def setUp(self):
        self.config = text('config', 'openbao.hcl.template')

    def test_postgresql_storage_without_credentials_in_the_file(self):
        storage = stanza(self.config, 'storage "postgresql"')
        # 连接串（含口令）只由环境变量 BAO_PG_CONNECTION_URL 给出
        self.assertNotIn('connection_url', storage)
        self.assertEqual(setting(storage, 'ha_enabled'), '"false"')
        self.assertIn('BAO_PG_CONNECTION_URL', self.config)

    def test_storage_opens_fewer_connections_than_the_database_role_allows(self):
        # 不写 max_parallel 就是 128。解封时 64 个线程同时读租约，超过角色的连接上限（NAS 上是 10）就解封失败，每 5 秒重来一次
        middleware = OPENBAO.parent / 'compose/middleware/init/openbao/openbao.hcl.template'
        for config in (self.config, middleware.read_text(encoding='utf-8')):
            limit = setting(stanza(config, 'storage "postgresql"'), 'max_parallel')
            self.assertRegex(limit, r'^"\d+"$')
            self.assertLess(int(limit.strip('"')), 10)
            # 事务的并发由 OpenBao 压到 max_parallel - 1；小于 3 时它不压，事务会把连接占满
            self.assertGreaterEqual(int(limit.strip('"')), 3)

    def test_static_seal_reads_the_key_from_a_file(self):
        seal = stanza(self.config, 'seal "static"')
        self.assertRegex(setting(seal, 'current_key'), r'^"file:///openbao/seal/[^"]+\.key"$')
        self.assertTrue(setting(seal, 'current_key_id'))

    def test_audit_device_is_declared_in_the_file_not_enabled_over_the_api(self):
        audit = stanza(self.config, 'audit "file" "file"')
        self.assertRegex(audit, r'file_path\s*=\s*"/openbao/audit/[^"]+"')
        self.assertNotIn('unsafe_allow_api_audit_creation', self.config)

    def test_ui_plugin_directory_and_api_address(self):
        self.assertEqual(setting(self.config, 'ui'), 'true')
        self.assertEqual(setting(self.config, 'plugin_directory'), '"/openbao/plugins"')
        self.assertEqual(setting(self.config, 'api_addr'), '"https://openbao.github-dev.internal:18200"')

    def test_no_listener_in_the_main_file(self):
        # 监听单独成文件：首次启动用回环明文，第 4 步换成对外 TLS
        self.assertFalse(has_stanza(self.config, 'listener "tcp"'))


class OpenBaoListenerTests(unittest.TestCase):
    def test_bootstrap_listener_is_loopback_plaintext_only(self):
        listener = stanza(text('config', 'listener-bootstrap.hcl'), 'listener "tcp"')
        self.assertEqual(setting(listener, 'address'), '"127.0.0.1:8200"')
        self.assertEqual(setting(listener, 'tls_disable'), 'true')

    def test_tls_listener_uses_the_agent_rendered_certificate(self):
        listener = stanza(text('config', 'listener-tls.hcl'), 'listener "tcp"')
        self.assertEqual(setting(listener, 'address'), '"0.0.0.0:8200"')
        self.assertEqual(setting(listener, 'tls_cert_file'), '"/openbao/tls/server.pem"')
        self.assertEqual(setting(listener, 'tls_key_file'), '"/openbao/tls/server.key"')
        self.assertNotIn('tls_disable', listener)
        # 证书认证要客户端证书：监听只请求、不在 TLS 层校验，交给证书认证方法（AppRole 首登不带客户端证书）
        self.assertNotIn('tls_require_and_verify_client_cert', listener)
        self.assertNotIn('tls_disable_client_certs', listener)



class OpenBaoAgentAndBrowserListenerTests(unittest.TestCase):
    def test_browser_listener_uses_the_mkcert_certificate_without_client_certificates(self):
        listener = stanza(text('config', 'listener-ui.hcl'), 'listener "tcp"')
        self.assertEqual(setting(listener, 'address'), '"0.0.0.0:8210"')
        self.assertEqual(setting(listener, 'tls_cert_file'), '"/openbao/tls-ui/ui.pem"')
        self.assertEqual(setting(listener, 'tls_key_file'), '"/openbao/tls-ui/ui.key"')
        self.assertEqual(setting(listener, 'tls_min_version'), '"tls12"')
        # 浏览器端口不做证书认证：不请求客户端证书，免得浏览器弹选证书的框
        self.assertEqual(setting(listener, 'tls_disable_client_certs'), 'true')

    def test_agent_logs_in_with_its_approle_files_and_keeps_the_secret_id(self):
        agent = text('agent', 'agent.hcl')
        vault = stanza(agent, 'vault')
        self.assertEqual(setting(vault, 'address'), '"https://orb-openbao:8200"')
        self.assertEqual(setting(vault, 'ca_cert'), '"/openbao/tls/ca.pem"')
        self.assertEqual(setting(vault, 'tls_server_name'), '"openbao.github-dev.internal"')
        method = stanza(agent, 'method "approle"')
        self.assertEqual(setting(method, 'role_id_file_path'), '"/openbao/agent/auth/role_id"')
        self.assertEqual(setting(method, 'secret_id_file_path'), '"/openbao/agent/auth/secret_id"')
        # dev 的 secret_id 不过期、不限次数，Agent 重启后还要再读
        self.assertEqual(setting(method, 'remove_secret_id_file_after_reading'), 'false')
        self.assertEqual(setting(stanza(agent, 'template_config'), 'exit_on_retry_failure'), 'true')
        self.assertNotRegex(agent, r'\b\d{1,3}(\.\d{1,3}){3}\b')

    def test_agent_renders_the_server_certificate_with_its_identity_and_reloads_openbao(self):
        template = stanza(text('agent', 'agent.hcl'), 'template')
        self.assertRegex(template, r'pkiCert "pki/issue/openbao" "common_name=openbao\.github-dev\.internal"')
        self.assertIn('"uri_sans=spiffe://github-dev/openbao"', template)
        self.assertIn('"ttl=720h"', template)
        self.assertNotIn('ip_sans', template)
        # 目的文件是 pkiCert 的缓存：证书、CA、私钥都要在里面，重启时才不重签（OpenBao 模板文档）；只给 Agent 读
        self.assertEqual(setting(template, 'destination'), '"/openbao/tls/agent-cache.pem"')
        self.assertEqual(setting(template, 'perms'), '"0600"')
        self.assertIn('{{ .Cert }}{{ .CA }}{{ .Key }}', template)
        # 叶子证书在前、中间 CA 追加在后（Go 取第一张当叶子）
        self.assertLess(template.index('.Cert | writeToFile "/openbao/tls/server.pem"'),
                        template.index('.CA | writeToFile "/openbao/tls/server.pem"'))
        self.assertIn('.CA | writeToFile "/openbao/tls/server.pem" "" "" "0644" "append"', template)
        self.assertIn('.Key | writeToFile "/openbao/tls/server.key" "" "" "0600"', template)
        # 与 OpenBao 共用进程命名空间：PID 1 是 OpenBao 容器的 dumb-init，SIGHUP 转给 bao server 重读证书
        self.assertEqual(setting(stanza(template, 'exec'), 'command'), '["/bin/kill", "-HUP", "1"]')


def service(name):
    """compose.example.yaml 里一个服务的正文（按缩进截取）。"""
    lines = text('compose.example.yaml').splitlines()
    body = []
    for line in lines[lines.index(f'  {name}:') + 1:]:
        if line.strip() and len(line) - len(line.lstrip()) <= 2:
            break
        body.append(line)
    return '\n'.join(body) + '\n'


class ComposeExampleTests(unittest.TestCase):
    def test_openbao_publishes_the_service_port_and_the_browser_port(self):
        openbao = service('orb-openbao')
        self.assertIn('- "18200:8200"', openbao)
        self.assertIn('- "18210:8210"', openbao)
        self.assertIn('- ./openbao/tls:/openbao/tls:ro\n', openbao)
        self.assertIn('- ./openbao/tls-ui:/openbao/tls-ui:ro\n', openbao)
        # 初始化输出在部署第 5 步后删了，不再挂载
        self.assertNotIn('/openbao/init', openbao)
        # 数据库连接串只在私有 env 文件里
        self.assertIn('- ./openbao/openbao.env', openbao)

    def test_agent_shares_the_process_namespace_and_only_writes_the_tls_directory(self):
        agent = service('orb-openbao-agent')
        self.assertIn('image: openbao/openbao:2.7.4\n', agent)
        self.assertIn('pull_policy: never', agent)
        self.assertIn('pid: "service:orb-openbao"', agent)
        self.assertIn('command: ["agent", "-config=/openbao/agent/config/agent.hcl"]', agent)
        self.assertIn('- ./openbao/tls:/openbao/tls\n', agent)
        self.assertIn('- ./openbao/agent/config:/openbao/agent/config:ro\n', agent)
        self.assertIn('- ./openbao/agent/auth:/openbao/agent/auth:ro\n', agent)
        self.assertIn('condition: service_healthy', agent)
        self.assertIn('cap_drop: ["ALL"]', agent)
        self.assertIn('security_opt: ["no-new-privileges:true"]', agent)
        self.assertNotIn('ports:', agent)

    def test_compose_example_holds_no_secrets_or_private_addresses(self):
        source = text('compose.example.yaml')
        addresses = set(re.findall(r'\b\d{1,3}(?:\.\d{1,3}){3}\b', source))
        self.assertLessEqual(addresses, {'127.0.0.1'})
        self.assertNotRegex(source, r'(?i)(password|secret|token|connection_url)\s*[:=]\s*\S{6,}')


def openssl():
    """优先用 Homebrew 的 openssl@3（离线根仪式用它），CI 上用系统的 openssl。"""
    preferred = Path('/opt/homebrew/opt/openssl@3/bin/openssl')
    return str(preferred) if preferred.exists() else shutil.which('openssl')


class OfflineRootExtensionTests(unittest.TestCase):
    def test_root_is_a_ca_for_signing_certificates_and_crls_only(self):
        root = text('ca', 'root.cnf')
        section = root.split('[ v3_root ]', 1)[1]
        self.assertRegex(section, r'(?m)^basicConstraints\s*=\s*critical,\s*CA:TRUE\s*$')
        self.assertRegex(section, r'(?m)^keyUsage\s*=\s*critical,\s*keyCertSign,\s*cRLSign\s*$')

    def test_intermediate_is_constrained_to_the_trust_domain_and_cannot_issue_cas(self):
        ext = text('ca', 'intermediate-ext.cnf')
        self.assertRegex(ext, r'(?m)^basicConstraints\s*=\s*critical,\s*CA:TRUE,\s*pathlen:0\s*$')
        self.assertRegex(ext, r'(?m)^keyUsage\s*=\s*critical,\s*keyCertSign,\s*cRLSign\s*$')
        self.assertRegex(ext, r'(?m)^nameConstraints\s*=\s*critical,\s*permitted;DNS:github-dev\.internal,\s*'
                              r'permitted;URI:github-dev\s*$')

    @unittest.skipIf(openssl() is None, '没有 openssl')
    def test_openssl_signs_an_intermediate_with_these_extensions(self):
        tool = openssl()
        with tempfile.TemporaryDirectory() as work:
            w = Path(work)

            def run(*args):
                subprocess.run([tool, *args], cwd=w, check=True, capture_output=True, text=True)

            run('genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256', '-out', 'root.key')
            run('req', '-x509', '-new', '-key', 'root.key', '-sha256', '-days', '2', '-config',
                str(OPENBAO / 'ca' / 'root.cnf'), '-out', 'root.pem')
            run('genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256', '-out', 'int.key')
            run('req', '-new', '-key', 'int.key', '-subj', '/CN=throwaway intermediate', '-out', 'int.csr')
            run('x509', '-req', '-in', 'int.csr', '-CA', 'root.pem', '-CAkey', 'root.key', '-CAcreateserial', '-days', '1',
                '-sha256', '-extfile', str(OPENBAO / 'ca' / 'intermediate-ext.cnf'), '-extensions', 'v3_intermediate',
                '-out', 'int.pem')
            shown = subprocess.run([tool, 'x509', '-in', 'int.pem', '-noout', '-text'], cwd=w, check=True,
                                   capture_output=True, text=True).stdout
            self.assertRegex(shown, r'Basic Constraints: critical\s+CA:TRUE, pathlen:0')
            self.assertRegex(shown, r'Name Constraints: critical\s+Permitted:\s+DNS:github-dev\.internal\s+URI:github-dev')
            verify = subprocess.run([tool, 'verify', '-CAfile', 'root.pem', 'int.pem'], cwd=w, capture_output=True, text=True)
            self.assertEqual(verify.returncode, 0, verify.stdout + verify.stderr)


TF = OPENBAO / 'terraform'
# 第一期的 8 个 Dubbo 服务与第二期的网关（同样有证书认证与 AppRole）。
SERVICES = ['user', 'ai', 'ai-agent', 'ai-memory', 'mcp', 'message', 'rag', 'report', 'gateway']


def tf_source():
    return '\n'.join(p.read_text(encoding='utf-8') for p in sorted(TF.glob('*.tf')))


def tf_block(kind, name):
    return stanza(tf_source(), f'resource "{kind}" "{name}"')


def attr(block, name):
    return setting(block, name)


class OpenBaoTerraformTests(unittest.TestCase):
    def test_services_are_the_eight_dubbo_services_and_the_gateway(self):
        match = re.search(r'services\s*=\s*\[([^\]]*)\]', tf_source())
        self.assertIsNotNone(match)
        self.assertEqual(re.findall(r'"([^"]+)"', match.group(1)), SERVICES)

    def test_service_signing_roles_match_the_contract_the_client_was_tested_against(self):
        role = tf_block('vault_pki_secret_backend_role', 'service')
        self.assertEqual(attr(role, 'for_each'), 'toset(local.services)')
        self.assertEqual(attr(role, 'allowed_uri_sans'), '["spiffe://${local.trust_domain}/${each.key}"]')
        self.assertEqual(attr(role, 'allowed_domains'), '[each.key, "${each.key}.${local.trust_domain}.internal"]')
        for name, value in (('allow_bare_domains', 'true'), ('allow_subdomains', 'false'), ('allow_glob_domains', 'false'),
                            ('allow_any_name', 'false'), ('allow_localhost', 'false'), ('allow_ip_sans', 'false'),
                            ('enforce_hostnames', 'true'), ('key_type', '"ec"'), ('key_bits', '256'),
                            ('ttl', '"86400"'), ('max_ttl', '"86400"'), ('server_flag', 'true'), ('client_flag', 'true'),
                            ('no_store', 'false')):
            self.assertEqual(attr(role, name), value, name)

    def test_openbao_server_role_has_its_identity_and_dns_names_but_no_ip(self):
        # 浏览器走 18210 的 mkcert 证书后，18200 的证书只给各服务（按 SPIFFE 身份核对）与工具（按服务器名）用，不带 IP SAN
        role = tf_block('vault_pki_secret_backend_role', 'openbao')
        self.assertEqual(attr(role, 'name'), '"openbao"')
        self.assertEqual(attr(role, 'allowed_uri_sans'), '["spiffe://${local.trust_domain}/openbao"]')
        self.assertEqual(attr(role, 'allowed_domains'), '["openbao", "openbao.${local.trust_domain}.internal"]')
        self.assertEqual(attr(role, 'allow_ip_sans'), 'false')
        self.assertEqual(attr(role, 'allow_subdomains'), 'false')
        self.assertEqual(attr(role, 'server_flag'), 'true')
        self.assertEqual(attr(role, 'client_flag'), 'false')
        self.assertEqual(attr(role, 'key_type'), '"ec"')
        # 30 天
        self.assertEqual(attr(role, 'ttl'), '"2592000"')
        self.assertEqual(attr(role, 'max_ttl'), '"2592000"')
        source = tf_source()
        self.assertNotIn('allowed_ip_sans_cidr', source)
        self.assertNotRegex(source, r'resource\s+"vault_generic_endpoint"')

    def test_bootstrap_resources_are_imported_not_recreated(self):
        source = tf_source()
        # 缺省接管；两样都要由 Terraform 新建时关掉 adopt_bootstrap_pki
        for address, remote in (('vault_mount.pki', 'pki'), ('vault_pki_secret_backend_role.openbao', 'pki/roles/openbao')):
            block = (f'import {{\n  for_each = var.adopt_bootstrap_pki ? toset(["{remote}"]) : toset([])\n'
                     f'  to       = {address}\n  id       = each.value\n}}')
            self.assertIn(block, source)
        # 早先按通用接口管的同一个角色：只从状态里移走，不删 OpenBao 里的角色
        self.assertRegex(source, r'removed\s*\{\s*from\s*=\s*vault_generic_endpoint\.openbao_role\s*lifecycle\s*\{\s*destroy\s*=\s*false\s*\}\s*\}')

    def test_pki_mount_holding_the_intermediate_key_cannot_be_destroyed_by_terraform(self):
        # 中间 CA 私钥只在 pki 挂载里（OpenBao 内部生成、离线根签名后导入）；挂载被重建就得重做离线仪式
        mount = tf_block('vault_mount', 'pki')
        self.assertRegex(mount, r'lifecycle\s*\{\s*prevent_destroy\s*=\s*true\s*\}')

    def test_both_logins_give_five_minute_tokens_scoped_to_one_sign_policy(self):
        cert = tf_block('vault_cert_auth_backend_role', 'service')
        self.assertEqual(attr(cert, 'allowed_uri_sans'), '["spiffe://${local.trust_domain}/${each.key}"]')
        self.assertEqual(attr(cert, 'certificate'), 'file(var.root_ca_pem_file)')
        approle = tf_block('vault_approle_auth_backend_role', 'service')
        for block in (cert, approle):
            self.assertEqual(attr(block, 'token_ttl'), '300')
            self.assertEqual(attr(block, 'token_max_ttl'), '300')
            self.assertEqual(attr(block, 'token_policies'), '["${each.key}-sign"]')
        policy = tf_block('vault_policy', 'sign')
        self.assertIn('path \\"pki/sign/${each.key}\\" { capabilities = [\\"update\\"] }', policy.replace('\\\\', '\\'))
        self.assertEqual(attr(policy, 'name'), '"${each.key}-sign"')
        # 第三期：证书认证的角色按服务各一条（策略 <服务>-sign），另有且只有一条 user-tts（只签事务令牌、读公钥）
        source = tf_source()
        self.assertEqual(sorted(re.findall(r'resource\s+"vault_cert_auth_backend_role"\s+"([^"]+)"', source)), ['service', 'user_tts'])
        self.assertEqual(attr(tf_block('vault_cert_auth_backend_role', 'user_tts'), 'name'), '"user-tts"')
        self.assertEqual(sorted(re.findall(r'resource\s+"vault_policy"\s+"(user_tts)"', source)), ['user_tts'])
        self.assertEqual(attr(tf_block('vault_policy', 'user_tts'), 'name'), '"user-tts"')

    def test_agent_workloads_and_dev_tools_have_their_own_narrow_roles(self):
        """第二期：rag-engine、prometheus 的 Agent 只能 issue 自己的证书；dev-tools 只能 sign 自己的 CSR；用途按工作负载收窄，不许 IP SAN。"""
        source = tf_source()
        self.assertRegex(source, r'"rag-engine"\s*=\s*\{\s*server\s*=\s*true,\s*client\s*=\s*false\s*\}')
        self.assertRegex(source, r'"prometheus"\s*=\s*\{\s*server\s*=\s*false,\s*client\s*=\s*true\s*\}')
        self.assertRegex(source, r'tools\s*=\s*\["dev-tools"\]')
        for kind, name in (('vault_pki_secret_backend_role', 'agent_workload'), ('vault_pki_secret_backend_role', 'tool')):
            role = tf_block(kind, name)
            self.assertEqual(attr(role, 'allow_ip_sans'), 'false')
            self.assertEqual(attr(role, 'allowed_uri_sans'), '["spiffe://${local.trust_domain}/${each.key}"]')
            self.assertEqual(attr(role, 'ttl'), '"86400"')
        self.assertEqual(attr(tf_block('vault_pki_secret_backend_role', 'tool'), 'server_flag'), 'false')
        self.assertIn('pki/issue/${each.key}', tf_block('vault_policy', 'agent_issue'))
        self.assertNotIn('pki/sign', tf_block('vault_policy', 'agent_issue'))
        self.assertIn('pki/sign/${each.key}', tf_block('vault_policy', 'tool_sign'))
        self.assertEqual(attr(tf_block('vault_approle_auth_backend_role', 'agent_workload'), 'token_policies'), '["${each.key}-issue"]')
        self.assertEqual(attr(tf_block('vault_approle_auth_backend_role', 'tool'), 'token_policies'), '["${each.key}-sign"]')
        self.assertEqual(attr(tf_block('vault_approle_auth_backend_role', 'tool'), 'token_ttl'), '300')

    def test_agent_can_only_issue_openbao_certificates(self):
        policy = tf_block('vault_policy', 'openbao_issue')
        self.assertIn('pki/issue/openbao', policy)
        self.assertNotIn('pki/sign', policy)
        agent = tf_block('vault_approle_auth_backend_role', 'openbao_agent')
        self.assertEqual(attr(agent, 'role_name'), '"openbao"')
        self.assertEqual(attr(agent, 'token_policies'), '["openbao-issue"]')

    def test_maintainers_log_in_with_keycloak_and_get_admin_through_a_group(self):
        oidc = tf_block('vault_jwt_auth_backend', 'oidc')
        self.assertEqual(attr(oidc, 'type'), '"oidc"')
        self.assertEqual(attr(oidc, 'oidc_discovery_url'), 'var.keycloak_issuer')
        self.assertEqual(attr(oidc, 'oidc_client_id'), '"github-openbao"')
        self.assertEqual(attr(oidc, 'oidc_client_secret'), 'var.oidc_client_secret')
        role = tf_block('vault_jwt_auth_backend_role', 'admin')
        self.assertEqual(attr(role, 'groups_claim'), '"groups"')
        self.assertEqual(attr(role, 'bound_audiences'), '["github-openbao"]')
        # 网页界面的地址单独给：开发环境是 18210（mkcert 证书），18200 带 SPIFFE 身份的证书 Chrome 不认
        self.assertIn('"${var.admin_ui_url}/ui/vault/auth/oidc/oidc/callback"', role)
        self.assertIn('"http://localhost:8250/oidc/callback"', role)
        self.assertNotIn(':18200/ui/', role)
        group = tf_block('vault_identity_group', 'admins')
        self.assertEqual(attr(group, 'type'), '"external"')
        self.assertEqual(attr(group, 'policies'), '["admin"]')
        alias = tf_block('vault_identity_group_alias', 'admins')
        self.assertEqual(attr(alias, 'name'), '"openbao-admin"')

    def test_terraform_files_hold_no_secrets_or_addresses(self):
        source = tf_source()
        self.assertNotRegex(source, r'\b\d{1,3}(\.\d{1,3}){3}\b')
        self.assertNotRegex(source, r'(?i)(secret_id|client_secret|token)\s*=\s*"[^"$]{8,}"')
        for name in ('oidc_client_secret',):
            self.assertRegex(source, r'variable "' + name + r'"\s*\{[^}]*sensitive\s*=\s*true')



def local_value(name) -> str:
    """locals.tf 里某个本地值的字面量（只认字符串）。"""
    match = re.search(r'(?m)^\s*' + name + r'\s*=\s*"([^"]*)"\s*$', stanza(tf_source(), 'locals'))
    if not match:
        raise AssertionError('locals 里没有字符串 ' + name)
    return match.group(1)


def policy_paths(block) -> dict:
    """策略正文（heredoc）里的 path 与 capabilities，本地值按 locals.tf 代入。"""
    body = re.search(r'<<-?EOT\n(.*?)\n\s*EOT', block, re.S)
    if not body:
        raise AssertionError('策略不是 heredoc')
    text = body.group(1).replace('${local.txn_signing_key}', local_value('txn_signing_key'))
    paths = {}
    for path, caps in re.findall(r'path\s+"([^"]+)"\s*\{\s*capabilities\s*=\s*\[([^\]]*)\]\s*\}', text):
        paths[path] = [c.strip().strip('"') for c in caps.split(',') if c.strip()]
    if len(re.findall(r'\bpath\s+"', text)) != len(paths):
        raise AssertionError('有 path 没按“path {capabilities = [...]}”写，或重复')
    return paths


class TxnTokenSigningTests(unittest.TestCase):
    """第三期（计划取舍 3、4）：事务令牌的签名钥在 Transit 里，ecdsa-p256、不可导出、不许删、每周自动轮换；
    user 用单独的证书认证角色 user-tts 登录，令牌 15 分钟、最长 1 小时，只能用这把钥签名与读公钥。"""

    def test_txn_signing_key_is_ecdsa_p256_not_exportable_and_rotates_weekly(self):
        mount = tf_block('vault_mount', 'transit')
        self.assertEqual(attr(mount, 'path'), '"transit"')
        self.assertEqual(attr(mount, 'type'), '"transit"')
        key = tf_block('vault_transit_secret_backend_key', 'txn_token')
        self.assertEqual(attr(key, 'backend'), 'vault_mount.transit.path')
        self.assertEqual(attr(key, 'name'), 'local.txn_signing_key')
        self.assertEqual(local_value('txn_signing_key'), 'fleet-txn-token')
        self.assertEqual(attr(key, 'type'), '"ecdsa-p256"')
        self.assertEqual(attr(key, 'exportable'), 'false')
        self.assertEqual(attr(key, 'deletion_allowed'), 'false')
        # 168 小时，OpenBao 每小时检查一次是否到期
        self.assertEqual(attr(key, 'auto_rotate_period'), '604800')
        self.assertNotRegex(key, r'allow_plaintext_backup\s*=\s*true')
        # 钥只在这个挂载里：同 pki 挂载，不许 Terraform 删掉重建
        self.assertRegex(mount, r'lifecycle\s*\{\s*prevent_destroy\s*=\s*true\s*\}')

    def test_user_tts_policy_only_signs_and_reads_the_txn_key(self):
        policy = tf_block('vault_policy', 'user_tts')
        self.assertEqual(attr(policy, 'name'), '"user-tts"')
        paths = policy_paths(policy)
        self.assertEqual(paths, {
            'transit/sign/fleet-txn-token': ['update'],
            'transit/keys/fleet-txn-token': ['read'],
        })
        for path in paths:
            self.assertNotRegex(path, r'[*+]')

    def test_user_tts_role_accepts_only_the_user_identity(self):
        role = tf_block('vault_cert_auth_backend_role', 'user_tts')
        self.assertEqual(attr(role, 'backend'), 'vault_auth_backend.cert.path')
        self.assertEqual(attr(role, 'name'), '"user-tts"')
        self.assertEqual(attr(role, 'certificate'), 'file(var.root_ca_pem_file)')
        self.assertEqual(attr(role, 'allowed_uri_sans'), '["spiffe://${local.trust_domain}/user"]')
        self.assertEqual(attr(role, 'token_policies'), '["user-tts"]')
        self.assertEqual(attr(role, 'token_ttl'), '900')
        self.assertEqual(attr(role, 'token_max_ttl'), '3600')


if __name__ == '__main__':
    unittest.main()
