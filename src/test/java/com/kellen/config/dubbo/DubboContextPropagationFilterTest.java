package com.kellen.config.dubbo;

import com.baomidou.dynamic.datasource.toolkit.DynamicDataSourceContextHolder;
import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.TrafficGovernanceHeaders;
import com.kellen.utils.context.DynamicSourceTtl;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.seata.core.context.RootContext;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

class DubboContextPropagationFilterTest {

    private final DubboContextPropagationFilter filter = new DubboContextPropagationFilter();

    @AfterEach
    void tearDown() {
        if (RootContext.getXID() != null) {
            RootContext.unbind();
        }
        DynamicSourceTtl.clear();
        TenantContextHolder.clear();
        TrafficGovernanceContext.clear();
        CanaryContext.clear();
    }

    @Test
    void consumerAttachesDatasourceTenantSeataXidAndTrafficContext() {
        DynamicSourceTtl.push(DynamicSourceTtl.SLAVE_DATASOURCE);
        TenantContextHolder.setTenantId("1001");
        RootContext.bind("xid-consumer");
        TrafficGovernanceContext.set(new TrafficGovernanceContext.Snapshot("2.0.0", "canary", "gray", 20));
        RpcInvocation invocation = invocation();

        filter.invoke(new TestInvoker(CommonConstants.CONSUMER, ignored -> new AppResponse("ok")), invocation);

        assertThat(invocation.getAttachment("dataSource")).isEqualTo(DynamicSourceTtl.SLAVE_DATASOURCE);
        assertThat(invocation.getAttachment("tenantId")).isEqualTo("1001");
        assertThat(invocation.getAttachment("tenant-id")).isEqualTo("1001");
        assertThat(invocation.getAttachment("X-Tenant-Id")).isEqualTo("1001");
        assertThat(invocation.getAttachment(RootContext.KEY_XID)).isEqualTo("xid-consumer");
        assertThat(invocation.getAttachment("tx_xid")).isEqualTo("xid-consumer");
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.RELEASE_VERSION)).isEqualTo("2.0.0");
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.RELEASE_VERSION_ATTACHMENT)).isEqualTo("2.0.0");
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.TRAFFIC_LANE)).isEqualTo("canary");
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.TRAFFIC_LANE_ATTACHMENT)).isEqualTo("canary");
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.CANARY_TAG)).isEqualTo("gray");
        assertThat(invocation.getAttachment(CommonConstants.TAG_KEY)).isNull();
        assertThat(invocation.getAttachment(CommonConstants.DUBBO_TAG_HEADER)).isNull();
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.CANARY_WEIGHT)).isEqualTo("20");
        assertThat(invocation.getAttachment(TrafficGovernanceHeaders.CANARY_WEIGHT_ATTACHMENT)).isEqualTo("20");
    }

    @Test
    void providerBindsAndCleansDatasourceTenantSeataXidAndTrafficContext() {
        RpcInvocation invocation = invocation();
        invocation.setAttachment("dataSource", DynamicSourceTtl.SLAVE_DATASOURCE);
        invocation.setAttachment("tenantId", "1001");
        invocation.setAttachment(RootContext.KEY_XID, "xid-provider");
        invocation.setAttachment(TrafficGovernanceHeaders.RELEASE_VERSION_ATTACHMENT, "2.0.0");
        invocation.setAttachment(TrafficGovernanceHeaders.TRAFFIC_LANE_ATTACHMENT, "canary");
        invocation.setAttachment(CommonConstants.TAG_KEY, "gray");
        invocation.setAttachment(TrafficGovernanceHeaders.CANARY_WEIGHT_ATTACHMENT, "20");
        AtomicReference<String> dataSourceInProvider = new AtomicReference<>();
        AtomicReference<String> dynamicHolderInProvider = new AtomicReference<>();
        AtomicReference<String> tenantInProvider = new AtomicReference<>();
        AtomicReference<String> xidInProvider = new AtomicReference<>();
        AtomicReference<TrafficGovernanceContext.Snapshot> trafficInProvider = new AtomicReference<>();

        filter.invoke(new TestInvoker(CommonConstants.PROVIDER, ignored -> {
            dataSourceInProvider.set(DynamicSourceTtl.get());
            dynamicHolderInProvider.set(DynamicDataSourceContextHolder.peek());
            tenantInProvider.set(TenantContextHolder.getTenantId());
            xidInProvider.set(RootContext.getXID());
            trafficInProvider.set(TrafficGovernanceContext.get());
            return new AppResponse("ok");
        }), invocation);

        assertThat(dataSourceInProvider).hasValue(DynamicSourceTtl.SLAVE_DATASOURCE);
        assertThat(dynamicHolderInProvider).hasValue(DynamicSourceTtl.SLAVE_DATASOURCE);
        assertThat(tenantInProvider).hasValue("1001");
        assertThat(xidInProvider).hasValue("xid-provider");
        assertThat(trafficInProvider.get().releaseVersion()).isEqualTo("2.0.0");
        assertThat(trafficInProvider.get().lane()).isEqualTo("canary");
        assertThat(trafficInProvider.get().canaryTag()).isEqualTo("gray");
        assertThat(trafficInProvider.get().canaryWeight()).isEqualTo(20);
        assertThat(RootContext.getXID()).isNull();
        assertThat(TenantContextHolder.getTenantId()).isNull();
        assertThat(TrafficGovernanceContext.get()).isNull();
        assertThat(DynamicSourceTtl.peek()).isNull();
        assertThat(DynamicDataSourceContextHolder.peek()).isNull();
    }

    private RpcInvocation invocation() {
        return new RpcInvocation("test", "TestService", "", new Class<?>[0], new Object[0]);
    }

    /** 正常实例：普通请求和带有效凭据的灰度请求都收，后者的标记写进上下文、留给下一跳。 */
    @Test
    void aNormalInstanceServesPlainAndMarkedCalls() {
        filter.setCanaryPolicy(CanaryTestPolicies.stable("report", "user"));
        AtomicReference<CanaryContext.Snapshot> seen = new AtomicReference<>();

        try (var observation = mockStatic(TrafficRouteObservation.class)) {
            filter.invoke(recordingProvider(seen), invocation());
            assertThat(seen).hasValue(null);
            observation.verifyNoInteractions();

            filter.invoke(recordingProvider(seen), granted(CanaryTestPolicies.grantFor("report")));
            assertThat(seen).hasValue(CanaryTestPolicies.MARKED);
            observation.verify(() -> TrafficRouteObservation.record("dubbo_provider", "stable", "selected"));
            observation.verifyNoMoreInteractions();
        }
        assertThat(CanaryContext.get()).as("处理完不留在线程上").isNull();
    }

    /** 灰度实例只收带有效凭据的调用：绕过选路直接连过来的普通请求进不来。 */
    @Test
    void aCanaryInstanceServesOnlyMarkedCalls() {
        filter.setCanaryPolicy(CanaryTestPolicies.canary("report"));
        AtomicReference<CanaryContext.Snapshot> seen = new AtomicReference<>();

        try (var observation = mockStatic(TrafficRouteObservation.class)) {
            assertForbidden(recordingProvider(seen), invocation(), "requires a grant");
            assertThat(seen).hasValue(null);
            filter.invoke(recordingProvider(seen), granted(CanaryTestPolicies.grantFor("report")));
            assertThat(seen).hasValue(CanaryTestPolicies.MARKED);
            observation.verify(() -> TrafficRouteObservation.record("dubbo_provider", "canary", "rejected"));
            observation.verify(() -> TrafficRouteObservation.record("dubbo_provider", "canary", "selected"));
            observation.verifyNoMoreInteractions();
        }
    }

    /** 伪造的、签给别的服务的凭据，两种实例都拒绝，不当普通请求放过去；没有接上 Spring 时什么凭据都不认。 */
    @Test
    void invalidGrantsAreRefusedByEveryInstance() {
        AtomicReference<CanaryContext.Snapshot> seen = new AtomicReference<>();
        for (CanaryPolicy policy : List.of(CanaryTestPolicies.stable("report", "report"), CanaryTestPolicies.canary("report"))) {
            filter.setCanaryPolicy(policy);
            for (String token : List.of("forged", CanaryTestPolicies.grantFor("user"))) {
                assertForbidden(recordingProvider(seen), granted(token), "Invalid canary grant");
            }
        }
        DubboContextPropagationFilter detached = new DubboContextPropagationFilter();
        assertThatThrownBy(() -> detached.invoke(recordingProvider(seen), granted(CanaryTestPolicies.grantFor("report"))))
                .isInstanceOf(RpcException.class);
        assertThat(seen).as("一次也没进到业务里").hasValue(null);
    }

    /** 取元数据这类框架自带的接口没有灰度之分：灰度实例上不带凭据也能调。 */
    @Test
    void frameworkInterfacesNeedNoGrant() {
        filter.setCanaryPolicy(CanaryTestPolicies.canary("report"));
        TestInvoker metadata = new TestInvoker(CommonConstants.PROVIDER, "org.apache.dubbo.metadata.MetadataService",
                ignored -> new AppResponse("ok"));

        assertThat(filter.invoke(metadata, invocation()).getValue()).isEqualTo("ok");
    }

    private void assertForbidden(TestInvoker provider, RpcInvocation invocation, String message) {
        assertThatThrownBy(() -> filter.invoke(provider, invocation)).isInstanceOfSatisfying(RpcException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION)).hasMessageContaining(message);
    }

    private static TestInvoker recordingProvider(AtomicReference<CanaryContext.Snapshot> seen) {
        return new TestInvoker(CommonConstants.PROVIDER, ignored -> {
            seen.set(CanaryContext.get());
            return new AppResponse("ok");
        });
    }

    private RpcInvocation granted(String token) {
        RpcInvocation invocation = invocation();
        invocation.setAttachment(CanaryGrant.ATTACHMENT, token);
        return invocation;
    }

    private static class TestInvoker implements Invoker<Object> {

        private final URL url;

        private final Function<Invocation, Result> handler;

        private TestInvoker(String side, Function<Invocation, Result> handler) {
            this(side, "com.kellen.TestService", handler);
        }

        private TestInvoker(String side, String interfaceName, Function<Invocation, Result> handler) {
            this.url = URL.valueOf("tri://127.0.0.1:20880/" + interfaceName).addParameter(CommonConstants.SIDE_KEY, side);
            this.handler = handler;
        }

        @Override
        public Class<Object> getInterface() {
            return Object.class;
        }

        @Override
        public Result invoke(Invocation invocation) throws RpcException {
            return handler.apply(invocation);
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void destroy() {
        }
    }
}
