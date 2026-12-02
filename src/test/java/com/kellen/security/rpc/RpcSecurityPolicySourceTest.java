package com.kellen.security.rpc;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.kellen.security.rpc.RpcSecurityMode.OFF;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /**
     * 补审：只查非空时，大写或带空格的信任域、服务名会被接受，之后每次判定都抛意外异常，全服务群调用失败且没有决定计数。
     * 校验按判定时的口径实际构造一次 SPIFFE ID，构造不出就整份拒收。
     */
    @Test
    void trustDomainAndServiceNamesThatAreNotValidSpiffeIdsAreRejected() {
        RpcSecurityPolicySource source = new RpcSecurityPolicySource(properties(STRICT, "github-dev", rule("user", "ai")));

        assertThat(source.update(() -> properties(STRICT, "GitHub-Dev", rule("user", "ai")))).as("信任域大写").isFalse();
        assertThat(source.update(() -> properties(STRICT, "github-dev", rule("ai memory", "ai")))).as("提供方带空格").isFalse();
        assertThat(source.update(() -> properties(STRICT, "github-dev", rule("user", "ai/agent")))).as("调用方多段路径").isFalse();

        assertThat(source.get().getTrustDomain()).isEqualTo("github-dev");
        assertThat(source.get().getServices().get(SECURITY_CONTEXT).getProvider()).isEqualTo("user");
        assertThat(source.get().getServices().get(SECURITY_CONTEXT).getCallers()).containsExactly("ai");
    }

    /** 启动时模式不是 off 而策略不合法：启动失败、写明原因，不等到每次调用才抛错；off 时策略不参与判定，不校验。 */
    @Test
    void startupPolicyThatIsNotOffMustBeValid() {
        assertThatThrownBy(() -> new RpcSecurityPolicySource(properties(STRICT, "GitHub-Dev", rule("user", "ai"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fleet.security.rpc");

        assertThat(new RpcSecurityPolicySource(properties(OFF, null, rule("user", "ai"))).get().getMode()).isEqualTo(OFF);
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
