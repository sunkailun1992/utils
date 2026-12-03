package com.kellen.security.http;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.mock.env.MockEnvironment;

import java.io.InputStream;
import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * HTTP 的环境后处理器：在配置导入（Nacos）之后运行，第一次运行时锁定 HTTP 启动模式，配置刷新时不改。
 */
class FleetHttpSecurityEnvironmentPostProcessorTest {

    @BeforeEach
    @AfterEach
    void reset() {
        SecurityStartupModes.resetForTests();
    }

    @Test
    void runsAfterConfigDataAndIsRegistered() throws Exception {
        assertThat(new FleetHttpSecurityEnvironmentPostProcessor().getOrder()).isGreaterThan(ConfigDataEnvironmentPostProcessor.ORDER);
        boolean registered = false;
        for (URL url : Collections.list(getClass().getClassLoader().getResources(SpringFactoriesLoader.FACTORIES_RESOURCE_LOCATION))) {
            Properties factories = new Properties();
            try (InputStream in = url.openStream()) {
                factories.load(in);
            }
            registered |= Arrays.stream(factories.getProperty(EnvironmentPostProcessor.class.getName(), "").split(","))
                    .map(String::trim).anyMatch(FleetHttpSecurityEnvironmentPostProcessor.class.getName()::equals);
        }
        assertThat(registered).isTrue();
    }

    @Test
    void missingModeIsRecordedAsOff() {
        new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(new MockEnvironment(), new SpringApplication());
        assertThat(SecurityStartupModes.of("http")).contains(SecurityMode.OFF);
    }

    @Test
    void firstRunLocksTheStartupMode() {
        FleetHttpSecurityEnvironmentPostProcessor processor = new FleetHttpSecurityEnvironmentPostProcessor();
        processor.postProcessEnvironment(new MockEnvironment().withProperty("fleet.security.http.mode", "Permissive"),
                new SpringApplication());
        processor.postProcessEnvironment(new MockEnvironment().withProperty("fleet.security.http.mode", "off"),
                new SpringApplication());

        assertThat(SecurityStartupModes.of("http")).contains(SecurityMode.PERMISSIVE);
    }

    @Test
    void nonOffModeAddsTlsPropertiesWithTheHighestPriority() {
        MockEnvironment environment = new MockEnvironment().withProperty("fleet.security.http.mode", "permissive")
                .withProperty("server.port", "8080").withProperty("management.server.port", "8080")
                .withProperty("server.ssl.client-auth", "need");

        new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getPropertySources().iterator().next().getName()).isEqualTo("fleetHttpTls");
        assertThat(environment.getProperty("server.ssl.bundle")).isEqualTo("fleet-identity");
        assertThat(environment.getProperty("server.ssl.client-auth")).as("最高优先级，运行中模式可在 permissive 与 strict 间互换").isEqualTo("want");
        assertThat(environment.getProperty("spring.cloud.nacos.discovery.secure")).isEqualTo("true");
        assertThat(environment.getProperty("management.server.ssl.bundle")).as("管理端口与主端口相同").isNull();
    }

    @Test
    void gatewayShapeOnlySecuresTheSeparateManagementPort() {
        MockEnvironment environment = new MockEnvironment().withProperty("fleet.security.http.mode", "strict")
                .withProperty("fleet.security.http.server-tls", "false")
                .withProperty("server.port", "7100").withProperty("management.server.port", "17100");

        new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("server.ssl.bundle")).isNull();
        assertThat(environment.getProperty("spring.cloud.nacos.discovery.secure")).isNull();
        assertThat(environment.getProperty("management.server.ssl.bundle")).isEqualTo("fleet-identity");
        assertThat(environment.getProperty("management.server.ssl.client-auth")).isEqualTo("want");
    }

    /** 同 Spring Boot 的 ManagementPortType：管理端口写 0 是另起一个随机端口，即使主端口也是 0。 */
    @Test
    void randomManagementPortIsASeparatePort() {
        MockEnvironment environment = new MockEnvironment().withProperty("fleet.security.http.mode", "permissive")
                .withProperty("server.port", "0").withProperty("management.server.port", "0");

        new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("management.server.ssl.bundle")).isEqualTo("fleet-identity");
    }

    /** 主端口没配时是 8080：管理端口写 8080 与主端口相同。 */
    @Test
    void managementPortEqualToTheDefaultServerPortIsTheSamePort() {
        MockEnvironment environment = new MockEnvironment().withProperty("fleet.security.http.mode", "permissive")
                .withProperty("management.server.port", "8080");

        new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("management.server.ssl.bundle")).isNull();
    }

    @Test
    void offModeAddsNothing() {
        MockEnvironment environment = new MockEnvironment().withProperty("management.server.port", "17100");

        new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getPropertySources().contains("fleetHttpTls")).isFalse();
    }

    @Test
    void explicitlyDisabledManagementSslFailsStartup() {
        MockEnvironment environment = new MockEnvironment().withProperty("fleet.security.http.mode", "permissive")
                .withProperty("management.server.port", "17100").withProperty("management.server.ssl.enabled", "false");

        assertThatThrownBy(() -> new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(environment,
                new SpringApplication())).isInstanceOf(IllegalStateException.class).hasMessageContaining("management.server.ssl.enabled");
    }

    @Test
    void unknownStartupModeFailsStartupWithTheKey() {
        assertThatThrownBy(() -> new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(
                new MockEnvironment().withProperty("fleet.security.http.mode", "stirct"), new SpringApplication()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fleet.security.http.mode");
        assertThat(SecurityStartupModes.of("http")).isEmpty();
    }
}
