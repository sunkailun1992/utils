package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.tls.patch.NettyEndpointVerificationPatch;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.IdentityFileStore;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.rpc.RpcSecurityMode;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 启动早期（Nacos 等配置导入之后）：服务间调用的安全模式不是 {@code off} 时，先打过渡补丁 1 并自检，再以最低优先级把
 * {@code dubbo.ssl.*} 指向身份文件，让以后去掉我们的证书提供器时 Dubbo 内置实现能直接接管。{@code off} 时什么都不做：
 * 若配了 {@code dubbo.ssl.*}，Dubbo 内置实现会接管并打开 TLS。
 */
public class FleetRpcSecurityEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /**
     * 生成的属性源名。
     */
    public static final String PROPERTY_SOURCE = "fleetDubboSsl";

    /**
     * 本 JVM 第一次运行时记下的状态。Spring Cloud 每次刷新配置都会实例化并重跑全部环境后处理器，那时读到的是刷新后的配置；
     * 补丁 1 改的是整个 JVM 的系统属性，只能按启动模式做一次（设计：启动时 off 就一直是 off）。锁定的模式同时记进身份核心共用的
     * {@link SecurityStartupModes}（链路 {@code rpc}），身份来源按 RPC 或 HTTP 任一链路不是 off 建立。
     */
    private static final JvmState JVM = new JvmState(
            mode -> SecurityStartupModes.record("rpc", SecurityMode.valueOf(mode.name())));

    private final Properties system;

    private final Supplier<String> probe;

    private final JvmState jvm;

    /**
     * 生产用：作用于本 JVM 的系统属性，状态记在本 JVM 一份。
     */
    public FleetRpcSecurityEnvironmentPostProcessor() {
        this(System.getProperties(), NettyEndpointVerificationPatch::probeNetty, JVM);
    }

    FleetRpcSecurityEnvironmentPostProcessor(Properties system, Supplier<String> probe) {
        this(system, probe, new JvmState());
    }

    FleetRpcSecurityEnvironmentPostProcessor(Properties system, Supplier<String> probe, JvmState jvm) {
        this.system = system;
        this.probe = probe;
        this.jvm = jvm;
    }

    /**
     * 本 JVM 的启动模式（第一次运行时记下）；还没运行过为空（不经 Spring Boot 启动的进程，例如单元测试）。
     *
     * @return 启动模式
     */
    public static Optional<RpcSecurityMode> jvmStartupMode() {
        return Optional.ofNullable(JVM.mode.get());
    }

    /** 测试用：记下本 JVM 的启动模式。 */
    static void recordJvmStartupModeForTests(RpcSecurityMode mode) {
        JVM.mode.set(mode);
        JVM.dubboSsl.set(null);
    }

    /** 测试用：清掉记下的启动模式与生成的属性。 */
    static void resetJvmStartupModeForTests() {
        JVM.mode.set(null);
        JVM.dubboSsl.set(null);
    }

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 10;
    }

    /**
     * 第一次运行时按当时的配置定下启动模式与 {@code dubbo.ssl.*}，以后（配置刷新时）只复用记下的结果、不再读环境：身份目录与
     * 信任域改了要重启才生效，刷新时读环境只会让一次写错的推送在这里抛错，中断整次刷新（其余配置也不生效，策略快照的拒收与
     * 计数也走不到）。
     */
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        RpcSecurityMode mode = jvm.mode.get();
        boolean first = false;
        if (mode == null) {
            RpcSecurityMode configured = startupMode(environment);
            RpcSecurityMode recorded = jvm.mode.compareAndExchange(null, configured);
            first = recorded == null;
            mode = first ? configured : recorded;
        }
        jvm.onLocked.accept(mode);
        if (mode == RpcSecurityMode.OFF) {
            return;
        }
        if (first) {
            NettyEndpointVerificationPatch.apply(system);
            NettyEndpointVerificationPatch.selfCheck(probe);
        }
        Map<String, Object> ssl = jvm.dubboSsl.get();
        if (ssl == null) {
            jvm.dubboSsl.compareAndSet(null, dubboSsl(environment));
            ssl = jvm.dubboSsl.get();
        }
        environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE, ssl));
    }

    private static Map<String, Object> dubboSsl(ConfigurableEnvironment environment) {
        // 信任包可以挂在私有目录之外（Kubernetes 里的 fleet.security.identity.bundle.file），与身份来源读的是同一个文件
        String bundleFile = environment.getProperty("fleet.security.identity.bundle.file");
        IdentityFileStore store = new IdentityFileStore(Path.of(required(environment, "fleet.security.identity.directory")),
                required(environment, FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN),
                required(environment, "spring.application.name"),
                bundleFile == null || bundleFile.isBlank() ? null : Path.of(bundleFile));
        Map<String, Object> ssl = new LinkedHashMap<>();
        ssl.put("dubbo.ssl.server-key-cert-chain-path", store.certificateFile().toString());
        ssl.put("dubbo.ssl.server-private-key-path", store.privateKeyFile().toString());
        ssl.put("dubbo.ssl.server-trust-cert-collection-path", store.bundleFile().toString());
        ssl.put("dubbo.ssl.client-key-cert-chain-path", store.certificateFile().toString());
        ssl.put("dubbo.ssl.client-private-key-path", store.privateKeyFile().toString());
        ssl.put("dubbo.ssl.client-trust-cert-collection-path", store.bundleFile().toString());
        return Collections.unmodifiableMap(ssl);
    }

    /**
     * 本 JVM 第一次运行时记下的启动模式与生成的 {@code dubbo.ssl.*}。
     */
    static final class JvmState {

        final AtomicReference<RpcSecurityMode> mode = new AtomicReference<>();

        final AtomicReference<Map<String, Object>> dubboSsl = new AtomicReference<>();

        /** 每次运行都报一次锁定的启动模式（接收方先记先得）；测试用的状态不报给全 JVM 共用的登记。 */
        final Consumer<RpcSecurityMode> onLocked;

        JvmState() {
            this(mode -> {
            });
        }

        JvmState(Consumer<RpcSecurityMode> onLocked) {
            this.onLocked = onLocked;
        }
    }

    /**
     * 本 JVM 的启动模式：已记下就用记下的，还没运行过（不经 Spring Boot 启动的进程）才按这个环境的配置。自动配置条件、身份桥与
     * 补丁 1 都用这一个口径，同一 JVM 里后来的上下文换了模式也不会各说各的（例如装上严格模式的身份桥，主机名校验却没关）。
     *
     * @param environment 环境
     * @return 启动模式
     */
    public static RpcSecurityMode effectiveStartupMode(Environment environment) {
        return jvmStartupMode().orElseGet(() -> startupMode(environment));
    }

    /**
     * 按这个环境的配置算启动模式：{@code fleet.security.rpc.mode}，没配就是 off。
     *
     * @param environment 环境
     * @return 启动模式
     */
    public static RpcSecurityMode startupMode(Environment environment) {
        return Binder.get(environment).bind("fleet.security.rpc.mode", RpcSecurityMode.class).orElse(RpcSecurityMode.OFF);
    }

    private static String required(ConfigurableEnvironment environment, String key) {
        String value = environment.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("服务间调用的安全模式不是 off，但 " + key + " 未配置");
        }
        return value;
    }
}
