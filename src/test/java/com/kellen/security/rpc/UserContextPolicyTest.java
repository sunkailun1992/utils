package com.kellen.security.rpc;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略表的用户上下文列（设计第三期“策略表”；计划任务 4）：标了 {@code user-context: required} 的行才有用户上下文规则，
 * {@code scope} 不写是 {@code fleet.rpc}、只许 {@code fleet.rpc} 与 {@code fleet.context}；申请方要的范围由策略表推出。
 * 用第一期的绑定与快照（{@link FleetRpcSecurityPolicyAutoConfiguration#bind}、{@link RpcSecurityPolicySource}），与 Nacos 推送同一条路。
 */
class UserContextPolicyTest {

    private static final String USER_CONTEXT = "com.kellen.security.oauth2.UserContextRpcService";

    private static final String SECURITY_CONTEXT = "com.kellen.security.oauth2.SecurityContextRpcService";

    private static final String USER_RPC = "com.kellen.rpc.user.UserRpcService";

    private static final String RAG = "com.kellen.rpc.rag.RagRetrievalRpcService";

    private static final String MEMORY = "com.kellen.rpc.memory.MemoryRetrievalRpcService";

    private static final String PING = "com.kellen.test.PingRpcService";

    private final RpcSecurityPolicySource source = new RpcSecurityPolicySource(bind(target()));

    private final RpcAccessPolicy policy = new RpcAccessPolicy(source);

    @Test
    void requiredRowsExposeScopeAndMethodAuthorities() {
        assertThat(policy.userContextRule(RAG)).contains(new UserContextRule("fleet.rpc", Map.of()));
        assertThat(policy.userContextRule(USER_CONTEXT)).contains(new UserContextRule("fleet.context", Map.of()));
        assertThat(policy.userContextRule(PING)).contains(new UserContextRule("fleet.rpc", Map.of("ping", "test:ping")));
    }

    @Test
    void rowsWithoutRequiredHaveNoRule() {
        assertThat(policy.userContextRule(SECURITY_CONTEXT)).as("旧接口没标 required").isEmpty();
        assertThat(policy.userContextRule("com.kellen.rpc.NotInPolicy")).as("表里没有").isEmpty();
        assertThat(policy.userContextRule("org.apache.dubbo.metadata.MetadataService")).as("框架自带接口").isEmpty();
    }

    @Test
    void requesterScopeIsDerivedFromThePolicy() {
        assertThat(policy.requesterScope("ai")).as("RagRetrievalRpcService").contains("fleet.rpc");
        assertThat(policy.requesterScope("ai-agent")).as("MemoryRetrievalRpcService").contains("fleet.rpc");
        assertThat(policy.requesterScope("message")).as("UserRpcService").contains("fleet.rpc");
        assertThat(policy.requesterScope("mcp")).as("只调业务上下文接口").contains("fleet.context");
        assertThat(policy.requesterScope("rag")).as("只调业务上下文接口").contains("fleet.context");
        assertThat(policy.requesterScope("gateway")).isEmpty();
        assertThat(policy.requesterScope("user")).isEmpty();
    }

    @Test
    void anUnknownScopeValueFailsTheRefresh() {
        assertThat(source.update(() -> bind(target(p -> p.put(row(USER_CONTEXT) + "scope", "fleet.admin"))))).isFalse();

        assertThat(policy.userContextRule(USER_CONTEXT)).as("沿用旧策略").contains(new UserContextRule("fleet.context", Map.of()));
    }

    /** 只认 {@code required}：拼错的值不能悄悄变成“不要求”。 */
    @Test
    void anUnknownUserContextValueFailsTheRefresh() {
        assertThat(source.update(() -> bind(target(p -> p.put(row(RAG) + "user-context", "requird"))))).isFalse();

        assertThat(policy.userContextRule(RAG)).isPresent();
    }

    /** {@code scope} 与 {@code methods} 只在标了 {@code required} 的行有意义：写在别的行多半是漏了 {@code required}。 */
    @Test
    void scopeOrMethodsWithoutRequiredFailTheRefresh() {
        assertThat(source.update(() -> bind(target(p -> p.put(row(SECURITY_CONTEXT) + "scope", "fleet.context"))))).isFalse();
        assertThat(source.update(() -> bind(target(p -> p.put(row(SECURITY_CONTEXT) + "methods.resolve.authority", "x:y")))))
                .isFalse();

        assertThat(policy.userContextRule(SECURITY_CONTEXT)).isEmpty();
    }

    @Test
    void aBlankMethodAuthorityFailsTheRefresh() {
        assertThat(source.update(() -> bind(target(p -> p.put(row(PING) + "methods.ping.authority", " "))))).isFalse();

        assertThat(policy.userContextRule(PING)).contains(new UserContextRule("fleet.rpc", Map.of("ping", "test:ping")));
    }

    @Test
    void aRefreshThatChangesTheUserContextColumnsTakesEffect() {
        assertThat(source.update(() -> bind(target(p -> {
            p.remove(row(RAG) + "user-context");
            p.put(row(PING) + "methods.pong.authority", "test:pong");
        })))).isTrue();

        assertThat(policy.userContextRule(RAG)).isEmpty();
        assertThat(policy.requesterScope("ai")).as("ai 仍是 PingRpcService 的调用方").contains("fleet.rpc");
        assertThat(policy.userContextRule(PING).map(UserContextRule::methodAuthorities))
                .contains(Map.of("ping", "test:ping", "pong", "test:pong"));
    }

    /** 目标形态（计划“策略表”）加一个测试接口：{@code methods.ping.authority=test:ping}。 */
    private static Map<String, Object> target() {
        return target(p -> {
        });
    }

    private static Map<String, Object> target(Consumer<Map<String, Object>> change) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("fleet.security.trust-domain", "github-dev");
        p.put("fleet.security.rpc.mode", "strict");
        rule(p, USER_CONTEXT, "user", "ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report");
        p.put(row(USER_CONTEXT) + "user-context", "required");
        p.put(row(USER_CONTEXT) + "scope", "fleet.context");
        rule(p, SECURITY_CONTEXT, "user", "ai", "ai-agent", "ai-memory", "mcp", "message", "rag", "report");
        rule(p, USER_RPC, "user", "message");
        p.put(row(USER_RPC) + "user-context", "required");
        rule(p, RAG, "rag", "ai");
        p.put(row(RAG) + "user-context", "required");
        rule(p, MEMORY, "ai-memory", "ai-agent");
        p.put(row(MEMORY) + "user-context", "required");
        rule(p, PING, "rag", "ai");
        p.put(row(PING) + "user-context", "required");
        p.put(row(PING) + "methods.ping.authority", "test:ping");
        change.accept(p);
        return p;
    }

    private static void rule(Map<String, Object> p, String service, String provider, String... callers) {
        p.put(row(service) + "provider", provider);
        for (int i = 0; i < callers.length; i++) {
            p.put(row(service) + "callers[" + i + "]", callers[i]);
        }
    }

    private static String row(String service) {
        return "fleet.security.rpc.services.[" + service + "].";
    }

    private static RpcSecurityProperties bind(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("policy", properties));
        return FleetRpcSecurityPolicyAutoConfiguration.bind(environment);
    }
}
