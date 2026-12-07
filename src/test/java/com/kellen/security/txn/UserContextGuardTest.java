package com.kellen.security.txn;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcCallerContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 给业务代码做核对的守卫（计划任务 4）：off 什么也不做，permissive 不通过时记 {@code would_reject}、照常往下走，strict 不通过时记
 * {@code rejected} 并抛出，消息只含原因码。{@code service} 标签取当前 Dubbo 调用的接口名，不在 Dubbo 调用里是 {@code -}。
 */
class UserContextGuardTest {

    private static final String METRIC = "fleet.user.context.decisions";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void stop() {
        Metrics.globalRegistry.remove(registry);
        SecurityStartupModes.resetForTests();
        RpcContext.removeServiceContext();
    }

    @Test
    void offDoesNothing() {
        assertThatCode(() -> guard("off").check("tenant_mismatch", false)).doesNotThrowAnyException();

        assertThat(total()).isZero();
    }

    @Test
    void permissiveRecordsWouldRejectAndContinues() {
        assertThatCode(() -> guard("permissive").check("tenant_mismatch", false)).doesNotThrowAnyException();

        assertThat(count("http", "resource-server", "-", "would_reject", "tenant_mismatch")).isEqualTo(1.0);
    }

    @Test
    void strictThrowsAndRecordsRejected() {
        assertThatThrownBy(() -> guard("strict").check("tenant_mismatch", false))
                .isInstanceOf(UserContextRejectedException.class)
                .hasMessage("tenant_mismatch")
                .extracting("reason").isEqualTo("tenant_mismatch");

        assertThat(count("http", "resource-server", "-", "rejected", "tenant_mismatch")).isEqualTo(1.0);
    }

    @Test
    void passingChecksRecordNothing() {
        guard("strict").check("tenant_mismatch", true);
        guard("permissive").check("tenant_mismatch", true);

        assertThat(total()).isZero();
    }

    @Test
    void insideADubboProviderCallTheTagsNameTheInterface() {
        UserContextGuard guard = guard("permissive");
        RpcContext.getServiceContext().setUrl(URL.valueOf("tri://localhost:50051/com.kellen.rpc.user.UserRpcService"));

        try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(SpiffeId.forService("github-dev", "message"))) {
            guard.check("tenant_mismatch", false);
        }
        guard.check("tenant_mismatch", false);

        assertThat(count("rpc", "provider", "com.kellen.rpc.user.UserRpcService", "would_reject", "tenant_mismatch")).isEqualTo(1.0);
        assertThat(count("http", "resource-server", "-", "would_reject", "tenant_mismatch"))
                .as("调用结束后 Dubbo 上下文里残留的 URL 不算").isEqualTo(1.0);
    }

    private static UserContextGuard guard(String mode) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("modes", Map.of("fleet.security.user-context.mode", mode,
                "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
        return new UserContextGuard(new UserContextModes(environment));
    }

    /**
     * 全局注册表是组合注册表：加入本测试的注册表时会把前面测试登记过的计数器（计数为 0）带进来，所以按计数之和断言，不按有没有计数器。
     */
    private double total() {
        return registry.find(METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double count(String link, String side, String service, String result, String reason) {
        Counter counter = registry.find(METRIC).tag("link", link).tag("side", side).tag("service", service).tag("result", result)
                .tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
