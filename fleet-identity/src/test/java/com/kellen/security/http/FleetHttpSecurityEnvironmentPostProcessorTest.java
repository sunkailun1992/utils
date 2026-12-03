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
    void unknownStartupModeFailsStartupWithTheKey() {
        assertThatThrownBy(() -> new FleetHttpSecurityEnvironmentPostProcessor().postProcessEnvironment(
                new MockEnvironment().withProperty("fleet.security.http.mode", "stirct"), new SpringApplication()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fleet.security.http.mode");
        assertThat(SecurityStartupModes.of("http")).isEmpty();
    }
}
