"""两套 Terraform 的参数化：同一份文件用在任意环境；开发环境的现有状态只改名，不删不建。

只读 .tf 文本，不跑 terraform；真实生效以 terraform plan 与中间件演练工作流为准。
"""
import re
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]

# 改了名或加了开关的资源：旧地址 -> 新地址。开发环境的状态里是旧地址，少一条就会删了重建。
MOVED = {
    "keycloak": {
        "keycloak_realm.github_dev": "keycloak_realm.this",
        "keycloak_realm_user_profile.github_dev": "keycloak_realm_user_profile.this",
        "keycloak_openid_client.terraform_admin": "keycloak_openid_client.terraform_admin[0]",
        "keycloak_openid_client_service_account_realm_role.terraform_admin":
            "keycloak_openid_client_service_account_realm_role.terraform_admin[0]",
        "keycloak_client_scope_assignments.terraform_admin": "keycloak_client_scope_assignments.terraform_admin[0]",
        "keycloak_user.kellen_admin": "keycloak_user.admin[0]",
        "keycloak_user_roles.kellen_admin": "keycloak_user_roles.admin[0]",
    },
    "openbao": {
        "vault_auth_backend.approle": "vault_auth_backend.approle[0]",
        "vault_approle_auth_backend_role.openbao_agent": "vault_approle_auth_backend_role.openbao_agent[0]",
        "vault_jwt_auth_backend.oidc": "vault_jwt_auth_backend.oidc[0]",
        "vault_jwt_auth_backend_role.admin": "vault_jwt_auth_backend_role.admin[0]",
        "vault_identity_group.admins": "vault_identity_group.admins[0]",
        "vault_identity_group_alias.admins": "vault_identity_group_alias.admins[0]",
    },
}


def source(module):
    return "\n".join(path.read_text(encoding="utf-8") for path in sorted((OPS / module / "terraform").glob("*.tf")))


def blocks(module, kind):
    """顶格的块 -> 正文。变量按名字，资源按“类型.名字”。"""
    return {".".join(re.findall(r'"(\w+)"', labels)): body
            for labels, body in re.findall(rf'(?ms)^{kind} ((?:"\w+" )+)\{{\n(.*?)^\}}', source(module))}


def setting(body, name):
    """块里缩进一层的设置，没有就是空串。"""
    match = re.search(rf"(?m)^  {name}\s*=\s*(.+)$", body)
    return match.group(1) if match else ""


class TerraformParameterTests(unittest.TestCase):
    def test_no_environment_name_person_or_address_is_left(self):
        """moved 的旧地址除外：它们写的就是改名之前的状态。"""
        for module in MOVED:
            text = re.sub(r"(?m)^  from\s*=.*$", "", source(module))
            self.assertEqual(re.findall(r"(?i).*github[-_ ]dev.*|.*kellen.*", text), [], module)
            self.assertEqual(re.findall(r"\b\d{1,3}(?:\.\d{1,3}){3}\b", text), [], module)

    def test_switches_default_to_what_already_exists(self):
        """开发环境不用为它们多给参数；Kubernetes 认证要显式打开。"""
        expected = {
            "openbao": {"enable_approle": "true", "enable_oidc_admin": "true", "enable_kubernetes_auth": "false",
                        "adopt_bootstrap_pki": "true", "namespace": '""'},
            "keycloak": {"manage_master": "true", "gateway_web_origins": "[]", "client_secrets": "{}"},
        }
        for module, defaults in expected.items():
            declared = blocks(module, "variable")
            self.assertEqual({name: setting(declared[name], "default") for name in defaults}, defaults, module)

    def test_what_differs_per_environment_has_no_default(self):
        """漏给就当场报错，不会悄悄用上另一个环境的值。"""
        expected = {
            "openbao": {"trust_domain", "root_ca_pem_file"},
            "keycloak": {"realm", "keycloak_url", "openbao_url", "root_ca_file", "admin_client_id", "admin_client_secret",
                         "gateway_redirect_uris", "gateway_post_logout_redirect_uris"},
        }
        for module, names in expected.items():
            self.assertEqual({name for name, body in blocks(module, "variable").items() if not setting(body, "default")},
                             names, module)

    def test_every_renamed_resource_has_one_moved_block(self):
        for module, expected in MOVED.items():
            found = re.findall(r"(?m)^moved \{\n  from = (\S+)\n  to   = (\S+)\n\}", source(module))
            self.assertEqual(sorted(found), sorted(expected.items()), module)
            resources = blocks(module, "resource")
            for _, new in found:
                name = new.removesuffix("[0]")
                self.assertIn(name, resources)
                # 有开关的才有 [0]，没开关的没有
                self.assertEqual(setting(resources[name], "count") != "", new.endswith("[0]"), new)
            # 反过来：缺省开着的开关管着的，开发环境都已经有了，每个都要有一条
            counted = {f"{name}[0]" for name, body in resources.items()
                       if setting(body, "count") not in ("", "var.enable_kubernetes_auth ? 1 : 0")}
            self.assertLessEqual(counted, set(expected.values()), module)

    def test_each_switch_covers_the_whole_login_method_and_nothing_else(self):
        resources = blocks("openbao", "resource")
        for switch, pattern in (
                ("enable_approle", r"vault_approle_auth_backend_role\..+|vault_auth_backend\.approle"),
                ("enable_oidc_admin", r"vault_jwt_auth_backend(_role)?\..+|vault_identity_group(_alias)?\..+"),
                ("enable_kubernetes_auth", r"vault_kubernetes_.+|vault_auth_backend\.kubernetes")):
            switched = {name for name, body in resources.items()
                        if re.search(rf"\bvar\.{switch}\b", setting(body, "count") + setting(body, "for_each"))}
            self.assertEqual(switched, {name for name in resources if re.fullmatch(pattern, name)}, switch)
            self.assertTrue(switched, switch)

    def test_the_master_realm_is_only_touched_when_managed(self):
        for kind in ("resource", "data"):
            found = blocks("keycloak", kind)
            touching = {name for name, body in found.items() if "keycloak_realm.master" in body or name == "keycloak_realm.master"}
            self.assertEqual({name for name, body in found.items() if setting(body, "count") == "var.manage_master ? 1 : 0"},
                             touching, kind)
            self.assertTrue(touching, kind)

    def test_kubernetes_login_trusts_only_the_service_account_named_after_the_service(self):
        resources = blocks("openbao", "resource")
        self.assertEqual(setting(resources["vault_auth_backend.kubernetes"], "path"), '"kubernetes"')
        role = resources["vault_kubernetes_auth_backend_role.service"]
        for name, value in (("for_each", "var.enable_kubernetes_auth ? toset(local.services) : toset([])"),
                            ("role_name", "each.key"), ("bound_service_account_names", "[each.key]"),
                            ("bound_service_account_namespaces", "[var.kubernetes_namespace]"), ("audience", '"openbao"'),
                            ("token_ttl", "300"), ("token_max_ttl", "300"), ("token_policies", '["${each.key}-sign"]')):
            self.assertEqual(setting(role, name), value, name)

    def test_confidential_clients_take_their_secret_by_name_or_let_keycloak_generate_it(self):
        clients = {name.split(".")[1]: body for name, body in blocks("keycloak", "resource").items()
                   if name.startswith("keycloak_openid_client.") and setting(body, "access_type") == '"CONFIDENTIAL"'
                   and setting(body, "realm_id") == "keycloak_realm.this.id"}
        self.assertEqual(set(clients), {"gateway", "ai", "rag", "prometheus", "user_admin", "openbao"})
        for name, body in clients.items():
            self.assertEqual(setting(body, "client_secret"), f'nonsensitive(lookup(var.client_secrets, "{name}", null))')
        allowed = re.search(r"setsubtract\(keys\(var\.client_secrets\), \[(.*?)\]\)", source("keycloak"))
        self.assertEqual(set(re.findall(r'"(\w+)"', allowed.group(1))), set(clients))


if __name__ == "__main__":
    unittest.main()
