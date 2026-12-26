package com.kellen.security.rpc;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.ServerExpectation.AnyInTrustDomain;
import com.kellen.security.rpc.ServerExpectation.Exact;
import com.kellen.security.rpc.ServerExpectation.NotInPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.kellen.security.rpc.RpcAccessReason.ALLOWED;
import static com.kellen.security.rpc.RpcAccessReason.CALLER_NOT_ALLOWED;
import static com.kellen.security.rpc.RpcAccessReason.FOREIGN_TRUST_DOMAIN;
import static com.kellen.security.rpc.RpcAccessReason.INTERFACE_NOT_IN_POLICY;
import static com.kellen.security.rpc.RpcAccessReason.NO_IDENTITY;
import static com.kellen.security.rpc.RpcAccessReason.SERVER_MISMATCH;
import static com.kellen.security.rpc.RpcSecurityMode.OFF;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 调用方白名单与期望的服务端身份按设计第一期第 3 节的策略表判断；框架自带接口在信任域内互通。
 */
class RpcAccessPolicyTest {

    private static final String SECURITY_CONTEXT = "com.kellen.security.oauth2.SecurityContextRpcService";

    private final RpcAccessPolicy policy = new RpcAccessPolicy(() -> properties(
            Map.of(SECURITY_CONTEXT, rule("user", List.of("ai", "rag")))));

    @Test
    void listedCallerIsAllowed() {
        assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("ai"))))
                .isEqualTo(new CallerDecision(true, ALLOWED, Optional.of(id("ai"))));
    }

    @Test
    void rejectsByReason() {
        assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.empty()).reason()).isEqualTo(NO_IDENTITY);
        assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(SpiffeId.parse("spiffe://other/ai"))).reason())
                .isEqualTo(FOREIGN_TRUST_DOMAIN);
        assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("mcp"))).reason()).isEqualTo(CALLER_NOT_ALLOWED);
        assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(SpiffeId.parse("spiffe://github-dev/ns/ai"))).reason())
                .isEqualTo(CALLER_NOT_ALLOWED);
        assertThat(policy.checkCaller("com.kellen.rpc.Unknown", Optional.of(id("ai"))).reason())
                .isEqualTo(INTERFACE_NOT_IN_POLICY);
    }

    @Test
    void frameworkInterfacesAcceptAnyAuthenticatedServiceInTheTrustDomain() {
        assertThat(policy.checkCaller("org.apache.dubbo.metadata.MetadataService", Optional.of(id("mcp"))).allowed())
                .isTrue();
        assertThat(policy.checkCaller("org.apache.dubbo.metadata.MetadataService", Optional.empty()).reason())
                .isEqualTo(NO_IDENTITY);
        assertThat(policy.checkCaller("org.apache.dubbo.metadata.MetadataService",
                Optional.of(SpiffeId.parse("spiffe://other/mcp"))).reason()).isEqualTo(FOREIGN_TRUST_DOMAIN);
        assertThat(policy.expectedServer("org.apache.dubbo.metadata.MetadataService"))
                .isEqualTo(new AnyInTrustDomain("github-dev"));
    }

    @Test
    void expectedServerComesFromThePolicyTable() {
        assertThat(policy.expectedServer(SECURITY_CONTEXT)).isEqualTo(new Exact(id("user")));
        assertThat(policy.expectedServer("com.kellen.rpc.Unknown")).isEqualTo(new NotInPolicy("com.kellen.rpc.Unknown"));
        assertThat(policy.checkServer(new Exact(id("user")), Optional.of(id("user")))).isEqualTo(ALLOWED);
        assertThat(policy.checkServer(new Exact(id("user")), Optional.of(id("rag")))).isEqualTo(SERVER_MISMATCH);
        assertThat(policy.checkServer(new Exact(id("user")), Optional.empty())).isEqualTo(NO_IDENTITY);
        assertThat(policy.checkServer(new AnyInTrustDomain("github-dev"), Optional.of(id("rag")))).isEqualTo(ALLOWED);
        assertThat(policy.checkServer(new AnyInTrustDomain("github-dev"), Optional.of(SpiffeId.parse("spiffe://other/x"))))
                .isEqualTo(SERVER_MISMATCH);
        assertThat(policy.checkServer(new NotInPolicy("com.kellen.rpc.Unknown"), Optional.of(id("user"))))
                .isEqualTo(INTERFACE_NOT_IN_POLICY);
    }

    /** 灰度按它找目标服务：框架自带接口和表里没有的接口都没有提供方。 */
    @Test
    void theProviderComesFromThePolicyTable() {
        assertThat(policy.providerOf(SECURITY_CONTEXT)).contains("user");
        assertThat(policy.providerOf("com.kellen.rpc.Unknown")).isEmpty();
        assertThat(policy.providerOf("org.apache.dubbo.metadata.MetadataService")).isEmpty();
    }

    @Test
    void anyInTrustDomainUsesTheConfiguredTrustDomain() {
        assertThat(policy.anyInTrustDomain()).isEqualTo(new AnyInTrustDomain("github-dev"));
    }

    @Test
    void effectiveModeFollowsTheRestartRule() {
        assertThat(RpcSecurityMode.effective(OFF, STRICT)).isEqualTo(OFF);
        assertThat(RpcSecurityMode.effective(OFF, PERMISSIVE)).isEqualTo(OFF);
        assertThat(RpcSecurityMode.effective(STRICT, OFF)).isEqualTo(PERMISSIVE);
        assertThat(RpcSecurityMode.effective(PERMISSIVE, STRICT)).isEqualTo(STRICT);
        assertThat(RpcSecurityMode.effective(STRICT, PERMISSIVE)).isEqualTo(PERMISSIVE);
    }

    @Test
    void policyReadsTheCurrentPropertiesOnEveryCall() {
        RpcSecurityProperties current = properties(Map.of(SECURITY_CONTEXT, rule("user", List.of("ai"))));
        RpcAccessPolicy live = new RpcAccessPolicy(() -> current);
        assertThat(live.checkCaller(SECURITY_CONTEXT, Optional.of(id("rag"))).reason()).isEqualTo(CALLER_NOT_ALLOWED);
        current.setServices(Map.of(SECURITY_CONTEXT, rule("user", List.of("ai", "rag"))));
        assertThat(live.checkCaller(SECURITY_CONTEXT, Optional.of(id("rag"))).allowed()).isTrue();
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }

    private static RpcSecurityProperties properties(Map<String, RpcSecurityProperties.ServiceRule> services) {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(STRICT);
        properties.setTrustDomain("github-dev");
        properties.setServices(services);
        return properties;
    }

    private static RpcSecurityProperties.ServiceRule rule(String provider, List<String> callers) {
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider(provider);
        rule.setCallers(callers);
        return rule;
    }
}
