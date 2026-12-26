package com.kellen.config.dubbo;

import com.kellen.config.dubbo.RetryFixtures.Service;
import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.cluster.router.tag.TagStateRouter;
import org.apache.dubbo.rpc.cluster.router.tag.model.TagRouterRule;
import org.apache.dubbo.rpc.cluster.router.tag.model.TagRuleParser;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.kellen.config.dubbo.RetryFixtures.PROVIDER;
import static com.kellen.traffic.CanaryTestPolicies.KEY;
import static com.kellen.traffic.CanaryTestPolicies.MARKED;
import static com.kellen.traffic.CanaryTestPolicies.TAG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 灰度请求在 Dubbo 上怎么选实例、带什么凭据：目标有灰度实例就只去灰度实例，没起来就报错；目标没有灰度实例就去正常实例，标记照样带过去；
 * 普通请求绝不落到灰度实例。
 */
class DubboCanaryRoutingTest {

    private final FrameworkModel framework = new FrameworkModel();

    private final ApplicationModel application = framework.newApplication();

    private final ModuleModel module = application.getDefaultModule();

    private MockedStatic<TrafficRouteObservation> observation;

    @BeforeEach
    void targetHasACanary() {
        observation = mockStatic(TrafficRouteObservation.class);
        RetryFixtures.useCanary(module, CanaryTestPolicies.stable("ai", PROVIDER));
    }

    @AfterEach
    void destroyModel() {
        CanaryContext.clear();
        RpcContext.removeContext();
        framework.destroy();
        observation.close();
    }

    @Test
    void scopedCallRestoresTheExistingContextWhenActionFails() {
        CanaryContext.set(MARKED);

        assertThatThrownBy(() -> CanaryContext.callWith(null, () -> {
            assertThat(CanaryContext.get()).isNull();
            throw new IllegalStateException("fixture failure");
        })).hasMessage("fixture failure");

        assertThat(CanaryContext.get()).isSameAs(MARKED);
    }

    @Test
    void aMarkedRequestGoesToTheCanaryAndAPlainOneOnTheSameThreadDoesNot() {
        RecordingProvider stable = new RecordingProvider("stable", 31001, null);
        RecordingProvider canary = new RecordingProvider("canary", 31002, TAG);
        Invoker<Service> cluster = cluster(stable, canary);
        CanaryContext.set(MARKED);

        assertThat(cluster.invoke(invocation()).getValue()).isEqualTo("canary");
        assertThat(canary.grants).hasSize(1);
        assertSignedForTheProvider(canary.grants.get(0));
        CanaryContext.clear();

        assertThat(cluster.invoke(invocation()).getValue()).isEqualTo("stable");
        assertThat(stable.grants).containsExactly((String) null);
        assertThat(canary.grants).hasSize(1);
        verifyDecisions("canary", "selected");
        verifyDecisions("stable", "selected");
        observation.verifyNoMoreInteractions();
    }

    /** 目标没有灰度实例：由正常实例处理，凭据照样签给它，它再往下一跳还能回到灰度。 */
    @Test
    void aTargetWithoutACanaryIsServedByTheNormalInstanceAndKeepsTheMark() {
        RetryFixtures.useCanary(module, CanaryTestPolicies.stable("ai", "rag"));
        RecordingProvider stable = new RecordingProvider("stable", 31001, null);
        CanaryContext.set(MARKED);

        assertThat(cluster(stable).invoke(invocation()).getValue()).isEqualTo("stable");

        assertThat(stable.grants).hasSize(1);
        assertSignedForTheProvider(stable.grants.get(0));
        verifyDecisions("stable", "selected");
        observation.verifyNoMoreInteractions();
    }

    @Test
    void aCanaryThatIsNotRunningIsAnErrorAndNeverFallsBack() {
        RecordingProvider stable = new RecordingProvider("stable", 31001, null);
        Invoker<Service> cluster = cluster(stable);
        CanaryContext.set(MARKED);

        assertThatThrownBy(() -> cluster.invoke(invocation())).isInstanceOf(RpcException.class);

        assertThat(stable.grants).isEmpty();
        verifyDecisions("canary", "unavailable");
        observation.verifyNoMoreInteractions();
    }

    @Test
    void aPlainRequestNeverReachesACanary() {
        RecordingProvider canary = new RecordingProvider("canary", 31002, TAG);
        Invoker<Service> cluster = cluster(canary);

        assertThatThrownBy(() -> cluster.invoke(invocation())).isInstanceOf(RpcException.class);

        assertThat(canary.grants).isEmpty();
        verifyDecisions("stable", "unavailable");
        observation.verifyNoMoreInteractions();
    }

    /** Dubbo 会把入站调用的附件自动带到出站：上一跳的凭据不是签给下一跳的，普通请求不带，灰度请求换成新签的。 */
    @Test
    void theGrantOfThePreviousHopIsNeverForwarded() {
        String inherited = CanaryTestPolicies.grantFor("ai");
        RecordingProvider stable = new RecordingProvider("stable", 31001, null);
        RecordingProvider canary = new RecordingProvider("canary", 31002, TAG);
        Invoker<Service> cluster = cluster(stable, canary);

        RpcContext.getServerAttachment().setAttachment(CanaryGrant.ATTACHMENT, inherited);
        cluster.invoke(invocation());
        CanaryContext.set(MARKED);
        RpcContext.getServerAttachment().setAttachment(CanaryGrant.ATTACHMENT, inherited);
        cluster.invoke(invocation());

        assertThat(stable.grants).containsExactly((String) null);
        assertThat(canary.grants).hasSize(1).doesNotContain(inherited);
        assertSignedForTheProvider(canary.grants.get(0));
    }

    /** 策略表里没有这个接口，就不知道它由哪个服务提供，凭据没法签：灰度请求报错，不悄悄当普通请求发出去。 */
    @Test
    void aMarkedCallToAnInterfaceOutsideThePolicyIsRefused() {
        RecordingProvider stable = new RecordingProvider("stable", 31001, null);
        RecordingProvider canary = new RecordingProvider("canary", 31002, TAG);
        Invoker<Service> cluster = cluster(stable, canary);
        useCanaryWithAnEmptyPolicy(CanaryTestPolicies.stable("ai", PROVIDER));

        assertThat(cluster.invoke(invocation()).getValue()).as("普通请求不受影响").isEqualTo("stable");
        CanaryContext.set(MARKED);
        assertThatThrownBy(() -> cluster.invoke(invocation())).isInstanceOfSatisfying(RpcException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION))
                .hasMessageContaining(RetryFixtures.INTERFACE);

        assertThat(stable.grants).hasSize(1);
        assertThat(canary.grants).isEmpty();
        verifyDecisions("stable", "selected");
        verifyDecisions("canary", "rejected");
        observation.verifyNoMoreInteractions();
    }

    /** 取元数据这类框架自带的接口没有灰度之分：不加标签、不带凭据，也不记去向。 */
    @Test
    void frameworkInterfacesTakeNoPartInCanaryRouting() {
        String metadata = "org.apache.dubbo.metadata.MetadataService";
        Invoker<?> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(new URL("tri", "provider.test", 31001, metadata, Map.of("interface", metadata)));
        when(invoker.invoke(any())).thenReturn(null);
        RpcInvocation invocation = invocation();
        invocation.setAttachment(CanaryGrant.ATTACHMENT, CanaryTestPolicies.grantFor("ai"));
        CanaryContext.set(MARKED);

        RetryFixtures.clusterFilter(module, "kellenCanaryRouting", DubboCanaryClusterFilter.class).invoke(invoker, invocation);

        assertThat(invocation.getAttachment(CanaryGrant.ATTACHMENT)).isNull();
        assertThat(invocation.getAttachment(CommonConstants.TAG_KEY)).isNull();
        observation.verifyNoInteractions();
    }

    @Test
    void transportFailureAfterSelectionDoesNotEmitASecondDecision() {
        RecordingProvider stable = new RecordingProvider("stable", 31001, null, true);
        Invoker<Service> cluster = cluster(stable);

        assertThatThrownBy(() -> cluster.invoke(invocation())).isInstanceOf(RpcException.class);

        assertThat(stable.grants).hasSize(1);
        verifyDecisions("stable", "selected");
        observation.verifyNoMoreInteractions();
    }

    /** 别的动态路由规则把灰度请求指到了正常实例：发出之前拦下。 */
    @Test
    void aConflictingRuleCannotSendAMarkedRequestToANormalInstance() {
        RecordingProvider stable = new RecordingProvider("stable", 31001, null);
        RecordingProvider canary = new RecordingProvider("canary", 31002, TAG);
        StaticDirectory<Service> directory = directory(stable, canary);
        directory.buildRouterChain();
        TagRouterRule rule = TagRuleParser.parse("""
                configVersion: v2.7
                key: retry-test-provider
                enabled: true
                force: true
                runtime: true
                tags:
                  - name: %s
                    addresses: ["192.0.2.1:31001"]
                """.formatted(TAG));
        TagStateRouter<?> router = directory.getRouterChain().getCurrentChain().getStateRouters().stream()
                .filter(TagStateRouter.class::isInstance)
                .map(TagStateRouter.class::cast)
                .findFirst()
                .orElseThrow();
        rule.init(router);
        router.setTagRouterRule(rule);
        Invoker<Service> cluster = RetryFixtures.join(directory);
        CanaryContext.set(MARKED);

        assertThatThrownBy(() -> cluster.invoke(invocation())).isInstanceOf(RpcException.class)
                .hasRootCauseMessage(DubboCanaryProviderGuard.MISMATCH);

        assertThat(stable.grants).isEmpty();
        assertThat(canary.grants).isEmpty();
        verifyDecisions("canary", "rejected");
        observation.verifyNoMoreInteractions();
    }

    /** 反过来也拦：没有标签路由时（直连、别的规则），普通请求选到了灰度实例，发出之前拦下。 */
    @Test
    void aPlainRequestThatPickedACanaryIsStoppedBeforeItIsSent() {
        RecordingProvider canary = new RecordingProvider("canary", 31002, TAG);
        Invoker<Service> cluster = RetryFixtures.join(directory(canary));

        assertThatThrownBy(() -> cluster.invoke(invocation())).isInstanceOf(RpcException.class)
                .hasRootCauseMessage(DubboCanaryProviderGuard.MISMATCH);

        assertThat(canary.grants).isEmpty();
        verifyDecisions("stable", "rejected");
        observation.verifyNoMoreInteractions();
    }

    private void verifyDecisions(String mode, String decision) {
        observation.verify(() -> TrafficRouteObservation.record("dubbo_consumer", mode, decision));
    }

    private static void assertSignedForTheProvider(String token) {
        CanaryGrant grant = CanaryGrant.verify(token, KEY, Instant.now());
        assertThat(grant).as("凭据有效").isNotNull();
        assertThat(grant.service()).isEqualTo(PROVIDER);
        assertThat(grant.tag()).isEqualTo(TAG);
    }

    private void useCanaryWithAnEmptyPolicy(CanaryPolicy policy) {
        RetryFixtures.useCanary(module, policy, Map.of());
    }

    private Invoker<Service> cluster(RecordingProvider... providers) {
        StaticDirectory<Service> directory = directory(providers);
        directory.buildRouterChain();
        return RetryFixtures.join(directory);
    }

    private StaticDirectory<Service> directory(RecordingProvider... providers) {
        URL consumer = RetryFixtures.consumerUrl(module, "timeout", "3000", "retries", "0");
        return new StaticDirectory<>(consumer, RetryFixtures.consumerChains(providers));
    }

    private static RpcInvocation invocation() {
        return RetryFixtures.invocation("write");
    }

    /** 记下每次调用带的凭据的提供方。 */
    private final class RecordingProvider implements Invoker<Service> {

        private final String identity;

        private final URL url;

        private final boolean unavailable;

        private final List<String> grants = new ArrayList<>();

        private RecordingProvider(String identity, int port, String tag) {
            this(identity, port, tag, false);
        }

        private RecordingProvider(String identity, int port, String tag, boolean unavailable) {
            this.identity = identity;
            this.unavailable = unavailable;
            URL provider = tag == null ? RetryFixtures.providerUrl(module, port)
                    : RetryFixtures.providerUrl(module, port, CommonConstants.TAG_KEY, tag);
            // 标签规则按地址匹配时要解析主机名，而且不认本机回环地址，所以写文档保留地址；不会真的连它。
            this.url = provider.setHost("192.0.2.1");
        }

        @Override
        public Class<Service> getInterface() {
            return Service.class;
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public Result invoke(Invocation invocation) {
            grants.add(invocation.getAttachment(CanaryGrant.ATTACHMENT));
            if (unavailable) {
                throw new RpcException(RpcException.NETWORK_EXCEPTION, "fixture transport failed");
            }
            return AsyncRpcResult.newDefaultAsyncResult(identity, invocation);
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
