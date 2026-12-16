package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.LocalRejection;
import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenDeniedException;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.FleetUserContextAutoConfiguration;
import com.kellen.security.txn.TxnTokenUnavailableException;
import com.kellen.security.txn.UserContextModes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.config.spring.extension.SpringExtensionInjector;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

/**
 * 消费方的事务令牌过滤器（设计第三期“调用端过滤器”；计划取舍 12）：先删掉调用上残留的 {@code txn-token} 附件（不分大小写，调用与线程上的
 * 客户端附件都删）；off 直接调用；接口要求用户上下文时写入线程上绑定的会话的令牌，拿不到时 strict 不发请求、permissive 记“本该拒绝”后照常
 * 调用；不要求的接口不写附件，也不触发申请。
 */
class TxnTokenConsumerFilterTest {

    private static final String REQUIRED = RetryProbeService.class.getName();

    private static final String PLAIN = "com.kellen.test.PlainRpcService";

    private static final String UNLISTED = "com.kellen.test.UnlistedRpcService";

    private final TestPki pki = TestPki.create("github-dev");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final TxnTokenConsumerFilter filter = new TxnTokenConsumerFilter();

    private FrameworkModel framework;

    private ApplicationModel application;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        Metrics.globalRegistry.add(registry);
        install();
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
        DubboIdentityBridge.clear();
        SecurityStartupModes.resetForTests();
        RpcContext.removeClientAttachment();
        framework.destroy();
    }

    @Test
    void requiredInterfaceCarriesTheBoundToken() {
        filter.setUserContextModes(modes("strict"));
        TxnTokenSession session = session("txn-token-1");
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);
        Invocation invocation = invocation();

        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session)) {
            filter.invoke(invoker, invocation);
        }

        assertThat(invoker.calls()).isEqualTo(1);
        assertThat(LocalRejection.isMarked(invocation)).isFalse();
        assertThat(invoker.invocationTokens.getFirst()).containsExactly(entry("txn-token", "txn-token-1"));
        assertThat(invoker.clientTokens.getFirst()).isEmpty();
        assertThat(session.acquired()).isTrue();
        assertThat(decisions()).isZero();
    }

    @Test
    void notRequiredInterfaceGetsNothingAndAcquiresNothing() {
        filter.setUserContextModes(modes("strict"));
        TxnTokenSession session = session("txn-token-1");
        RecordingInvoker plain = new RecordingInvoker(PLAIN);
        RecordingInvoker unlisted = new RecordingInvoker(UNLISTED);

        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session)) {
            filter.invoke(plain, invocation());
            filter.invoke(unlisted, invocation());
        }

        assertThat(plain.calls()).isEqualTo(1);
        assertThat(unlisted.calls()).isEqualTo(1);
        assertThat(plain.invocationTokens.getFirst()).isEmpty();
        assertThat(unlisted.invocationTokens.getFirst()).isEmpty();
        assertThat(session.acquired()).isFalse();
        assertThat(decisions()).isZero();
    }

    /** 调用与线程上的客户端附件里残留的令牌（不分大小写：Triple 把附件键转成小写的 HTTP/2 头）一律不发出。 */
    @Test
    void aLeftoverAttachmentIsNeverForwarded() {
        filter.setUserContextModes(modes("permissive"));
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);

        Invocation bound = invocation();
        bound.setAttachment("txn-token", "leftover-1");
        bound.setAttachment("Txn-Token", "leftover-2");
        RpcContext.getClientAttachment().setAttachment("TXN-TOKEN", "leftover-3");
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session("txn-token-1"))) {
            filter.invoke(invoker, bound);
        }
        Invocation unbound = invocation();
        unbound.setAttachment("txn-token", "leftover-4");
        RpcContext.getClientAttachment().setAttachment("txn-token", "leftover-5");
        filter.invoke(invoker, unbound);

        assertThat(invoker.invocationTokens.get(0)).containsExactly(entry("txn-token", "txn-token-1"));
        assertThat(invoker.clientTokens.get(0)).isEmpty();
        assertThat(invoker.invocationTokens.get(1)).as("没绑定会话：残留的附件被删").isEmpty();
        assertThat(invoker.clientTokens.get(1)).isEmpty();
    }

    /** 本进程拒绝、没有发出：标上 {@link LocalRejection}，熔断不把它算成对方的失败。 */
    @Test
    void strictWithoutATokenSendsNothing() {
        filter.setUserContextModes(modes("strict"));
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);
        Invocation missing = invocation();
        Invocation unavailable = invocation();

        assertThatThrownBy(() -> filter.invoke(invoker, missing)).isInstanceOfSatisfying(RpcException.class, e -> {
            assertThat(e.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION);
            assertThat(e.getMessage()).contains("missing_token");
        });
        TxnTokenSession failing = TxnTokenSession.acquiring(request(), ignored -> {
            throw new TxnTokenUnavailableException("user 暂不可用");
        });
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(failing)) {
            assertThatThrownBy(() -> filter.invoke(invoker, unavailable)).isInstanceOfSatisfying(RpcException.class, e -> {
                assertThat(e.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION);
                assertThat(e.getMessage()).contains("acquisition_failed").doesNotContain("subject-access-token");
            });
        }

        assertThat(invoker.calls()).isZero();
        assertThat(LocalRejection.isMarked(missing)).isTrue();
        assertThat(LocalRejection.isMarked(unavailable)).isTrue();
        assertThat(decisions("rejected", "missing_token")).isEqualTo(1.0);
        assertThat(decisions("rejected", "acquisition_failed")).isEqualTo(1.0);
    }

    @Test
    void permissiveWithoutATokenCallsAndRecordsWouldReject() {
        filter.setUserContextModes(modes("permissive"));
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);
        Invocation passed = invocation();

        filter.invoke(invoker, passed);
        assertThat(LocalRejection.isMarked(passed)).isFalse();
        TxnTokenSession denied = TxnTokenSession.acquiring(request(), ignored -> {
            throw new TxnTokenDeniedException("invalid_request", "user_disabled");
        });
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(denied)) {
            filter.invoke(invoker, invocation());
        }

        assertThat(invoker.calls()).isEqualTo(2);
        assertThat(invoker.invocationTokens).allSatisfy(tokens -> assertThat(tokens).isEmpty());
        assertThat(decisions("would_reject", "missing_token")).isEqualTo(1.0);
        assertThat(decisions("would_reject", "acquisition_failed")).isEqualTo(1.0);
    }

    @Test
    void offAttachesNothing() {
        filter.setUserContextModes(modes("off"));
        TxnTokenSession session = session("txn-token-1");
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);
        Invocation withLeftover = invocation();
        withLeftover.setAttachment("txn-token", "leftover");

        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session)) {
            filter.invoke(invoker, withLeftover);
        }

        assertThat(invoker.calls()).isEqualTo(1);
        assertThat(invoker.invocationTokens.getFirst()).as("off 也先删残留").isEmpty();
        assertThat(session.acquired()).isFalse();
        assertThat(decisions()).isZero();
    }

    /** 不在 Spring 里（Dubbo 没注入模式）按 off：不写附件、不拦调用；要求用户上下文的提供方在 strict 时会拒绝。 */
    @Test
    void withoutInjectedModesTheFilterActsAsOff() {
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);

        filter.invoke(invoker, invocation());

        assertThat(invoker.calls()).isEqualTo(1);
        assertThat(invoker.invocationTokens.getFirst()).isEmpty();
        assertThat(decisions()).isZero();
    }

    /** 身份桥没装（RPC 启动模式 off）：没有策略可查，不写附件。 */
    @Test
    void withoutAnInstalledPolicyNothingIsAttached() {
        DubboIdentityBridge.clear();
        filter.setUserContextModes(modes("strict"));
        TxnTokenSession session = session("txn-token-1");
        RecordingInvoker invoker = new RecordingInvoker(REQUIRED);

        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session)) {
            filter.invoke(invoker, invocation());
        }

        assertThat(invoker.calls()).isEqualTo(1);
        assertThat(invoker.invocationTokens.getFirst()).isEmpty();
        assertThat(session.acquired()).isFalse();
    }

    /** 登记名 {@code kellenTxnTokenConsumer}，只在消费方默认启用。 */
    @Test
    void dubboActivatesTheFilterOnConsumersOnly() {
        ModuleModel module = application.newModule();
        URL url = URL.valueOf("tri://localhost:50051/" + REQUIRED + "?interface=" + REQUIRED).setScopeModel(module);
        ExtensionLoader<Filter> loader = module.getExtensionLoader(Filter.class);

        assertThat(loader.getActivateExtension(url, "reference.filter", CommonConstants.CONSUMER))
                .hasAtLeastOneElementOfType(TxnTokenConsumerFilter.class);
        assertThat(loader.getActivateExtension(url, "service.filter", CommonConstants.PROVIDER))
                .noneMatch(TxnTokenConsumerFilter.class::isInstance);
    }

    /**
     * 按 Dubbo 运行时的方式创建过滤器（同 {@code DubboContextPropagationFilterInjectionTest}）：Dubbo 按 setter 名到 Spring 取 bean
     * {@code userContextModes}，不按类型找；直接 new 再调 setter 的用例覆盖不到这条路径。
     */
    @Test
    void dubboInjectsTheModesFromSpringByName() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(FleetUserContextAutoConfiguration.class))
                .withPropertyValues("fleet.security.user-context.mode=strict", "fleet.security.rpc.mode=strict",
                        "fleet.security.http.mode=strict")
                .run(context -> {
                    ModuleModel module = application.newModule();
                    SpringExtensionInjector.get(application).init(context);
                    SpringExtensionInjector.get(module).init(context);
                    Filter injected = module.getExtensionLoader(Filter.class).getExtension("kellenTxnTokenConsumer");
                    RecordingInvoker invoker = new RecordingInvoker(REQUIRED);

                    assertThatThrownBy(() -> injected.invoke(invoker, invocation())).isInstanceOf(RpcException.class);
                    assertThat(invoker.calls()).isZero();
                });
    }

    private void install() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain("github-dev");
        Map<String, RpcSecurityProperties.ServiceRule> services = new LinkedHashMap<>();
        RpcSecurityProperties.ServiceRule required = TlsDubboHarness.rule("user", "ai");
        required.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        services.put(REQUIRED, required);
        services.put(PLAIN, TlsDubboHarness.rule("user", "ai"));
        properties.setServices(services);
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "ai"),
                new RpcAccessPolicy(() -> properties), RpcSecurityMode.STRICT));
    }

    private static UserContextModes modes(String userContext) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("modes", Map.of("fleet.security.user-context.mode",
                userContext, "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
        return new UserContextModes(environment);
    }

    private static TxnTokenRequest request() {
        return new TxnTokenRequest("subject-access-token", "t1", null, "https", null);
    }

    private static TxnTokenSession session(String token) {
        return TxnTokenSession.acquiring(request(), ignored -> token);
    }

    private double decisions(String result, String reason) {
        Counter counter = registry.find("fleet.user.context.decisions").tags("link", "rpc", "side", "consumer", "service", REQUIRED,
                "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double decisions() {
        return registry.find("fleet.user.context.decisions").counters().stream().mapToDouble(Counter::count).sum();
    }

    private static Invocation invocation() {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("read");
        invocation.setParameterTypes(new Class<?>[]{String.class});
        invocation.setArguments(new Object[]{"k"});
        return invocation;
    }

    /** 记下每次调用时调用与线程上客户端附件里的令牌（不分大小写）。 */
    private final class RecordingInvoker implements Invoker<Object> {

        private final URL url;

        private final List<Map<String, Object>> invocationTokens = new ArrayList<>();

        private final List<Map<String, Object>> clientTokens = new ArrayList<>();

        private RecordingInvoker(String serviceInterface) {
            this.url = URL.valueOf("tri://localhost:50051/" + serviceInterface + "?interface=" + serviceInterface)
                    .setScopeModel(application);
        }

        @Override
        public Class<Object> getInterface() {
            return Object.class;
        }

        @Override
        public Result invoke(Invocation invocation) {
            invocationTokens.add(tokens(invocation.getObjectAttachments()));
            clientTokens.add(tokens(RpcContext.getClientAttachment().getObjectAttachments()));
            return new AppResponse("ok");
        }

        int calls() {
            return invocationTokens.size();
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

        private static Map<String, Object> tokens(Map<String, Object> attachments) {
            Map<String, Object> tokens = new LinkedHashMap<>();
            attachments.forEach((key, value) -> {
                if ("txn-token".equalsIgnoreCase(key)) {
                    tokens.put(key, value);
                }
            });
            return tokens;
        }
    }
}
