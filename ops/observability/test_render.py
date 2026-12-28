"""运行渲染器验证采集完整性和输入边界；不连接真实服务。"""
import importlib.util
from pathlib import Path
import unittest

SPEC = importlib.util.spec_from_file_location("fleet_render", Path(__file__).with_name("render.py"))
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class RenderTest(unittest.TestCase):
    TOKEN_URL = "http://keycloak.test:8080/realms/github-dev/protocol/openid-connect/token"

    def fixture(self):
        return {"environment": "github-dev", "services": {
            name: f"127.0.0.1:{18000 + index}"
            for index, name in enumerate(MODULE.SERVICES)
        }, "engine": "127.0.0.1:18091", "keycloak_token_url": self.TOKEN_URL}

    def test_complete_inventory_preserves_application_and_auth(self):
        result = MODULE.render(self.fixture())
        jobs = result["scrape_configs"]
        fleet = [job for job in jobs if job["job_name"].startswith("fleet-")]
        self.assertEqual(len(fleet), 10)
        gateway = next(job for job in fleet if job["job_name"] == "fleet-gateway")
        self.assertEqual(gateway["static_configs"][0]["labels"]["application"], "gateway")
        self.assertEqual(gateway["http_headers"]["actuatorReq"]["files"], ["/run/secrets/actuator_token"])
        engine = next(job for job in fleet if job["job_name"] == "fleet-rag-engine")
        self.assertEqual(engine["metrics_path"], "/metrics")

    def test_engine_job_uses_oauth2_client_credentials(self):
        """Engine只收Keycloak签给github-prometheus的令牌：Prometheus内置oauth2按客户端凭证取令牌，口令只引用私有文件。"""
        jobs = MODULE.render(self.fixture())["scrape_configs"]
        engine = next(job for job in jobs if job["job_name"] == "fleet-rag-engine")
        self.assertNotIn("authorization", engine)
        self.assertEqual(engine["oauth2"], {
            "client_id": "github-prometheus",
            "client_secret_file": "/run/secrets/prometheus_client_secret",
            "token_url": self.TOKEN_URL,
        })
        java = [job for job in jobs if job["job_name"].startswith("fleet-") and job is not engine]
        self.assertTrue(all("oauth2" not in job for job in java))

    def test_token_url_must_be_plain_http_url_without_credentials(self):
        for url in (
            "http://KEYCLOAK_PRIVATE_HOST:8080/realms/github-dev/protocol/openid-connect/token",
            "http://user:secret@keycloak.test/realms/github-dev/protocol/openid-connect/token",
            "http://keycloak.test/realms/github-dev/protocol/openid-connect/token?client_secret=x",
            "http://keycloak.test/realms/github-dev/protocol/openid-connect/token#x",
            "ftp://keycloak.test/realms/github-dev/protocol/openid-connect/token",
            "keycloak.test:8080/realms/github-dev/protocol/openid-connect/token",
            "http://keycloak.test:8080/realms/github-dev",
            None,
        ):
            fixture = self.fixture()
            fixture["keycloak_token_url"] = url
            with self.subTest(url=url), self.assertRaises((ValueError, TypeError)):
                MODULE.render(fixture)

    def test_missing_service_is_an_error_instead_of_silent_target_absence(self):
        fixture = self.fixture()
        del fixture["services"]["mcp"]
        with self.assertRaises(ValueError):
            MODULE.render(fixture)

    def test_target_cannot_contain_credentials_url_path_or_query(self):
        for target in ["http://host:7200", "user:pass@host:7200", "host:7200/path", "host:7200?key=secret", "host:0", "host:65536", "JAVA_PRIVATE_HOST:7200"]:
            fixture = self.fixture()
            fixture["services"]["rag"] = target
            with self.subTest(target=target), self.assertRaises(ValueError):
                MODULE.render(fixture)

    def mtls(self, value=True):
        fixture = self.fixture()
        fixture["http_mtls"] = value
        return MODULE.render(fixture)["scrape_configs"]

    def test_mtls_jobs_use_https_and_the_service_dns_name(self):
        """服务身份第二期：各服务的管理端口改 HTTPS，Prometheus 出示自己的证书，按 <服务>.github-dev.internal 核对服务端证书；
        运维令牌 actuatorReq 照旧。"""
        jobs = {job["job_name"]: job for job in self.mtls()}
        for service in MODULE.SERVICES:
            job = jobs[f"fleet-{service}"]
            self.assertEqual(job["scheme"], "https")
            self.assertEqual(job["tls_config"], {
                "ca_file": "/etc/prometheus/certs/ca.pem",
                "cert_file": "/etc/prometheus/certs/cert.pem",
                "key_file": "/etc/prometheus/certs/key.pem",
                "server_name": f"{service}.github-dev.internal",
            })
            self.assertEqual(job["http_headers"]["actuatorReq"]["files"], ["/run/secrets/actuator_token"])

    def test_engine_job_uses_the_engine_dns_name(self):
        """引擎由 Envoy 边车终止 mTLS，证书 DNS SAN 是 rag-engine.github-dev.internal；Keycloak 客户端凭证照旧。"""
        engine = next(job for job in self.mtls() if job["job_name"] == "fleet-rag-engine")
        self.assertEqual(engine["scheme"], "https")
        self.assertEqual(engine["tls_config"]["server_name"], "rag-engine.github-dev.internal")
        self.assertEqual(engine["tls_config"]["cert_file"], "/etc/prometheus/certs/cert.pem")
        self.assertEqual(engine["oauth2"]["client_id"], "github-prometheus")

    def test_plain_targets_unchanged_without_the_flag(self):
        plain = MODULE.render(self.fixture())
        self.assertEqual(self.mtls(False), plain["scrape_configs"])
        for job in plain["scrape_configs"]:
            self.assertNotIn("scheme", job)
            self.assertNotIn("tls_config", job)

    def test_collector_and_self_scrape_stay_plain(self):
        jobs = {job["job_name"]: job for job in self.mtls()}
        for name in ("collector", "certificates", "prometheus"):
            self.assertNotIn("tls_config", jobs[name])

    def test_certificate_readings_are_scraped_from_the_collector(self):
        """证书剩余时间由 Collector 量好、在 8889 给出，与它自己的指标（8888）分开抓。"""
        jobs = {job["job_name"]: job for job in MODULE.render(self.fixture())["scrape_configs"]}
        self.assertEqual(jobs["certificates"], {
            "job_name": "certificates", "static_configs": [{"targets": ["collector:8889"]}]})

    def test_http_mtls_must_be_a_boolean(self):
        for value in ("true", 1, None, "yes"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.mtls(value)

    def test_ipv6_and_hostname_are_supported(self):
        fixture = self.fixture()
        fixture["services"]["gateway"] = "[::1]:17100"
        fixture["services"]["mcp"] = "mcp.internal:7700"
        self.assertEqual(len(MODULE.render(fixture)["scrape_configs"]), 13)


if __name__ == "__main__":
    unittest.main()
