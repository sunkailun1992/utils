package com.kellen.config.dubbo;

import io.netty.util.collection.IntObjectHashMap;
import io.netty.util.collection.LongObjectHashMap;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 测试 JVM 的断言范围：只对 Netty 的 {@link IntObjectHashMap} 关断言，其余照常开（build.gradle 给各测试任务加
 * {@code -da:io.netty.util.collection.IntObjectHashMap}）。原因见 {@link DubboFlowControlOffEventLoopGuardTest}：
 * Dubbo 3.3.7 在业务线程上查 HTTP/2 流表回收流控额度，开着断言时并发删表项会抛 AssertionError，调用卡到超时。
 */
class TestJvmAssertionScopeTest {

    @Test
    void onlyIntObjectHashMapRunsWithoutAssertionsInUnitTests() {
        assertOnlyIntObjectHashMapWithoutAssertions();
    }

    /** tlsTest 是另一个 JVM，同样核对。 */
    @Nested
    @Tag("tls")
    class InTlsTestJvm {

        @Test
        void onlyIntObjectHashMapRunsWithoutAssertions() {
            assertOnlyIntObjectHashMapWithoutAssertions();
        }
    }

    private static void assertOnlyIntObjectHashMapWithoutAssertions() {
        assertThat(IntObjectHashMap.class.desiredAssertionStatus()).as("IntObjectHashMap 关断言").isFalse();
        assertThat(LongObjectHashMap.class.desiredAssertionStatus()).as("同包的其他 Netty 类照常开断言").isTrue();
        assertThat(TestJvmAssertionScopeTest.class.desiredAssertionStatus()).as("本项目照常开断言").isTrue();
    }
}
