package com.kellen.config.dubbo;

import com.kellen.config.dubbo.RetryFixtures.EmptyDirectory;
import com.kellen.config.dubbo.RetryFixtures.FakeProvider;
import com.kellen.config.dubbo.RetryFixtures.Service;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;
import org.apache.dubbo.rpc.cluster.filter.DefaultFilterChainBuilder;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.kellen.config.dubbo.RetryFixtures.unavailableAfterSend;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 集群层过滤器的两层重试与失败分类：未发出的对任何方法都重试，发出后的连接类失败只对声明了幂等的方法重试，
 * 其余不重试；每次尝试 Dubbo 自己只试一次。
 *
 * <p>调用端 URL 默认 {@code retries=0}，让 Dubbo 自己的失败转移盖不住要测的行为；不该等、不该重试的用例
 * 在过滤器出现之前就能通过，它们是防止过滤器多做事的护栏。“不等”看重试与放弃重试的计数，不卡墙钟
 * （TESTING_SPEC「测试稳定性」）：退避等待之后一定再试一次，没有重试就没有等过。</p>
 */
class ConsumerRetryClusterFilterTest {

    private static final String CANARY_TAG = "retry-canary";

    private static final String GRANT_TOKEN = "retry-test-grant";

    private FrameworkModel framework;

    private ApplicationModel application;

    private ModuleModel module;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void newModel() {
        Metrics.addRegistry(meters);
        framework = new FrameworkModel();
        application = framework.newApplication();
        module = application.getDefaultModule();
    }

    @AfterEach
    void destroyModel() {
        CanaryContext.clear();
        RpcContext.removeContext();
        framework.destroy();
        Metrics.removeRegistry(meters);
        meters.close();
    }

    @Test
    void unprocessedCallWaitsUntilTheProviderIsBack() {
        FakeProvider provider = new FakeProvider(provider(31001)).availableAfter(Duration.ofMillis(300));

        Result result = cluster(consumer(), provider).invoke(RetryFixtures.invocation("write"));

        assertThat(result.getValue()).isEqualTo("ok:write");
        assertThat(provider.calls()).isEqualTo(1);
    }

    @Test
    void noProviderFailsFast() {
        Invoker<Service> cluster = RetryFixtures.join(new EmptyDirectory(consumer().setScopeModel(module)));

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read")))
                .isInstanceOfSatisfying(RpcException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER));
        assertThat(count(ConsumerRetryClusterFilter.RETRIES_METRIC)).as("不等提供方回来、不重试").isZero();
        assertThat(count(ConsumerRetryClusterFilter.GIVE_UPS_METRIC)).isZero();
    }

    /**
     * 目录复查恰在“没有可用提供方”抛出与判类之间把提供方放回：这次尝试开始时就在等复查，仍按未发出重试，而不是当作无提供方
     * 立即失败（换证书重连的实测里出现过）。
     */
    @Test
    void noProviderWhileARecheckWasPendingIsRetriedEvenIfTheRecheckFinishedMeanwhile() {
        FakeProvider provider = new FakeProvider(provider(31001));
        Invoker<Service> chain = new DefaultFilterChainBuilder()
                .buildInvokerChain(provider, CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER);
        Invoker<Service> cluster = RetryFixtures.join(
                new RetryFixtures.RecheckRaceDirectory(consumer().setScopeModel(module), chain));

        Result result = cluster.invoke(RetryFixtures.invocation("write"));

        assertThat(result.getValue()).isEqualTo("ok:write");
        assertThat(provider.calls()).isEqualTo(1);
    }

    @Test
    void canaryTagWithoutMatchingProviderFailsFast() {
        FakeProvider stable = new FakeProvider(provider(31001));
        Invoker<Service> cluster = cluster(consumer("traffic.canary.enabled", "true"), stable);
        bindCanary();

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read")))
                .isInstanceOfSatisfying(RpcException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER));
        assertThat(count(ConsumerRetryClusterFilter.RETRIES_METRIC)).as("不等灰度提供方出现、不重试").isZero();
        assertThat(count(ConsumerRetryClusterFilter.GIVE_UPS_METRIC)).isZero();
        assertThat(stable.calls()).isZero();
    }

    @Test
    void retriesKeepTheCanaryGrantAndRouting() {
        FakeProvider stable = new FakeProvider(provider(31001));
        AtomicReference<String> grantSeen = new AtomicReference<>();
        FakeProvider canary = new FakeProvider(provider(31002, CommonConstants.TAG_KEY, CANARY_TAG))
                .availableAfter(Duration.ofMillis(300))
                .thenReturn(invocation -> {
                    grantSeen.set(invocation.getAttachment(CanaryGrant.ATTACHMENT));
                    return AsyncRpcResult.newDefaultAsyncResult("canary", invocation);
                });
        Invoker<Service> cluster = cluster(consumer("traffic.canary.enabled", "true"), stable, canary);
        bindCanary();

        Result result = cluster.invoke(RetryFixtures.invocation("read"));

        assertThat(result.getValue()).isEqualTo("canary");
        assertThat(grantSeen.get()).isEqualTo(GRANT_TOKEN);
        assertThat(stable.calls()).isZero();
    }

    @Test
    void idempotentMethodIsRetriedAfterASentFailure() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true")).thenThrow(unavailableAfterSend());

        Result result = cluster(consumer(), provider).invoke(RetryFixtures.invocation("read"));

        assertThat(result.getValue()).isEqualTo("ok:read");
        assertThat(provider.calls()).isEqualTo(2);
    }

    @Test
    void undeclaredMethodIsNotRetriedAfterASentFailure() {
        FakeProvider provider = new FakeProvider(provider(31001)).thenThrow(unavailableAfterSend());

        assertThatThrownBy(() -> cluster(consumer(), provider).invoke(RetryFixtures.invocation("read")))
                .isInstanceOf(RpcException.class)
                .hasRootCauseInstanceOf(StatusRpcException.class);
        assertThat(provider.calls()).isEqualTo(1);
    }

    /**
     * Triple 请求发出后的失败不抛出，而是放在结果里：状态异常写进 AppResponse，调用端 RpcExceptionFilter 在结果监听里重抛，
     * 结果的 future 以异常结束（真实连接下见 ConsumerRetryTripleIntegrationTest 的复位用例）。
     */
    @Test
    void idempotentMethodIsRetriedWhenTheFailureComesBackInTheResult() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"))
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(TriRpcStatus.CANCELLED.asException(), invocation));

        Result result = cluster(consumer(), provider).invoke(RetryFixtures.invocation("read"));

        assertThat(result.getValue()).isEqualTo("ok:read");
        assertThat(provider.calls()).isEqualTo(2);
    }

    @Test
    void undeclaredMethodGetsTheFailedResultBackAsIs() {
        FakeProvider provider = new FakeProvider(provider(31001))
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(TriRpcStatus.CANCELLED.asException(), invocation));

        Result result = cluster(consumer(), provider).invoke(RetryFixtures.invocation("read"));

        assertThatThrownBy(result::recreate).isInstanceOf(RpcException.class).hasRootCauseInstanceOf(StatusRpcException.class);
        assertThat(provider.calls()).isEqualTo(1);
    }

    @Test
    void sentRetriesStopAfterThreeAttempts() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"))
                .thenThrow(unavailableAfterSend(), unavailableAfterSend(), unavailableAfterSend(), unavailableAfterSend());

        assertThatThrownBy(() -> cluster(consumer(), provider).invoke(RetryFixtures.invocation("read")))
                .isInstanceOf(RpcException.class);
        assertThat(provider.calls()).isEqualTo(3);
    }

    @Test
    void exhaustedBudgetStopsSentRetries() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"));
        for (int failure = 0; failure < 6; failure++) {
            provider.thenThrow(unavailableAfterSend());
        }
        Invoker<Service> cluster = cluster(consumer(), provider);
        // 5 次不幂等的调用各失败一次，令牌从 10 降到 5，此后不再允许第二层重试。
        for (int call = 0; call < 5; call++) {
            assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("write"))).isInstanceOf(RpcException.class);
        }

        assertThatThrownBy(() -> cluster.invoke(RetryFixtures.invocation("read"))).isInstanceOf(RpcException.class);
        assertThat(provider.calls()).isEqualTo(6);
    }

    @Test
    void timeoutIsNotRetried() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"))
                .thenThrow(new RpcException(RpcException.TIMEOUT_EXCEPTION, "x"));

        assertThatThrownBy(() -> cluster(consumer(), provider).invoke(RetryFixtures.invocation("read")))
                .isInstanceOf(RpcException.class);
        assertThat(provider.calls()).isEqualTo(1);
    }

    @Test
    void businessExceptionIsReturnedAsIs() {
        IllegalStateException business = new IllegalStateException("biz");
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true"))
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(business, invocation));

        Result result = cluster(consumer(), provider).invoke(RetryFixtures.invocation("read"));

        assertThat(result.hasException()).isTrue();
        assertThat(result.getException()).isSameAs(business);
        assertThat(provider.calls()).isEqualTo(1);
    }

    @Test
    void asyncCallIsPassedThrough() {
        FakeProvider provider = new FakeProvider(provider(31001, "read.idempotent", "true")).thenThrow(unavailableAfterSend());
        RpcInvocation invocation = RetryFixtures.invocation("read");
        invocation.setInvokeMode(InvokeMode.ASYNC);
        Invoker<Service> cluster = cluster(consumer(), provider);

        assertThatThrownBy(() -> cluster.invoke(invocation)).isInstanceOf(RpcException.class);
        assertThat(provider.calls()).as("可重试的失败也只调一次，没有等过").isEqualTo(1);
        // 异步调用不进重试循环，连放弃重试也不记。进了循环会记一次 not_idempotent：方法声明了幂等，但协议层只给同步调用标幂等。
        assertThat(count(ConsumerRetryClusterFilter.RETRIES_METRIC)).isZero();
        assertThat(count(ConsumerRetryClusterFilter.GIVE_UPS_METRIC)).isZero();
    }

    /**
     * 集群过滤器里只有熔断在重试之内（每次尝试都过熔断）；调用方并发上限紧挨在重试之外（一个调用连同它的重试只占一个名额），
     * 其余过滤器都在更外面，把整个重试过程当成一次调用。
     */
    @Test
    void onlyTheBreakerSitsInsideTheRetries() {
        List<ClusterFilter> filters = module.getExtensionLoader(ClusterFilter.class).getActivateExtension(
                consumer("traffic.canary.enabled", "true"), CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER);

        assertThat(filters).extracting(filter -> filter.getClass().getSimpleName())
                .contains("ConsumerContextFilter", "DubboCanaryClusterFilter")
                .endsWith("CallerLimitClusterFilter", "ConsumerRetryClusterFilter", "CircuitBreakerClusterFilter");
    }

    @Test
    void dubboFailoverTriesOnlyOncePerAttempt() {
        FakeProvider provider = new FakeProvider(provider(31001)).thenThrow(unavailableAfterSend());
        // 不写 retries，即 Dubbo 默认的失败转移再试 2 次。
        URL withDubboDefaultRetries = RetryFixtures.consumerUrl(module, "timeout", "3000");

        assertThatThrownBy(() -> cluster(withDubboDefaultRetries, provider).invoke(RetryFixtures.invocation("write")))
                .isInstanceOf(RpcException.class);
        assertThat(provider.calls()).isEqualTo(1);
    }

    private double count(String metric) {
        return meters.find(metric).counters().stream().mapToDouble(Counter::count).sum();
    }

    private URL consumer(String... keyValues) {
        String[] parameters = new String[keyValues.length + 4];
        parameters[0] = "timeout";
        parameters[1] = "3000";
        parameters[2] = "retries";
        parameters[3] = "0";
        System.arraycopy(keyValues, 0, parameters, 4, keyValues.length);
        return RetryFixtures.consumerUrl(module, parameters);
    }

    private URL provider(int port, String... keyValues) {
        return RetryFixtures.providerUrl(module, port, keyValues);
    }

    @SafeVarargs
    private Invoker<Service> cluster(URL consumer, Invoker<Service>... providers) {
        return RetryFixtures.cluster(application, consumer, providers);
    }

    private static void bindCanary() {
        CanaryGrant grant = new CanaryGrant("retry-test-provider", CANARY_TAG, Instant.now().plusSeconds(120));
        CanaryContext.set(new CanaryContext.Snapshot(grant, GRANT_TOKEN));
    }
}
