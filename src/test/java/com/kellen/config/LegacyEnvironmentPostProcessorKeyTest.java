package com.kellen.config;

import com.kellen.config.dubbo.tls.FleetRpcSecurityEnvironmentPostProcessor;
import com.kellen.security.identity.SecurityStartupModes;
import org.apache.seata.common.holder.ObjectHolder;
import org.apache.seata.spring.boot.autoconfigure.SeataCoreEnvironmentPostProcessor;
import org.apache.seata.spring.boot.autoconfigure.StarterConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Seata、Dubbo 的环境后处理器还登记在旧键 {@code org.springframework.boot.env.EnvironmentPostProcessor} 下：Boot 4.1 仍读旧键，
 * 4.2 起静默跳过（12-08 探测）。{@code ApplicationContextRunner} 不跑环境后处理器，跳过了也测不出来，所以这里真启动 {@link SpringApplication}。
 */
class LegacyEnvironmentPostProcessorKeyTest {

    /** {@link SeataCoreEnvironmentPostProcessor} 的私有静态开关：一个 JVM 只初始化一次 {@link StarterConstants#PROPERTY_BEAN_MAP}。 */
    private static final AtomicBoolean SEATA_CORE_INIT = seataCoreInit();

    @TempDir
    Path root;

    private ConfigurableApplicationContext context;

    @BeforeEach
    void start() {
        resetFleetStartupModes();
        // 同一 JVM 里先跑的用例可能已经让 Seata 的后处理器执行过：不清掉，后处理器这次即使被跳过，断言也照样通过。
        SEATA_CORE_INIT.set(false);
        StarterConstants.PROPERTY_BEAN_MAP.remove("seata.config");
        StarterConstants.PROPERTY_BEAN_MAP.remove("seata.client.rm");
        SpringApplication application = new SpringApplication(EmptyConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(Map.of("spring.application.name", "epp-probe", "fleet.security.rpc.mode", "off",
                "fleet.security.trust-domain", "github-dev", "fleet.security.identity.directory", root.toString()));
        context = application.run();
    }

    @AfterEach
    void stop() {
        if (context != null) {
            context.close();
        }
        resetFleetStartupModes();
    }

    /** Dubbo 默认把 {@code spring.application.name} 当应用名，靠的就是登记在旧键下的后处理器。 */
    @Test
    void dubboDefaultsStillApplied() {
        assertThat(context.getEnvironment().getProperty("dubbo.application.name")).isEqualTo("epp-probe");
    }

    @Test
    void seataClientProcessorStillApplied() {
        Environment held = (Environment) ObjectHolder.INSTANCE.getObject("springConfigurableEnvironment");
        assertThat(held).as("Seata 客户端后处理器交出的是这次启动的环境").isNotNull();
        assertThat(held.getProperty("spring.application.name")).isEqualTo("epp-probe");
        assertThat(StarterConstants.PROPERTY_BEAN_MAP).containsKey("seata.client.rm");
    }

    @Test
    void seataCoreProcessorRegistered() {
        assertThat(SEATA_CORE_INIT.get()).isTrue();
        assertThat(StarterConstants.PROPERTY_BEAN_MAP).containsKey("seata.config");
    }

    private static AtomicBoolean seataCoreInit() {
        try {
            Field init = SeataCoreEnvironmentPostProcessor.class.getDeclaredField("INIT");
            init.setAccessible(true);
            return (AtomicBoolean) init.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Seata 改了 SeataCoreEnvironmentPostProcessor 的初始化开关，重新核对它的字节码", e);
        }
    }

    /** 与 FleetRpcSecurityEnvironmentPostProcessorTest 相同：启动前后清掉 RPC 安全记下的本 JVM 启动模式，复位方法只对同包可见。 */
    private static void resetFleetStartupModes() {
        SecurityStartupModes.resetForTests();
        try {
            Method reset = FleetRpcSecurityEnvironmentPostProcessor.class.getDeclaredMethod("resetJvmStartupModeForTests");
            reset.setAccessible(true);
            reset.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("FleetRpcSecurityEnvironmentPostProcessor 的测试复位方法变了", e);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class EmptyConfiguration {
    }
}
