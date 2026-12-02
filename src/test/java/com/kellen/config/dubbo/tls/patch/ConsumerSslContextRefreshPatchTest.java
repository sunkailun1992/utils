package com.kellen.config.dubbo.tls.patch;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 补丁 3 的失败路径：一条连接刷新失败只记 WARN、计一次失败，不中断其余连接。
 */
class ConsumerSslContextRefreshPatchTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(ConsumerSslContextRefreshPatch.class);

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void aFailingConnectionIsCountedAndTheRestAreStillTried() {
        // 替身没有 initBootstrap，反射找不到方法：两条都失败，说明第一条失败后第二条照样处理。
        List<AbstractConnectionClient> clients = List.of(mock(AbstractConnectionClient.class), mock(AbstractConnectionClient.class));

        assertThat(ConsumerSslContextRefreshPatch.refresh(clients)).isZero();

        Counter failures = registry.find("fleet.rpc.identity.consumer.refreshes").tag("result", "failure").counter();
        assertThat(failures).isNotNull();
        assertThat(failures.count()).isEqualTo(2.0);
        assertThat(logs.list).filteredOn(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN).hasSize(2);
    }
}
