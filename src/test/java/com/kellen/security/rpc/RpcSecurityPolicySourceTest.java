package com.kellen.security.rpc;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.kellen.security.rpc.RpcSecurityMode.OFF;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略快照：判定读的是一份不可变的副本；新推送校验通过才整份替换，不通过就保留上一份。
 */
class RpcSecurityPolicySourceTest {

    private static final String SECURITY_CONTEXT = "com.kellen.security.oauth2.SecurityContextRpcService";

    @Test
    void snapshotIsACopyThatLaterChangesToTheBoundBeanDoNotReach() {
        RpcSecurityProperties bound = properties(STRICT, "github-dev", rule("user", "ai"));
        RpcSecurityPolicySource source = new RpcSecurityPolicySource(bound);

        bound.setMode(OFF);
        bound.setTrustDomain(null);
        bound.setServices(Map.of());

        assertThat(source.get().getMode()).isEqualTo(STRICT);
        assertThat(source.get().getTrustDomain()).isEqualTo("github-dev");
        assertThat(source.get().getServices()).containsOnlyKeys(SECURITY_CONTEXT);
    }

    @Test
    void invalidUpdatesKeepThePreviousPolicy() {
        RpcSecurityPolicySource source = new RpcSecurityPolicySource(properties(STRICT, "github-dev", rule("user", "ai")));

        assertThat(source.update(() -> {
            throw new IllegalArgumentException("mode 不是 off、permissive、strict 之一");
        })).isFalse();
        assertThat(source.update(() -> properties(STRICT, " ", rule("user", "ai")))).isFalse();
        assertThat(source.update(() -> properties(STRICT, "github-dev", rule(" ", "ai")))).isFalse();
        assertThat(source.update(() -> properties(STRICT, "github-dev", rule("user", " ")))).isFalse();
        assertThat(source.get().getMode()).isEqualTo(STRICT);
        assertThat(source.get().getServices().get(SECURITY_CONTEXT).getCallers()).containsExactly("ai");

        assertThat(source.update(() -> properties(PERMISSIVE, "github-dev", rule("user", "ai", "rag")))).isTrue();
        assertThat(source.get().getMode()).isEqualTo(PERMISSIVE);
        assertThat(source.get().getServices().get(SECURITY_CONTEXT).getCallers()).containsExactly("ai", "rag");
    }

    private static RpcSecurityProperties properties(RpcSecurityMode mode, String trustDomain, RpcSecurityProperties.ServiceRule rule) {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(mode);
        properties.setTrustDomain(trustDomain);
        Map<String, RpcSecurityProperties.ServiceRule> services = new LinkedHashMap<>();
        services.put(SECURITY_CONTEXT, rule);
        properties.setServices(services);
        return properties;
    }

    private static RpcSecurityProperties.ServiceRule rule(String provider, String... callers) {
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider(provider);
        rule.setCallers(List.of(callers));
        return rule;
    }
}
