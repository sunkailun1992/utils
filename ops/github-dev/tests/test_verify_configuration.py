"""服务身份策略（FLEET_SECURITY）的离线核对：共用信任域、内部 HTTP 部分的调用方与路由（第二期计划任务 7）。"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import verify_configuration as configuration
from render_nacos import yaml_json

TEMPLATE = configuration.NACOS / "FLEET_SECURITY" / "fleet-security-policy.yaml"

POLICY = """
fleet:
  security:
    trust-domain: github-dev
    rpc:
      mode: "strict"
      trust-domain: github-dev
      services: {}
    http:
      mode: "off"
      management-callers: [prometheus, dev-tools]
      default-callers: [gateway, dev-tools]
      routes:
        ai-agent-api: {service: ai-agent, paths: ["/api/agents/**"], callers: [gateway, ai, dev-tools]}
"""


class FleetSecurityPolicyTests(unittest.TestCase):

    def policy(self, text=POLICY):
        return yaml_json(text)

    def test_valid_policy_and_the_template_pass(self):
        configuration.check_fleet_security_policy(self.policy())
        configuration.check_fleet_security_policy(yaml_json(TEMPLATE.read_text()))

    def test_shared_trust_domain_key_is_present(self):
        policy = self.policy()
        del policy["fleet"]["security"]["trust-domain"]
        with self.assertRaisesRegex(AssertionError, "fleet.security.trust-domain"):
            configuration.check_fleet_security_policy(policy)
        self.assertEqual(yaml_json(TEMPLATE.read_text())["fleet"]["security"]["trust-domain"], "github-dev")

    def test_http_policy_callers_must_be_valid_spiffe_names(self):
        for where, mutate in (
                ("management-callers", lambda http: http["management-callers"].append("Not A Service")),
                ("default-callers", lambda http: http["default-callers"].append("a/b")),
                ("routes.ai-agent-api.callers", lambda http: http["routes"]["ai-agent-api"]["callers"].append("..")),
                ("routes.ai-agent-api.service", lambda http: http["routes"]["ai-agent-api"].update(service=""))):
            policy = self.policy()
            mutate(policy["fleet"]["security"]["http"])
            with self.subTest(where=where), self.assertRaisesRegex(AssertionError, where):
                configuration.check_fleet_security_policy(policy)

    def test_http_route_names_are_unique(self):
        duplicated = POLICY + "        ai-agent-api: {service: ai, paths: [\"/x/**\"], callers: [gateway]}\n"
        with self.assertRaises(Exception):
            configuration.check_fleet_security_policy(yaml_json(duplicated))
        for reserved in ("management", "default"):
            policy = self.policy()
            policy["fleet"]["security"]["http"]["routes"][reserved] = {"service": "user", "paths": ["/x/**"], "callers": ["gateway"]}
            with self.subTest(reserved=reserved), self.assertRaisesRegex(AssertionError, reserved):
                configuration.check_fleet_security_policy(policy)

    def test_http_mode_must_be_a_quoted_known_value(self):
        policy = self.policy()
        policy["fleet"]["security"]["http"]["mode"] = False
        with self.assertRaisesRegex(AssertionError, "mode"):
            configuration.check_fleet_security_policy(policy)
        policy["fleet"]["security"]["http"]["mode"] = "stirct"
        with self.assertRaisesRegex(AssertionError, "mode"):
            configuration.check_fleet_security_policy(policy)

    def test_route_paths_must_be_absolute_patterns(self):
        policy = self.policy()
        policy["fleet"]["security"]["http"]["routes"]["ai-agent-api"]["paths"] = []
        with self.assertRaisesRegex(AssertionError, "paths"):
            configuration.check_fleet_security_policy(policy)
        policy["fleet"]["security"]["http"]["routes"]["ai-agent-api"]["paths"] = ["api/agents/**"]
        with self.assertRaisesRegex(AssertionError, "paths"):
            configuration.check_fleet_security_policy(policy)


if __name__ == "__main__":
    unittest.main()
