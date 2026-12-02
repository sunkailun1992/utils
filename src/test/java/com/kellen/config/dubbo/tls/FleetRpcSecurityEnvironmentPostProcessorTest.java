package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.tls.patch.NettyEndpointVerificationPatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 启动早期（Nacos 导入之后）：模式不是 off 时关掉 Netty 的默认主机名校验（补丁 1）并自检，再以最低优先级把
 * {@code dubbo.ssl.*} 指向身份文件；off 时什么都不做（计划全局约束 6）。系统属性用注入的 Properties，不改本 JVM。
 */
class FleetRpcSecurityEnvironmentPostProcessorTest {

    private static final String KEY = "io.netty.handler.ssl.defaultEndpointVerificationAlgorithm";

    @TempDir
    Path root;

    private final Properties system = new Properties();

    @Test
    void offModeTouchesNothing() {
        StandardEnvironment environment = environment(Map.of("fleet.security.rpc.mode", "off"));
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getPropertySources().contains("fleetDubboSsl")).isFalse();
        assertThat(system).doesNotContainKey(KEY);
    }

    @Test
    void missingModeMeansOff() {
        StandardEnvironment environment = environment(Map.of());
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getPropertySources().contains("fleetDubboSsl")).isFalse();
        assertThat(system).doesNotContainKey(KEY);
    }

    @Test
    void nonOffModeAppliesThePatchAndPointsDubboSslAtTheIdentityFiles() {
        StandardEnvironment environment = environment(identity("permissive"));
        processor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(system).containsEntry(KEY, "NONE");
        assertThat(environment.getProperty("dubbo.ssl.server-key-cert-chain-path")).isEqualTo(root.resolve("github-dev/user/cert.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.server-private-key-path")).isEqualTo(root.resolve("github-dev/user/key.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.server-trust-cert-collection-path")).isEqualTo(root.resolve("github-dev/bundle.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-key-cert-chain-path")).isEqualTo(root.resolve("github-dev/user/cert.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-private-key-path")).isEqualTo(root.resolve("github-dev/user/key.pem").toString());
        assertThat(environment.getProperty("dubbo.ssl.client-trust-cert-collection-path")).isEqualTo(root.resolve("github-dev/bundle.pem").toString());
        List<PropertySource<?>> sources = environment.getPropertySources().stream().toList();
        assertThat(sources.get(sources.size() - 1).getName()).isEqualTo("fleetDubboSsl");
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
    void conflictingNettyPropertyFailsStartup() {
        system.setProperty(KEY, "HTTPS");
        StandardEnvironment environment = environment(identity("strict"));

        assertThatThrownBy(() -> processor().postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(KEY);
    }

    @Test
    void selfCheckFailsWhenNettyWasLoadedFirst() {
        assertThatThrownBy(() -> NettyEndpointVerificationPatch.selfCheck(() -> "HTTPS"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Netty");
        StandardEnvironment environment = environment(identity("strict"));
        assertThatThrownBy(() -> new FleetRpcSecurityEnvironmentPostProcessor(system, () -> "HTTPS")
                .postProcessEnvironment(environment, new SpringApplication())).isInstanceOf(IllegalStateException.class);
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

    private FleetRpcSecurityEnvironmentPostProcessor processor() {
        return new FleetRpcSecurityEnvironmentPostProcessor(system, () -> null);
    }

    private Map<String, Object> identity(String mode) {
        Map<String, Object> properties = new HashMap<>();
        properties.put("fleet.security.rpc.mode", mode);
        properties.put("fleet.security.rpc.trust-domain", "github-dev");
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
