"""网关 BFF（第5阶段）的 Nacos 模板契约：Keycloak 登录注册、Bearer 校验、TokenRelay 与去 Cookie、会话与 Swagger UI 的 CSRF；
熔断限流（计划 Task 11）的转发超时、长接口路由与按用户限流。

网关代码（gateway 仓库 com.kellen.config.security）与它的集成测试按这些键工作；模板漏一项，网关会登录不了、令牌转发不了或把会话 Cookie 带进下游。
"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from render_nacos import yaml_json
from verify_configuration import matching_route
from fleet_environment import read_template

TEMPLATE = Path(__file__).resolve().parents[1] / "nacos" / "DEFAULT_GROUP" / "gateway-spring.yaml"


class GatewayBffTemplateTests(unittest.TestCase):
    def setUp(self):
        self.config = yaml_json(read_template(TEMPLATE))
        self.webflux = self.config["spring"]["cloud"]["gateway"]["server"]["webflux"]

    def test_default_filters_relay_tokens_and_strip_cookies_after_rate_limiting(self):
        names = [item if isinstance(item, str) else item["name"] for item in self.webflux["default-filters"]]
        self.assertEqual(names, ["RequestRateLimiter", "TokenRelay", "RemoveRequestHeader=Cookie"])

    def test_gateway_owns_login_callback_and_logout_paths(self):
        # /oauth2/**、/login/**、/logout 是网关自己的登录入口、Keycloak 回调与注销，不能配成转发路由。
        predicates = [predicate for route in self.webflux["routes"] for predicate in route["predicates"]]
        for predicate in predicates:
            for path in predicate.removeprefix("Path=").split(","):
                self.assertFalse(path.startswith(("/oauth2", "/login", "/logout")), predicate)
                self.assertNotIn(path, ("/.well-known/oauth-authorization-server", "/.well-known/openid-configuration"), predicate)
        user = next(route for route in self.webflux["routes"] if route["id"] == "github-user")
        self.assertEqual(user["predicates"], ["Path=/auth/**"])

    def test_keycloak_login_registration_uses_pkce_client_and_runtime_secret(self):
        oauth2 = self.config["spring"]["security"]["oauth2"]
        registration = oauth2["client"]["registration"]["keycloak"]
        self.assertEqual(registration["provider"], "keycloak")
        self.assertEqual(registration["client-id"], "github-gateway")
        self.assertEqual(registration["client-secret"], "${GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET}")
        self.assertEqual(registration["authorization-grant-type"], "authorization_code")
        self.assertEqual(registration["scope"], "openid")
        self.assertEqual(oauth2["client"]["provider"]["keycloak"]["issuer-uri"], "${custom.keycloak-issuer-uri}")

    def test_bearer_requests_are_checked_against_keycloak_for_routed_audiences(self):
        jwt = self.config["spring"]["security"]["oauth2"]["resourceserver"]["jwt"]
        self.assertEqual(jwt["issuer-uri"], "${custom.keycloak-issuer-uri}")
        self.assertEqual(jwt["jws-algorithms"], "RS256")
        # 受众覆盖网关转发的 API：业务服务、MCP，以及 ai 经网关调 ai-agent 的交换令牌（AgentCard 地址是网关）。
        self.assertEqual(jwt["audiences"], ["github-api", "github-mcp", "github-ai-agent"])
        routes = {route["id"] for route in self.webflux["routes"]}
        self.assertIn("github-ai-agent", routes)

    def test_sessions_live_in_their_own_redis_namespace(self):
        self.assertEqual(self.config["spring"]["session"]["data"]["redis"]["namespace"], "fleet:gateway:session")

    def test_swagger_ui_sends_the_csrf_header(self):
        self.assertIs(self.config["springdoc"]["swagger-ui"]["csrf"]["enabled"], True)


class GatewayResilienceTemplateTests(unittest.TestCase):
    """熔断限流（设计稿“网关”）：转发的连接与响应头超时，四个长接口拆成单独路由另设超时，按登录用户限流，超限交给统一出错处理。"""

    LONG_ROUTES = [
        # (order, id, 断言, 目标, 响应头超时毫秒)
        (7, "github-ai-chat", ["Path=/api/ai/chat", "Method=POST"], "lb://ai", 60000),
        (8, "github-rag-upload", ["Path=/api/rag/documents", "Method=POST"], "lb://rag", 590000),
        (9, "github-rag-validation", ["Path=/api/rag/documents/*/validation", "Method=POST"], "lb://rag", 110000),
        (10, "github-rag-graph-sync", ["Path=/api/rag/graphs/sync", "Method=POST"], "lb://rag", 290000),
    ]

    def setUp(self):
        self.webflux = yaml_json(read_template(TEMPLATE))["spring"]["cloud"]["gateway"]["server"]["webflux"]
        self.routes = {route["id"]: route for route in self.webflux["routes"]}

    def test_forwarding_gives_up_before_the_page_does(self):
        # 连接 2 秒（毫秒数）；等响应头 9 秒，页面等 10 秒，网关先放弃，页面才显示得出网关的提示
        self.assertEqual(self.webflux["httpclient"], {"connect-timeout": 2000, "response-timeout": "9s"})

    def test_rate_limit_counts_per_user_and_hands_rejections_to_the_error_handler(self):
        limiter = next(item for item in self.webflux["default-filters"]
                       if isinstance(item, dict) and item["name"] == "RequestRateLimiter")
        self.assertEqual(limiter["args"]["key-resolver"], "#{@userKeyResolver}")
        self.assertIs(self.webflux["filter"]["request-rate-limiter"]["throw-on-limit"], True)

    def test_long_routes_come_before_their_services_and_set_their_own_timeout(self):
        for order, route_id, predicates, uri, timeout in self.LONG_ROUTES:
            with self.subTest(route=route_id):
                route = self.routes[route_id]
                self.assertEqual((route["order"], route["predicates"], route["uri"]), (order, predicates, uri))
                self.assertEqual(route["metadata"], {"response-timeout": timeout, "long-running": True})
                self.assertNotIn("filters", route)
        self.assertEqual((self.routes["github-rag"]["order"], self.routes["github-ai"]["order"]), (11, 12))
        orders = [route["order"] for route in self.webflux["routes"]]
        self.assertEqual(sorted(orders), list(range(len(orders))), "order 不重复，列表顺序就是匹配顺序")
        self.assertEqual(orders, sorted(orders))
        for route in self.webflux["routes"]:
            if route["id"] not in {item[1] for item in self.LONG_ROUTES}:
                self.assertNotIn("metadata", route, route["id"])

    def test_only_the_long_method_and_path_take_the_long_timeout(self):
        # Review Focus 4：GET /api/rag/documents 是文档列表，不能跟着 POST 上传用 590 秒
        cases = {
            ("POST", "/api/rag/documents"): "github-rag-upload",
            ("GET", "/api/rag/documents"): "github-rag",
            ("POST", "/api/rag/documents/42/validation"): "github-rag-validation",
            ("GET", "/api/rag/documents/42/validation"): "github-rag",
            ("POST", "/api/rag/documents/42/chunks"): "github-rag",
            ("POST", "/api/rag/graphs/sync"): "github-rag-graph-sync",
            ("GET", "/api/rag/graphs/sync"): "github-rag",
            ("POST", "/api/rag/retrievals"): "github-rag",
            ("POST", "/api/ai/chat"): "github-ai-chat",
            ("GET", "/api/ai/chat"): "github-ai",
            ("POST", "/api/ai/chat/stop"): "github-ai",
            ("POST", "/api/ai/model-selection"): "github-ai",
        }
        for (method, path), expected in cases.items():
            with self.subTest(method=method, path=path):
                self.assertEqual(matching_route(path, self.webflux["routes"], method)["id"], expected)


if __name__ == "__main__":
    unittest.main()
