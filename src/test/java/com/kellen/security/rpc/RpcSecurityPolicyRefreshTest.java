package com.kellen.security.rpc;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.security.identity.SpiffeId;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.autoconfigure.ConfigurationPropertiesRebinderAutoConfiguration;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.core.env.MapPropertySource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static com.kellen.security.rpc.RpcAccessReason.CALLER_NOT_ALLOWED;
import static com.kellen.security.rpc.RpcAccessReason.INTERFACE_NOT_IN_POLICY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 计划 Review Focus 1 与整支复查 I2：Nacos 推送后 Spring Cloud 重绑配置时会先把运行中的配置对象重置再绑定，并发读者会看到中间状态；
 * 坏推送还会让它停在重置状态。策略改为读不可变快照：刷新期间并发判定不出异常、不读到 off，坏推送保留上一份并记 ERROR，
 * 删掉的接口与调用方立即失效。
 */
class RpcSecurityPolicyRefreshTest {

    private static final String SECURITY_CONTEXT = "com.kellen.security.oauth2.SecurityContextRpcService";

    private static final String USER_RPC = "com.kellen.rpc.user.UserRpcService";

    private static final String SOURCE = "nacos-fleet-security-policy";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FleetRpcSecurityPolicyAutoConfiguration.class,
                    ConfigurationPropertiesRebinderAutoConfiguration.class))
            .withPropertyValues("spring.application.name=user")
            .withInitializer(context -> context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource(SOURCE, policy("strict", true))));

    @Test
    void concurrentDecisionsDuringRefreshNeverSeeAPartiallyResetPolicy() {
        runner.run(context -> {
            RpcAccessPolicy policy = context.getBean(RpcAccessPolicy.class);
            AtomicBoolean stop = new AtomicBoolean();
            AtomicLong reads = new AtomicLong();
            AtomicLong anomalies = new AtomicLong();
            List<Thread> readers = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Thread reader = new Thread(() -> {
                    while (!stop.get()) {
                        reads.incrementAndGet();
                        try {
                            if (policy.liveMode() != RpcSecurityMode.STRICT
                                    || !policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("ai"))).allowed()) {
                                anomalies.incrementAndGet();
                            }
                        } catch (RuntimeException e) {
                            anomalies.incrementAndGet();
                        }
                    }
                });
                reader.start();
                readers.add(reader);
            }
            for (int i = 0; i < 2000; i++) {
                push(context, policy("strict", true));
            }
            stop.set(true);
            for (Thread reader : readers) {
                reader.join();
            }

            assertThat(reads.get()).isPositive();
            assertThat(anomalies.get()).as("刷新期间读到的异常判定次数").isZero();
        });
    }

    @Test
    void badPushKeepsThePreviousPolicyAndLogsAnError() {
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        Logger logger = (Logger) LoggerFactory.getLogger(RpcSecurityPolicySource.class);
        logger.addAppender(logs);
        try {
            runner.run(context -> {
                RpcAccessPolicy policy = context.getBean(RpcAccessPolicy.class);
                Map<String, Object> bad = policy("stirct", true);

                try {
                    push(context, bad);
                } catch (RuntimeException rebinderFailure) {
                    // Spring Cloud 重绑那个配置 bean 时同样失败并抛出，与判定用的快照无关。
                }

                assertThat(policy.liveMode()).isEqualTo(RpcSecurityMode.STRICT);
                assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("ai"))).allowed()).isTrue();
                assertThat(logs.list).anyMatch(event -> event.getLevel() == Level.ERROR);
            });
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void removingAnInterfaceOrCallerTakesEffectThroughTheAutoConfiguration() {
        runner.run(context -> {
            RpcAccessPolicy policy = context.getBean(RpcAccessPolicy.class);
            assertThat(policy.checkCaller(USER_RPC, Optional.of(id("message"))).allowed()).isTrue();

            push(context, policy("strict", false));

            assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("rag"))).reason()).isEqualTo(CALLER_NOT_ALLOWED);
            assertThat(policy.checkCaller(SECURITY_CONTEXT, Optional.of(id("ai"))).allowed()).isTrue();
            assertThat(policy.checkCaller(USER_RPC, Optional.of(id("message"))).reason()).isEqualTo(INTERFACE_NOT_IN_POLICY);
        });
    }

    /** 等同 Nacos 推送：换掉属性源，再按变化的键发布 {@link EnvironmentChangeEvent}。 */
    private static void push(AssertableApplicationContext context, Map<String, Object> policy) {
        MapPropertySource previous = (MapPropertySource) context.getEnvironment().getPropertySources().get(SOURCE);
        Set<String> changed = new HashSet<>(previous.getSource().keySet());
        changed.addAll(policy.keySet());
        context.getEnvironment().getPropertySources().replace(SOURCE, new MapPropertySource(SOURCE, policy));
        context.publishEvent(new EnvironmentChangeEvent(context.getSourceApplicationContext(), changed));
    }

    /** full 为真时两个接口、SecurityContextRpcService 的调用方是 ai 与 rag；为假时只剩 SecurityContextRpcService，调用方只有 ai。 */
    private static Map<String, Object> policy(String mode, boolean full) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("fleet.security.rpc.mode", mode);
        policy.put("fleet.security.rpc.trust-domain", "github-dev");
        policy.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].provider", "user");
        policy.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].callers[0]", "ai");
        if (full) {
            policy.put("fleet.security.rpc.services.[" + SECURITY_CONTEXT + "].callers[1]", "rag");
            policy.put("fleet.security.rpc.services.[" + USER_RPC + "].provider", "user");
            policy.put("fleet.security.rpc.services.[" + USER_RPC + "].callers[0]", "message");
        }
        return policy;
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }
}
