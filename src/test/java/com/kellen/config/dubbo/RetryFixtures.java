package com.kellen.config.dubbo;

import com.kellen.resilience.FleetResilience;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.traffic.CanaryPolicy;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.directory.AbstractDirectory;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;
import org.apache.dubbo.rpc.cluster.filter.DefaultFilterChainBuilder;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.support.FailoverCluster;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.rpc.model.ScopeModel;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 调用端重试过滤器的进程内测试辅助：测试服务接口、URL 与假提供方。
 */
final class RetryFixtures {

    static final String INTERFACE = Service.class.getName();

    /** 提供测试服务的服务名（策略表里的 {@code provider}）。 */
    static final String PROVIDER = "user";

    private RetryFixtures() {
    }

    /**
     * 调用端 URL。
     *
     * @param scopeModel 绑定的模型（每个测试新建，不用默认模型）
     * @param keyValues  额外参数，键值交替
     * @return 调用端 URL
     */
    static URL consumerUrl(ScopeModel scopeModel, String... keyValues) {
        Map<String, String> parameters = parameters(keyValues);
        parameters.put("side", "consumer");
        // 用例可以传自己的 application，让各自的重试预算互不影响。
        parameters.putIfAbsent("application", "retry-test-consumer");
        return new URL("consumer", "consumer.test", 0, INTERFACE, parameters).setScopeModel(scopeModel);
    }

    /**
     * 提供方 URL。
     *
     * @param scopeModel 绑定的模型
     * @param port       区分提供方用的端口
     * @param keyValues  额外参数，键值交替
     * @return 提供方 URL
     */
    static URL providerUrl(ScopeModel scopeModel, int port, String... keyValues) {
        Map<String, String> parameters = parameters(keyValues);
        parameters.put("side", "consumer");
        parameters.put("application", "retry-test-provider");
        return new URL("tri", "provider.test", port, INTERFACE, parameters).setScopeModel(scopeModel);
    }

    /**
     * 对测试服务某个方法的一次同步调用。
     *
     * @param method 方法名
     * @return 调用对象
     */
    static RpcInvocation invocation(String method) {
        return new RpcInvocation(null, method, INTERFACE, INTERFACE, new Class<?>[] {String.class}, new Object[] {"key"});
    }

    /**
     * 用 {@code StaticDirectory} 与 Dubbo 的失败转移集群把提供方组成一个调用端，带上调用端的协议层与集群层过滤器链。
     *
     * @param application 绑定的应用（每个测试新建）
     * @param consumer    调用端 URL
     * @param providers   提供方
     * @return 集群调用端
     */
    @SafeVarargs
    static Invoker<Service> cluster(ApplicationModel application, URL consumer, Invoker<Service>... providers) {
        ModuleModel module = application.getDefaultModule();
        StaticDirectory<Service> directory = new StaticDirectory<>(consumer.setScopeModel(module), consumerChains(providers));
        directory.buildRouterChain();
        return join(directory);
    }

    /**
     * 给每个提供方包上调用端协议层过滤器链（含 {@link UnprocessedRequestFilter}），用例自己搭目录时用。
     *
     * @param providers 提供方
     * @return 每个提供方一条链
     */
    @SafeVarargs
    static List<Invoker<Service>> consumerChains(Invoker<Service>... providers) {
        DefaultFilterChainBuilder builder = new DefaultFilterChainBuilder();
        List<Invoker<Service>> chains = new ArrayList<>();
        for (Invoker<Service> provider : providers) {
            chains.add(builder.buildInvokerChain(provider, CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER));
        }
        return chains;
    }

    /**
     * @param directory 目录
     * @return 以失败转移集群包住目录、带集群层过滤器链的调用端
     */
    static Invoker<Service> join(AbstractDirectory<Service> directory) {
        return new FailoverCluster().join(directory, true);
    }

    /**
     * 把熔断、重试、并发上限三个集群过滤器接上给定的 {@link FleetResilience}，代替运行时 Dubbo 从 Spring 按名字注入。
     * 过滤器是模块级扩展，取到的就是这个模块里调用链用的同一批实例。
     *
     * @param module     调用端所在的模块
     * @param resilience 熔断与并发计数
     */
    static void useResilience(ModuleModel module, FleetResilience resilience) {
        clusterFilter(module, "kellenCircuitBreaker", CircuitBreakerClusterFilter.class).setFleetResilience(resilience);
        clusterFilter(module, "kellenConsumerRetry", ConsumerRetryClusterFilter.class).setFleetResilience(resilience);
        clusterFilter(module, "kellenCallerLimit", CallerLimitClusterFilter.class).setFleetResilience(resilience);
    }

    /**
     * 把灰度选路过滤器接上规则和策略表（测试服务由 {@value #PROVIDER} 提供），代替运行时 Dubbo 从 Spring 按名字注入。
     *
     * @param module       调用端所在的模块
     * @param canaryPolicy 灰度规则
     */
    static void useCanary(ModuleModel module, CanaryPolicy canaryPolicy) {
        RpcSecurityProperties.ServiceRule rule = new RpcSecurityProperties.ServiceRule();
        rule.setProvider(PROVIDER);
        useCanary(module, canaryPolicy, Map.of(INTERFACE, rule));
    }

    /**
     * 把灰度选路过滤器接上规则和给定的策略表。
     *
     * @param module       调用端所在的模块
     * @param canaryPolicy 灰度规则
     * @param services     策略表里的接口
     */
    static void useCanary(ModuleModel module, CanaryPolicy canaryPolicy,
                          Map<String, RpcSecurityProperties.ServiceRule> services) {
        RpcSecurityProperties rpc = new RpcSecurityProperties();
        rpc.setServices(services);
        DubboCanaryClusterFilter filter = clusterFilter(module, "kellenCanaryRouting", DubboCanaryClusterFilter.class);
        filter.setCanaryPolicy(canaryPolicy);
        filter.setRpcAccessPolicy(new RpcAccessPolicy(() -> rpc));
    }

    /**
     * @param module 模块
     * @param name   SPI 名
     * @param type   过滤器类型
     * @param <T>    过滤器类型
     * @return 模块里这个名字的集群过滤器实例
     */
    static <T extends ClusterFilter> T clusterFilter(ModuleModel module, String name, Class<T> type) {
        return type.cast(module.getExtensionLoader(ClusterFilter.class).getExtension(name));
    }

    /**
     * @return 与 {@code AbstractInvoker#waitForResultIfSync} 包法相同的“请求发出后 Triple 不可用”失败
     */
    static RpcException unavailableAfterSend() {
        return new RpcException(RpcException.UNKNOWN_EXCEPTION, "wrapped",
                new ExecutionException(TriRpcStatus.UNAVAILABLE.asException()));
    }

    /**
     * @param startNanos 起点（{@link System#nanoTime()}）
     * @return 至今经过的毫秒数
     */
    static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static Map<String, String> parameters(String... keyValues) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put("interface", INTERFACE);
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            parameters.put(keyValues[index], keyValues[index + 1]);
        }
        return parameters;
    }

    /**
     * 一个提供方都没有的目录（{@code StaticDirectory} 不接受空列表）。
     */
    static final class EmptyDirectory extends AbstractDirectory<Service> {

        EmptyDirectory(URL consumer) {
            super(consumer);
        }

        @Override
        protected List<Invoker<Service>> doList(
                SingleRouterChain<Service> routerChain, BitList<Invoker<Service>> invokers, Invocation invocation) {
            return List.of();
        }

        @Override
        public List<Invoker<Service>> getAllInvokers() {
            return List.of();
        }

        @Override
        public Class<Service> getInterface() {
            return Service.class;
        }

        @Override
        public boolean isAvailable() {
            return false;
        }
    }

    /**
     * 复查与失败赛跑的目录：开始时提供方正被移出可用列表、等待复查；第一次列提供方时复查恰好完成（提供方放回），这次却已经
     * 拿到空列表，之后再列就有提供方。等同目录复查任务恰在“没有可用提供方”抛出与重试判类之间放回提供方。
     */
    static final class RecheckRaceDirectory extends AbstractDirectory<Service> {

        private final Invoker<Service> provider;

        private final AtomicBoolean awaitingRecheck = new AtomicBoolean(true);

        RecheckRaceDirectory(URL consumer, Invoker<Service> provider) {
            super(consumer);
            this.provider = provider;
        }

        @Override
        protected List<Invoker<Service>> doList(
                SingleRouterChain<Service> routerChain, BitList<Invoker<Service>> invokers, Invocation invocation) {
            return awaitingRecheck.getAndSet(false) ? List.of() : List.of(provider);
        }

        @Override
        public List<Invoker<Service>> getInvokersToReconnect() {
            return awaitingRecheck.get() ? List.of(provider) : List.of();
        }

        @Override
        public List<Invoker<Service>> getAllInvokers() {
            return List.of(provider);
        }

        @Override
        public Class<Service> getInterface() {
            return Service.class;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    /**
     * 测试服务接口。
     */
    interface Service {

        String read(String key);

        String write(String key);
    }

    /**
     * 假提供方：可设某时刻前不可用，按次序给出每次调用的结果（用完后返回成功），记下调用次数与每次看到的超时倒计时。
     */
    static final class FakeProvider implements Invoker<Service> {

        private final URL url;

        private final Deque<Function<Invocation, Result>> script = new ArrayDeque<>();

        private final AtomicInteger calls = new AtomicInteger();

        private final List<Long> countdownsSeen = Collections.synchronizedList(new ArrayList<>());

        private final List<Long> deadlinesSeen = Collections.synchronizedList(new ArrayList<>());

        private volatile boolean delayed;

        private volatile long availableAtNanos;

        FakeProvider(URL url) {
            this.url = url;
        }

        /**
         * @param unavailableFor 从现在起不可用多久
         * @return 本对象
         */
        FakeProvider availableAfter(Duration unavailableFor) {
            availableAtNanos = System.nanoTime() + unavailableFor.toNanos();
            delayed = true;
            return this;
        }

        /**
         * @param failures 接下来几次调用依次抛出的异常
         * @return 本对象
         */
        FakeProvider thenThrow(RpcException... failures) {
            for (RpcException failure : failures) {
                script.addLast(invocation -> {
                    throw failure;
                });
            }
            return this;
        }

        /**
         * @param result 下一次调用的结果
         * @return 本对象
         */
        FakeProvider thenReturn(Function<Invocation, Result> result) {
            script.addLast(result);
            return this;
        }

        /**
         * @return 被调用的次数
         */
        int calls() {
            return calls.get();
        }

        /**
         * @return 每次被调用时客户端附件里超时倒计时的剩余毫秒数，没有倒计时记 {@code null}
         */
        List<Long> countdownsSeen() {
            // List.copyOf 不收 null。
            return new ArrayList<>(countdownsSeen);
        }

        /**
         * @return 每次被调用时客户端附件里超时倒计时的总时长（毫秒，{@link TimeoutCountDown#getTimeoutInMilli}），与调用发生的早晚
         *         无关；没有倒计时记 {@code null}
         */
        List<Long> deadlinesSeen() {
            return new ArrayList<>(deadlinesSeen);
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
        public boolean isAvailable() {
            // nanoTime 只能比较差值，不能直接比大小。
            return !delayed || System.nanoTime() - availableAtNanos >= 0;
        }

        @Override
        public Result invoke(Invocation invocation) {
            calls.incrementAndGet();
            Object countdown = RpcContext.getClientAttachment().getObjectAttachment(CommonConstants.TIME_COUNTDOWN_KEY);
            countdownsSeen.add(countdown instanceof TimeoutCountDown remaining
                    ? remaining.timeRemaining(TimeUnit.MILLISECONDS) : null);
            deadlinesSeen.add(countdown instanceof TimeoutCountDown total ? total.getTimeoutInMilli() : null);
            Function<Invocation, Result> next;
            synchronized (script) {
                next = script.pollFirst();
            }
            if (next != null) {
                return next.apply(invocation);
            }
            return AsyncRpcResult.newDefaultAsyncResult("ok:" + invocation.getMethodName(), invocation);
        }

        @Override
        public void destroy() {
        }
    }
}
