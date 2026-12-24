"""注释随 Nacos 模板一起渲染；私有值必须保持为完整的 YAML 字符串。"""
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from render_nacos import overlay_document, render, render_directory, render_document, yaml_json


class NacosRenderTests(unittest.TestCase):
    def test_each_group_renders_and_syncs_from_its_own_directory(self):
        import nacos_groups
        import sync_nacos
        from render_nacos import default_output, group_source
        self.assertEqual(nacos_groups.GROUPS, ("DEFAULT_GROUP", "FLEET_SECURITY"))
        self.assertEqual(group_source("FLEET_SECURITY").parts[-2:], ("nacos", "FLEET_SECURITY"))
        self.assertEqual(default_output("FLEET_SECURITY").parts[-3:], ("nacos-rendered", "github-dev", "FLEET_SECURITY"))
        self.assertEqual(default_output("DEFAULT_GROUP", "github-test").parts[-3:],
                         ("nacos-rendered", "github-test", "DEFAULT_GROUP"))
        with self.assertRaises(ValueError):
            group_source("OTHER_GROUP")
        self.assertEqual(sync_nacos.checked_directory(Path("/private/nacos-rendered/FLEET_SECURITY"), "FLEET_SECURITY"),
                         Path("/private/nacos-rendered/FLEET_SECURITY"))
        with self.assertRaises(ValueError):
            sync_nacos.checked_directory(Path("/private/nacos-rendered/DEFAULT_GROUP"), "FLEET_SECURITY")
        with self.assertRaises(ValueError):
            sync_nacos.checked_directory(Path("/private/nacos-rendered/OTHER_GROUP"), "OTHER_GROUP")

    def test_comments_groups_and_spring_placeholders_survive_render(self):
        source = ('# 私有值来自 ${GITHUB_SECRET}，注释不替换\n'
                  'service:\n'
                  '  # 连接凭据\n'
                  '  secret: "${GITHUB_SECRET}" # 保留行尾说明\n'
                  '\n'
                  '  endpoint: ${GITHUB_ENDPOINT:https://example.invalid/v1}\n'
                  '  ref: ${custom.namespace}\n')
        actual = render_document(source, {'GITHUB_SECRET': 'a: #b\n"引号"\\尾部'})
        self.assertIn('# 私有值来自 ${GITHUB_SECRET}，注释不替换', actual)
        self.assertIn('# 保留行尾说明\n\n', actual)
        self.assertIn('  ref: ${custom.namespace}\n', actual)
        self.assertEqual(yaml_json(actual), render(yaml_json(source), {'GITHUB_SECRET': 'a: #b\n"引号"\\尾部'}))

    def test_empty_defaults_and_scalar_types_are_preserved(self):
        source = 'empty: ${GITHUB_EMPTY:}\nport: ${GITHUB_PORT:6334}\non: true\ncount: 2\n'
        self.assertEqual(yaml_json(render_document(source, {})), yaml_json('empty: ""\nport: "6334"\non: true\ncount: 2\n'))

    def test_missing_secret_fails_without_exposing_content(self):
        with self.assertRaisesRegex(ValueError, '^缺少私有配置键：GITHUB_MISSING$'):
            render_document('secret: ${GITHUB_MISSING}\n', {})

    def test_no_substitution_is_byte_identical(self):
        source = '# 已有中文说明\n---\nvalue: "${custom.namespace}"\nlist: [a, b]\n'
        self.assertEqual(render_document(source, {}), source)

    # 只在服务进程里解析的私有值：Keycloak 客户端密钥与各服务自己的模型虚拟 key。
    RUNTIME_ONLY = ('GITHUB_KEYCLOAK_AI_CLIENT_SECRET', 'GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET', 'GITHUB_GOOGLE_API_KEY',
                    'GITHUB_DEEPSEEK_API_KEY', 'GITHUB_QWEN_API_KEY', 'GITHUB_RAG_QWEN_API_KEY')

    def test_private_values_of_a_single_service_stay_for_runtime_resolution(self):
        # 按服务限定分发，不以明文写进 Nacos：渲染时环境里有值也不替换，没有值也不报缺键。
        for name in self.RUNTIME_ONLY:
            with self.subTest(name=name):
                source = 'secret: ${' + name + '}\nhost: ${GITHUB_POSTGRESQL_HOST}\n'
                actual = render_document(source, {name: 'must-not-appear', 'GITHUB_POSTGRESQL_HOST': 'db.invalid'})
                self.assertIn('secret: ${' + name + '}\n', actual)
                self.assertNotIn('must-not-appear', actual)
                self.assertEqual(yaml_json(actual)['host'], 'db.invalid')
                self.assertIn('${' + name + '}', render_document('secret: ${' + name + '}\n', {}))

    def test_keycloak_issuer_is_an_address_and_is_rendered(self):
        # 签发方是地址不是秘密：写进共享地址表，换服务器时不用逐个服务改环境变量。
        source = 'keycloak-issuer-uri: ${GITHUB_KEYCLOAK_ISSUER_URI}\n'
        actual = render_document(source, {'GITHUB_KEYCLOAK_ISSUER_URI': 'https://issuer.invalid/realms/x'})
        self.assertEqual(yaml_json(actual), {'keycloak-issuer-uri': 'https://issuer.invalid/realms/x'})
        with self.assertRaisesRegex(ValueError, '^缺少私有配置键：GITHUB_KEYCLOAK_ISSUER_URI$'):
            render_document(source, {})

    def test_duplicate_keys_fail_instead_of_silently_overwriting_a_value(self):
        with self.assertRaisesRegex(ValueError, '重复键'):
            render_document('service:\n  enabled: true\n  enabled: false\n', {})

    def test_multiline_and_unicode_scalar_positions(self):
        source = '键: "前缀 ${GITHUB_NAME} 后缀"\ntext: |\n  before ${GITHUB_NAME}\n  after\n# 下一组\nnext: true\n'
        actual = render_document(source, {'GITHUB_NAME': '测试'})
        self.assertIn('# 下一组\nnext: true', actual)
        self.assertEqual(yaml_json(actual), render(yaml_json(source), {'GITHUB_NAME': '测试'}))


class NacosOverlayTests(unittest.TestCase):
    """保值渲染：模板只提供注释、键序与结构，同路径的值取远端。"""

    TEMPLATE = ('# 文件说明\n'
                'agent:\n'
                '  # 生成参数来源\n'
                '  source: SERVICE\n'
                '  # 上游地址\n'
                '  base-url: https://api.example.invalid\n'
                '  # 运行期密钥占位符\n'
                '  api-key: rendered-secret\n'
                '  # 超时（毫秒）\n'
                '  timeout: 1000\n'
                '  # 列表\n'
                '  hosts: [a, b]\n')

    def test_remote_values_win_and_template_comments_survive(self):
        remote = ('agent:\n  source: DEPLOYMENT\n  base-url: http://gateway.invalid:14000/v1\n'
                  '  api-key: ${GITHUB_AGENT_KEY}\n  timeout: 2500\n  hosts: [c, d]\n')
        actual = overlay_document(self.TEMPLATE, remote)
        self.assertEqual(yaml_json(actual), yaml_json(remote))
        for comment in ('# 文件说明', '# 生成参数来源', '# 运行期密钥占位符', '# 列表'):
            self.assertIn(comment, actual)
        self.assertIn('  timeout: 2500\n', actual)

    def test_unchanged_values_keep_template_text(self):
        self.assertEqual(overlay_document(self.TEMPLATE, self.TEMPLATE), self.TEMPLATE)

    def test_remote_only_keys_fail_unless_declared_as_drops(self):
        remote = self.TEMPLATE.replace('  timeout: 1000\n', '  timeout: 1000\n  retired-flag: true\n')
        with self.assertRaisesRegex(ValueError, r'^远端有模板没有的键：agent\.retired-flag'):
            overlay_document(self.TEMPLATE, remote)
        dropped = overlay_document(self.TEMPLATE, remote, drops={'agent.retired-flag'})
        self.assertNotIn('retired-flag', yaml_json(dropped)['agent'])

    def test_template_only_keys_keep_their_rendered_value(self):
        remote = self.TEMPLATE.replace('  timeout: 1000\n', '')
        self.assertEqual(yaml_json(overlay_document(self.TEMPLATE, remote))['agent']['timeout'], 1000)

    def test_structure_mismatch_fails_without_echoing_values(self):
        for remote in ('agent:\n  source: SERVICE\n  base-url: x\n  api-key: remote-secret\n  timeout: 1000\n  hosts: [a]\n',
                       'agent:\n  source: {nested: remote-secret}\n  base-url: x\n  api-key: y\n  timeout: 1\n  hosts: [a, b]\n'):
            with self.assertRaises(ValueError) as caught:
                overlay_document(self.TEMPLATE, remote)
            self.assertNotIn('remote-secret', str(caught.exception))
            self.assertRegex(str(caught.exception), r'agent\.(hosts|source)')

    def test_block_scalar_and_empty_value_positions(self):
        template = '# 说明\ntext: |\n  old line\n# 空值\nempty:\n# 下一组\nnext: true\n'
        remote = 'text: "新\\n两行"\nempty: "值: #不是注释"\nnext: false\n'
        actual = overlay_document(template, remote)
        self.assertEqual(yaml_json(actual), yaml_json(remote))
        self.assertIn('# 下一组\nnext: false', actual)


class NacosRenderDirectoryTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix='nacos-render-')
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        self.source, self.output, self.remote = root / 'templates', root / 'out', root / 'remote'
        for directory in (self.source, self.remote):
            directory.mkdir()
        (self.source / 'a.yaml').write_text('# 说明\nkey: ${GITHUB_A}\n')
        (self.source / 'b.yaml').write_text('# 说明\nflag: false\n# 旧开关\nold: 1\n')
        (self.remote / 'b.yaml').write_text('flag: true\nold: 1\nretired: true\n')

    def test_only_selected_dataids_keep_remote_values(self):
        names = render_directory(self.source, self.output, {'GITHUB_A': 'x'}, remote=self.remote,
                                 keep_remote=['b.yaml'], drops=['b.yaml:retired'])
        self.assertEqual(names, ['a.yaml', 'b.yaml'])
        self.assertEqual(yaml_json((self.output / 'a.yaml').read_text()), {'key': 'x'})
        self.assertEqual(yaml_json((self.output / 'b.yaml').read_text()), {'flag': True, 'old': 1})
        self.assertIn('# 旧开关', (self.output / 'b.yaml').read_text())

    def test_stale_output_files_are_rejected_before_any_write(self):
        self.output.mkdir()
        (self.output / 'retired.yaml').write_text('old: true\n')
        with self.assertRaisesRegex(ValueError, 'retired.yaml'):
            render_directory(self.source, self.output, {'GITHUB_A': 'x'})
        self.assertEqual(sorted(file.name for file in self.output.iterdir()), ['retired.yaml'])

    def test_failed_overlay_writes_nothing(self):
        with self.assertRaisesRegex(ValueError, 'b.yaml.*retired'):
            render_directory(self.source, self.output, {'GITHUB_A': 'x'}, remote=self.remote, keep_remote=['b.yaml'])
        self.assertFalse(self.output.exists() and any(self.output.iterdir()))

    def test_keep_remote_and_drop_arguments_are_validated(self):
        for keep, drops, message in ((['c.yaml'], [], '不是当前模板'), (['a.yaml'], [], '缺少'),
                                     (['b.yaml'], ['a.yaml:key'], '--drop')):
            with self.assertRaisesRegex(ValueError, message):
                render_directory(self.source, self.output, {'GITHUB_A': 'x'}, remote=self.remote,
                                 keep_remote=keep, drops=drops)
        with self.assertRaisesRegex(ValueError, '--remote'):
            render_directory(self.source, self.output, {'GITHUB_A': 'x'}, keep_remote=['b.yaml'])


if __name__ == '__main__':
    unittest.main()
