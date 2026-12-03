package com.kellen.security.http;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Optional;

import static com.kellen.security.http.HttpAccessReason.CALLER_NOT_ALLOWED;
import static com.kellen.security.http.HttpAccessReason.FOREIGN_TRUST_DOMAIN;
import static com.kellen.security.http.HttpAccessReason.NO_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 按策略表的 HTTP 部分判定调用方：管理请求只认管理调用方；具名路由按服务与路径命中，其余走默认路由；没证书是没有身份；
 * 别的信任域拒绝。
 */
class HttpAccessPolicyTest {

    private final HttpAccessPolicy policy = new HttpAccessPolicy(
            new HttpSecurityPolicySource(HttpSecurityPolicy.bind(policyEnvironment("strict")), SecurityMode.STRICT));

    @BeforeEach
    @AfterEach
    void reset() {
        SecurityStartupModes.resetForTests();
    }

    @Test
    void defaultRouteAllowsOnlyTheDefaultCallers() {
        assertThat(policy.check(policy.routeOf("user", "/api/users/1", false), peer("gateway")).allowed()).isTrue();
        assertThat(policy.check("default", peer("dev-tools")).allowed()).isTrue();
        assertThat(policy.check("default", peer("rag")).reason()).isEqualTo(CALLER_NOT_ALLOWED);
    }

    @Test
    void namedRouteMatchesByServiceAndPath() {
        assertThat(policy.routeOf("ai-agent", "/api/agents/model", false)).isEqualTo("ai-agent-api");
        assertThat(policy.routeOf("ai-agent", "/api/agents/patients/1/analysis", false)).isEqualTo("ai-agent-api");
        assertThat(policy.routeOf("ai", "/api/agents/model", false)).isEqualTo("default");
        assertThat(policy.routeOf("ai-agent", "/api/other", false)).isEqualTo("default");
        assertThat(policy.check("ai-agent-api", peer("ai")).allowed()).isTrue();
        assertThat(policy.check("default", peer("ai")).reason()).isEqualTo(CALLER_NOT_ALLOWED);
    }

    @Test
    void managementRequestsUseTheManagementCallers() {
        assertThat(policy.routeOf("user", "/actuator/prometheus", true)).isEqualTo("management");
        assertThat(policy.check(policy.routeOf("user", "/actuator/prometheus", true), peer("prometheus")).allowed()).isTrue();
        assertThat(policy.check("management", peer("gateway")).reason()).isEqualTo(CALLER_NOT_ALLOWED);
        assertThat(policy.check("default", peer("prometheus")).reason()).isEqualTo(CALLER_NOT_ALLOWED);
    }

    @Test
    void noCertificateIsNoIdentity() {
        HttpAccessDecision decision = policy.check("default", Optional.empty());
        assertThat(decision.reason()).isEqualTo(NO_IDENTITY);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.route()).isEqualTo("default");
    }

    @Test
    void foreignTrustDomainIsRejected() {
        assertThat(policy.check("default", Optional.of(SpiffeId.parse("spiffe://other/gateway"))).reason())
                .isEqualTo(FOREIGN_TRUST_DOMAIN);
    }

    @Test
    void effectiveModeFollowsTheHttpStartupMode() {
        assertThat(policy.effectiveMode()).as("没记启动模式按 off").isEqualTo(SecurityMode.OFF);
        SecurityStartupModes.record("http", SecurityMode.PERMISSIVE);
        assertThat(policy.effectiveMode()).as("运行中可从 permissive 收紧到 strict").isEqualTo(SecurityMode.STRICT);
    }

    static MockEnvironment policyEnvironment(String mode) {
        return new MockEnvironment()
                .withProperty("fleet.security.trust-domain", "github-dev")
                .withProperty("fleet.security.http.mode", mode)
                .withProperty("fleet.security.http.management-callers[0]", "prometheus")
                .withProperty("fleet.security.http.management-callers[1]", "dev-tools")
                .withProperty("fleet.security.http.default-callers[0]", "gateway")
                .withProperty("fleet.security.http.default-callers[1]", "dev-tools")
                .withProperty("fleet.security.http.routes.ai-agent-api.service", "ai-agent")
                .withProperty("fleet.security.http.routes.ai-agent-api.paths[0]", "/api/agents/**")
                .withProperty("fleet.security.http.routes.ai-agent-api.callers[0]", "gateway")
                .withProperty("fleet.security.http.routes.ai-agent-api.callers[1]", "ai")
                .withProperty("fleet.security.http.routes.ai-agent-api.callers[2]", "dev-tools");
    }

    private static Optional<SpiffeId> peer(String service) {
        return Optional.of(SpiffeId.forService("github-dev", service));
    }
}
