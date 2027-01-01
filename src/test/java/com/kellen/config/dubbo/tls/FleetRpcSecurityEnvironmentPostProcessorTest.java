package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.FleetRpcSecurityPolicyAutoConfiguration;
import com.kellen.security.rpc.RpcSecurityPolicySource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.cloud.autoconfigure.ConfigurationPropertiesRebinderAutoConfiguration;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.cloud.autoconfigure.RefreshAutoConfiguration;
import org.springframework.cloud.context.config.ContextRefreshedWithApplicationEvent;
import org.springframework.cloud.context.refresh.ConfigDataContextRefresher;
import org.springframework.cloud.context.scope.refresh.RefreshScope;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 启动早期（Nacos 导入之后）：记下本 JVM 的启动模式；模式不是 off 时以最低优先级把 {@code dubbo.ssl.*} 指向身份文件，off 时什么都不写
 * （计划全局约束 6）。
 */
class FleetRpcSecurityEnvironmentPostProcessorTest {

    @TempDir
    Path root;

    @Test
    void offModeTouchesNothing() {
        StandardEnvironment environment = environment(Map.of("fleet.security.rpc.mode", "off"));
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getPropertySources().contains("fleetDubboSsl")).isFalse();
    }

    @Test
    void missingModeMeansOff() {
        StandardEnvironment environment = environment(Map.of());
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getPropertySources().contains("fleetDubboSsl")).isFalse();
    }

    @Test
    void nonOffModePointsDubboSslAtTheIdentityFiles() {
        StandardEnvironment environment = environment(identity("permissive"));
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("dubbo.ssl.server-key-cert-chain-path")).isEqualTo(root.resolve("github-dev/user/cert.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.server-private-key-path")).isEqualTo(root.resolve("github-dev/user/key.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.server-trust-cert-collection-path")).isEqualTo(root.resolve("github-dev/bundle.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-key-cert-chain-path")).isEqualTo(root.resolve("github-dev/user/cert.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-private-key-path")).isEqualTo(root.resolve("github-dev/user/key.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-trust-cert-collection-path")).isEqualTo(root.resolve("github-dev/bundle.pem").toString());
        List<PropertySource<?>> sources = environment.getPropertySources().stream().toList();
        assertThat(sources.get(sources.size() - 1).getName()).isEqualTo("fleetDubboSsl");
    }

    /** 生产用的那个构造器也不动整个进程的 Netty 缺省：别的 Netty 客户端（对象存储、WebClient）照常核对主机名。 */
    @Test
    void nonOffModeLeavesTheJvmWideNettyDefaultAlone() {
        JvmStartupModes.reset();
        StandardEnvironment environment = environment(identity("strict"));
        try {
            new FleetRpcSecurityEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

            assertThat(System.getProperty("io.netty.handler.ssl.defaultEndpointVerificationAlgorithm")).isNull();
            assertThat(environment.getPropertySources().contains("fleetDubboSsl")).isTrue();
        } finally {
            JvmStartupModes.reset();
        }
    }

    /** 信任包挂在私有目录之外时（Kubernetes 里的 fleet.security.identity.bundle.file），Dubbo 的信任集合指向它，证书与私钥仍在私有目录。 */
    @Test
    void dubboSslTrustsTheExternalBundleFileWhenConfigured() {
        Map<String, Object> properties = identity("permissive");
        properties.put("fleet.security.identity.bundle.file", "/etc/fleet/trust/bundle.pem");
        StandardEnvironment environment = environment(properties);
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("dubbo.ssl.server-trust-cert-collection-path")).isEqualTo("/etc/fleet/trust/bundle.pem");
        assertThat(environment.getProperty("dubbo.ssl.client-trust-cert-collection-path")).isEqualTo("/etc/fleet/trust/bundle.pem");
        assertThat(environment.getProperty("dubbo.ssl.server-key-cert-chain-path")).isEqualTo(root.resolve("github-dev/user/cert.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-private-key-path")).isEqualTo(root.resolve("github-dev/user/key.pem").toString());
    }

    @Test
    void explicitDubboSslSettingsWinOverTheGeneratedOnes() {
        Map<String, Object> properties = identity("strict");
        properties.put("dubbo.ssl.server-key-cert-chain-path", "/explicit/cert.pem");
        StandardEnvironment environment = environment(properties);
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("dubbo.ssl.server-key-cert-chain-path")).isEqualTo("/explicit/cert.pem");
    }

    @Test
    void nonOffWithoutIdentityDirectoryFailsWithTheMissingKey() {
        Map<String, Object> properties = identity("strict");
        properties.remove("fleet.security.identity.directory");
        StandardEnvironment environment = environment(properties);

        assertThatThrownBy(() -> processor().postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fleet.security.identity.directory");
    }

    @Test
    void runsAfterConfigDataAndIsRegistered() throws Exception {
        assertThat(new FleetRpcSecurityEnvironmentPostProcessor().getOrder()).isGreaterThan(ConfigDataEnvironmentPostProcessor.ORDER);
        boolean registered = false;
        var resources = getClass().getClassLoader().getResources(SpringFactoriesLoader.FACTORIES_RESOURCE_LOCATION);
        while (resources.hasMoreElements()) {
            Properties factories = new Properties();
            try (var in = resources.nextElement().openStream()) {
                factories.load(in);
            }
            registered |= java.util.Arrays.asList(factories.getProperty(EnvironmentPostProcessor.class.getName(), "").split(","))
                    .stream().map(String::trim).anyMatch(FleetRpcSecurityEnvironmentPostProcessor.class.getName()::equals);
        }
        assertThat(registered).isTrue();
    }

    /** Spring Cloud 每次刷新配置都会重跑环境后处理器：启动时 off，刷新时模式改成 permissive，也不并入 dubbo.ssl。 */
    @Test
    void refreshNeverTurnsOnSecurityInAJvmThatStartedOff() {
        FleetRpcSecurityEnvironmentPostProcessor.JvmState jvm = new FleetRpcSecurityEnvironmentPostProcessor.JvmState();
        new FleetRpcSecurityEnvironmentPostProcessor(jvm)
                .postProcessEnvironment(environment(Map.of("fleet.security.rpc.mode", "off")), new SpringApplication());
        StandardEnvironment refreshed = environment(identity("permissive"));

        new FleetRpcSecurityEnvironmentPostProcessor(jvm).postProcessEnvironment(refreshed, new SpringApplication());

        assertThat(refreshed.getPropertySources().contains("fleetDubboSsl")).isFalse();
    }

    /** 启动时不是 off：刷新时模式改成 off，dubbo.ssl 照旧并入（与启动时一致）。 */
    @Test
    void refreshInAJvmThatStartedOnKeepsDubboSsl() {
        FleetRpcSecurityEnvironmentPostProcessor.JvmState jvm = new FleetRpcSecurityEnvironmentPostProcessor.JvmState();
        new FleetRpcSecurityEnvironmentPostProcessor(jvm)
                .postProcessEnvironment(environment(identity("permissive")), new SpringApplication());
        StandardEnvironment refreshed = environment(identity("off"));

        new FleetRpcSecurityEnvironmentPostProcessor(jvm).postProcessEnvironment(refreshed, new SpringApplication());

        assertThat(refreshed.getPropertySources().contains("fleetDubboSsl")).isTrue();
    }

    /** 锁定启动模式时同时记进身份核心共用的启动模式（第二期计划任务 1）：身份来源按 RPC 或 HTTP 任一链路不是 off 建立。 */
    @Test
    void lockingTheStartupModeAlsoRecordsItForTheSharedIdentityCore() {
        List<RpcSecurityMode> recorded = new ArrayList<>();
        FleetRpcSecurityEnvironmentPostProcessor.JvmState jvm = new FleetRpcSecurityEnvironmentPostProcessor.JvmState(recorded::add);

        new FleetRpcSecurityEnvironmentPostProcessor(jvm)
                .postProcessEnvironment(environment(identity("permissive")), new SpringApplication());
        new FleetRpcSecurityEnvironmentPostProcessor(jvm)
                .postProcessEnvironment(environment(identity("strict")), new SpringApplication());

        assertThat(recorded).as("刷新时仍报锁定的启动模式，不报刷新后的配置").containsOnly(RpcSecurityMode.PERMISSIVE);
    }

    /** 经 Spring Cloud 真正的刷新（ConfigDataContextRefresher 会实例化并重跑全部环境后处理器）：启动时 off 的 JVM 保持不变。 */
    @Test
    void contextRefreshReRunsThePostProcessorButAJvmStartedOffStaysOff() {
        FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        SecurityStartupModes.resetForTests();
        SpringApplication application = new SpringApplication(EmptyConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(Map.of("spring.application.name", "user", "fleet.security.rpc.mode", "off",
                "fleet.security.trust-domain", "github-dev", "fleet.security.identity.directory", root.toString()));
        try (ConfigurableApplicationContext context = application.run()) {
            System.setProperty("fleet.security.rpc.mode", "permissive");
            ConfigDataContextRefresher refresher = new ConfigDataContextRefresher(context, new RefreshScope(),
                    new RefreshAutoConfiguration.RefreshProperties());
            // 生产里由 Spring Cloud 在上下文刷新后发这个事件，刷新器借它拿到 SpringApplication。
            refresher.onApplicationEvent(new ContextRefreshedWithApplicationEvent(application, new String[0], context));
            refresher.refreshEnvironment();

            assertThat(context.getEnvironment().getPropertySources().contains("fleetDubboSsl")).isFalse();
            assertThat(SecurityStartupModes.of("rpc")).as("生产的环境后处理器记进共用的启动模式").contains(SecurityMode.OFF);
        } finally {
            SecurityStartupModes.resetForTests();
            System.clearProperty("fleet.security.rpc.mode");
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
    }

    /**
     * 补审：经真实刷新（刷新器会重跑全部环境后处理器）推送写错的模式时，本处不能抛错中断整次刷新：无关的键照常生效，
     * 策略快照拒收并计数，继续用上一份。
     */
    @Test
    void badModePushThroughTheRealRefresherIsRejectedAndOtherKeysStillRefresh() {
        FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(registry);
        SpringApplication application = policyApplication("off");
        try (ConfigurableApplicationContext context = application.run()) {
            push("stirct", "github-dev", "2");

            Set<String> changed = refresh(application, context);

            assertThat(changed).contains(UNRELATED);
            assertThat(context.getEnvironment().getProperty(UNRELATED)).isEqualTo("2");
            assertThat(context.getBean(RpcSecurityPolicySource.class).get().getMode()).isEqualTo(RpcSecurityMode.OFF);
            assertThat(rejectedPolicyUpdates(registry)).isEqualTo(1);
        } finally {
            Metrics.globalRegistry.remove(registry);
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
    }

    /** 补审：启动模式不是 off 的 JVM，推送把信任域写空时本处也不能抛错中断刷新；策略快照拒收，信任域保持原值。 */
    @Test
    void blankTrustDomainPushInAJvmStartedStrictIsRejectedWithoutBreakingTheRefresh() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(RpcSecurityMode.STRICT);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(registry);
        SpringApplication application = policyApplication("strict");
        try (ConfigurableApplicationContext context = application.run()) {
            push("strict", "", "2");

            Set<String> changed = refresh(application, context);

            assertThat(changed).contains(UNRELATED);
            assertThat(context.getEnvironment().getProperty(UNRELATED)).isEqualTo("2");
            assertThat(context.getBean(RpcSecurityPolicySource.class).get().getTrustDomain()).isEqualTo("github-dev");
            assertThat(rejectedPolicyUpdates(registry)).isEqualTo(1);
            assertThat(context.getEnvironment().getPropertySources().contains("fleetDubboSsl")).isTrue();
        } finally {
            Metrics.globalRegistry.remove(registry);
            FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        }
    }

    private static final String UNRELATED = "fleet.test.unrelated";

    private SpringApplication policyApplication(String mode) {
        push(mode, "github-dev", "1");
        SpringApplication application = new SpringApplication(PolicyConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(Map.of("spring.application.name", "user",
                "fleet.security.identity.directory", root.toString(),
                "spring.config.import", "optional:file:" + pushed()));
        return application;
    }

    /** 等同一次 Nacos 推送：改写导入的配置文件，刷新时由配置导入重新加载。 */
    private void push(String mode, String trustDomain, String unrelated) {
        try {
            Files.writeString(pushed(), "fleet.security.rpc.mode=" + mode + "\n"
                    + "fleet.security.trust-domain=" + trustDomain + "\n"
                    + UNRELATED + "=" + unrelated + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path pushed() {
        return root.resolve("pushed.properties");
    }

    /** 生产里 Nacos 推送后由 Spring Cloud 调的整次刷新（上下文里的刷新器）：重跑环境、发变更事件、刷新 refresh 作用域。 */
    private static Set<String> refresh(SpringApplication application, ConfigurableApplicationContext context) {
        ConfigDataContextRefresher refresher = context.getBean(ConfigDataContextRefresher.class);
        refresher.onApplicationEvent(new ContextRefreshedWithApplicationEvent(application, new String[0], context));
        return refresher.refresh();
    }

    private static double rejectedPolicyUpdates(SimpleMeterRegistry registry) {
        Counter counter = registry.find("fleet.rpc.identity.policy.updates").tag("result", "rejected").counter();
        return counter == null ? 0 : counter.count();
    }

    /** 策略的自动配置与 Spring Cloud 的刷新、配置重绑，等同服务里的装配。 */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({FleetRpcSecurityPolicyAutoConfiguration.class, RefreshAutoConfiguration.class,
            ConfigurationPropertiesRebinderAutoConfiguration.class})
    static class PolicyConfiguration {
    }

    @Configuration(proxyBeanMethods = false)
    static class EmptyConfiguration {
    }

    private FleetRpcSecurityEnvironmentPostProcessor processor() {
        return new FleetRpcSecurityEnvironmentPostProcessor(new FleetRpcSecurityEnvironmentPostProcessor.JvmState());
    }

    private Map<String, Object> identity(String mode) {
        Map<String, Object> properties = new HashMap<>();
        properties.put("fleet.security.rpc.mode", mode);
        properties.put("fleet.security.trust-domain", "github-dev");
        properties.put("fleet.security.identity.directory", root.toString());
        properties.put("spring.application.name", "user");
        return properties;
    }

    private static StandardEnvironment environment(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return environment;
    }
}
