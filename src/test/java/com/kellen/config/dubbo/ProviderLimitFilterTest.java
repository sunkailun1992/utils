package com.kellen.config.dubbo;

import com.kellen.config.dubbo.RetryFixtures.FakeProvider;
import com.kellen.config.dubbo.tls.ServiceIdentityFilter;
import com.kellen.config.dubbo.tls.TxnTokenProviderFilter;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.FleetResilienceAutoConfiguration;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.spring.extension.SpringExtensionInjector;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 提供方并发上限（设计稿“Dubbo 提供方”）：整个进程一个上限，满了新请求立刻以“过载”（{@code RESOURCE_EXHAUSTED}）失败、不进业务方法；
 * 名额在结果完成时归还，不是方法返回时；下一层直接抛异常时也归还。排在服务身份校验之后：没通过校验的请求不占名额。
 *
 * <p>过滤器由 Dubbo 按 SPI 创建，用例从模块的扩展加载器取出同一个实例，接上上限为 1 的 {@link FleetResilience}。</p>
 */
class ProviderLimitFilterTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
            new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), 1, Map.of()), meters);

    private FrameworkModel framework;

    private ApplicationModel application;

    private ModuleModel module;

    @BeforeEach
    void newModel() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        module = application.getDefaultModule();
    }

    @AfterEach
    void destroyModel() {
        framework.destroy();
    }

    /** 方法返回了一个还没完成的结果（异步方法）：名额一直占着，满了的进程拒绝下一个请求；结果完成后归还。 */
    @Test
    void theSlotIsHeldUntilTheResultCompletes() {
        ProviderLimitFilter filter = wired();
        RpcInvocation invocation = RetryFixtures.invocation("read");
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        FakeProvider service = new FakeProvider(RetryFixtures.providerUrl(module, 31001))
                .thenReturn(ignored -> new AsyncRpcResult(pending, invocation));

        Result result = filter.invoke(service, invocation);

        assertThat(active()).isEqualTo(1);
        assertThatThrownBy(() -> filter.invoke(service, RetryFixtures.invocation("read"))).isInstanceOfSatisfying(
                StatusRpcException.class, failure -> assertThat(failure.getStatus().code).isEqualTo(TriRpcStatus.Code.RESOURCE_EXHAUSTED));
        assertThat(service.calls()).isEqualTo(1);
        assertThat(rejections()).isEqualTo(1);

        pending.complete(new AppResponse("done"));

        assertThat(result.getValue()).isEqualTo("done");
        assertThat(active()).isZero();
        assertThat(filter.invoke(service, RetryFixtures.invocation("read")).getValue()).isEqualTo("ok:read");
        assertThat(active()).isZero();
    }

    /** 下一层直接抛异常（{@link RpcException}、别的非受检异常、偷偷抛出的受检异常）、结果里带回异常，名额都归还。 */
    @Test
    void theSlotIsReturnedWhenTheCallThrows() {
        ProviderLimitFilter filter = wired();
        FakeProvider service = new FakeProvider(RetryFixtures.providerUrl(module, 31001))
                .thenThrow(new RpcException(RpcException.FORBIDDEN_EXCEPTION, "denied"))
                .thenReturn(ignored -> {
                    throw new IllegalStateException("not an RpcException");
                })
                .thenReturn(ignored -> {
                    throw ProviderLimitFilterTest.<RuntimeException>sneakyThrow(new IOException("checked"));
                })
                .thenReturn(invocation -> AsyncRpcResult.newDefaultAsyncResult(new IllegalArgumentException("biz"), invocation));

        assertThatThrownBy(() -> filter.invoke(service, RetryFixtures.invocation("read"))).isInstanceOf(RpcException.class);
        assertThat(active()).isZero();
        assertThatThrownBy(() -> filter.invoke(service, RetryFixtures.invocation("read"))).isInstanceOf(IllegalStateException.class);
        assertThat(active()).isZero();
        assertThatThrownBy(() -> filter.invoke(service, RetryFixtures.invocation("read"))).isInstanceOf(IOException.class);
        assertThat(active()).isZero();
        assertThat(filter.invoke(service, RetryFixtures.invocation("read")).getException()).isInstanceOf(IllegalArgumentException.class);
        assertThat(active()).isZero();
        assertThat(filter.invoke(service, RetryFixtures.invocation("read")).getValue()).isEqualTo("ok:read");
        assertThat(rejections()).isZero();
    }

    /**
     * 提供方过滤器链里依次是服务身份校验、并发上限、上下文传递、事务令牌：没通过身份校验的请求不占名额，拒绝发生在绑定租户、
     * 校验令牌之前，代价最小。
     */
    @Test
    void itSitsBetweenIdentityAndContext() {
        URL url = URL.valueOf("tri://localhost:50051/" + RetryFixtures.INTERFACE + "?interface=" + RetryFixtures.INTERFACE)
                .setScopeModel(module);

        List<Filter> provider = module.getExtensionLoader(Filter.class)
                .getActivateExtension(url, CommonConstants.SERVICE_FILTER_KEY, CommonConstants.PROVIDER);

        assertThat(provider).extracting(filter -> filter.getClass().getSimpleName()).containsSubsequence(
                ServiceIdentityFilter.class.getSimpleName(), ProviderLimitFilter.class.getSimpleName(),
                DubboContextPropagationFilter.class.getSimpleName(), TxnTokenProviderFilter.class.getSimpleName());
        assertThat(module.getExtensionLoader(Filter.class)
                .getActivateExtension(url, CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER))
                .noneMatch(ProviderLimitFilter.class::isInstance);
    }

    /** 没注入 {@link FleetResilience}（不在 Spring 里）时按 {@code off} 处理：不计数、不拒。 */
    @Test
    void withoutTheBeanNothingIsCounted() {
        ProviderLimitFilter filter = providerLimit();
        RpcInvocation invocation = RetryFixtures.invocation("read");
        FakeProvider service = new FakeProvider(RetryFixtures.providerUrl(module, 31001))
                .thenReturn(ignored -> new AsyncRpcResult(new CompletableFuture<>(), invocation));

        filter.invoke(service, invocation);

        assertThat(filter.invoke(service, RetryFixtures.invocation("read")).getValue()).isEqualTo("ok:read");
        assertThat(active()).isZero();
    }

    /** 运行时 Dubbo 按 setter 名从 Spring 取 bean {@code fleetResilience}。 */
    @Test
    void dubboInjectsTheResilienceFromSpringByName() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(FleetResilienceAutoConfiguration.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("fleet.resilience.mode=enforce")
                .run(context -> {
                    SpringExtensionInjector.get(application).init(context);
                    SpringExtensionInjector.get(module).init(context);
                    RpcInvocation invocation = RetryFixtures.invocation("read");
                    FakeProvider service = new FakeProvider(RetryFixtures.providerUrl(module, 31001))
                            .thenReturn(ignored -> new AsyncRpcResult(new CompletableFuture<>(), invocation));

                    providerLimit().invoke(service, invocation);

                    MeterRegistry fromSpring = context.getBean(MeterRegistry.class);
                    assertThat(fromSpring.get("fleet.resilience.requests.active").gauge().value()).isEqualTo(1);
                    context.getBean("fleetResilience", FleetResilience.class).apply(ResilienceSettings.DISABLED);
                });
    }

    private ProviderLimitFilter wired() {
        ProviderLimitFilter filter = providerLimit();
        filter.setFleetResilience(resilience);
        return filter;
    }

    /** 模块里 Dubbo 创建的那个实例，提供方链用的就是它。 */
    private ProviderLimitFilter providerLimit() {
        return (ProviderLimitFilter) module.getExtensionLoader(Filter.class).getExtension("kellenProviderLimit");
    }

    private double active() {
        return meters.get("fleet.resilience.requests.active").gauge().value();
    }

    private double rejections() {
        Counter counter = meters.find("fleet.resilience.rejections")
                .tags("target", "provider", "lane", "all", "reason", "provider_limit").counter();
        return counter == null ? 0 : counter.count();
    }

    /** 不声明就抛出受检异常（Kotlin、Lombok {@code @SneakyThrows} 等写法会这样），编译器只当它是 {@code E}。 */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable failure) throws E {
        throw (E) failure;
    }
}
