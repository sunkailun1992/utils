package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 补审 I-1：身份过滤器是执行策略的地方，任何配置都不能把它去掉。启动模式不是 off 时，服务或引用最终的 filter 配置（提供方或
 * 消费方配置与服务、引用自己的配置按 Dubbo 的规则拼在一起，含 Nacos 外部配置）去掉了身份过滤器，就在导出或引用之前失败，
 * 不放出一个不核对身份的提供方或消费方。
 */
@Tag("tls")
class IdentityFilterGuardTlsIntegrationTest {

    private TlsDubboHarness harness;

    @AfterEach
    void tearDown() {
        if (harness != null) {
            harness.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = RpcSecurityMode.class, names = {"PERMISSIVE", "STRICT"})
    void exportWithTheIdentityFilterRemovedFails(RpcSecurityMode mode) {
        harness = new TlsDubboHarness(mode, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));

        assertThatThrownBy(() -> harness.export(user, RetryProbeService.class, new IdentityRecordingProvider(), null,
                "-kellenServiceIdentity"))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    @Test
    void exportWithAllDefaultFiltersRemovedFails() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));

        assertThatThrownBy(() -> harness.export(user, RetryProbeService.class, new IdentityRecordingProvider(), null, "-default"))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    /** 复查者的探针：Dubbo 从注册中心分组读到的外部配置里写一行提供方 filter。 */
    @Test
    void providerFilterFromExternalConfigurationCannotRemoveTheIdentityFilter() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        user.modelEnvironment().updateAppExternalConfigMap(Map.of("dubbo.provider.filter", "-kellenServiceIdentity"));

        assertThatThrownBy(() -> harness.export(user, new IdentityRecordingProvider()))
                .hasStackTraceContaining("kellenServiceIdentity");
    }

    /** 去掉全部默认过滤器、再显式列回身份过滤器：身份过滤器仍在，照常导出并执行白名单。 */
    @Test
    void identityFilterListedExplicitlyAfterRemovingDefaultsIsAllowedAndStillEnforces() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                RetryProbeService.class, provider, null, "-default,kellenServiceIdentity");
        RetryProbeService outsider = harness.refer(harness.withIdentity("mcp", harness.identity("mcp")), service);

        assertThatThrownBy(() -> outsider.read("x")).isInstanceOf(RpcException.class);
        assertThat(provider.invocations.get()).isZero();
    }

    /** 启动模式是 off（不装身份）：本来就不核对身份，filter 怎么配都不管。 */
    @Test
    void offModeDoesNotCheckFilters() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.plaintext("user"), RetryProbeService.class,
                new IdentityRecordingProvider(), null, "-kellenServiceIdentity");

        assertThat(service.isExported()).isTrue();
    }

    @Test
    void referenceWithTheExpectationFilterRemovedFails() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        ReferenceConfig<RetryProbeService> reference = harness.reference(harness.withIdentity("ai", harness.identity("ai")),
                RetryProbeService.class, TlsDubboHarness.address(service));
        reference.setFilter("-kellenServerExpectation");

        assertThatThrownBy(reference::get).hasStackTraceContaining("kellenServerExpectation");
    }

    @Test
    void consumerFilterFromExternalConfigurationCannotRemoveTheExpectationFilter() {
        harness = new TlsDubboHarness(RpcSecurityMode.STRICT, rules("user", "ai"));
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                new IdentityRecordingProvider());
        ApplicationModel ai = harness.withIdentity("ai", harness.identity("ai"));
        ai.modelEnvironment().updateAppExternalConfigMap(Map.of("dubbo.consumer.filter", "-default"));

        assertThatThrownBy(() -> harness.refer(ai, service)).hasStackTraceContaining("kellenServerExpectation");
    }
}
