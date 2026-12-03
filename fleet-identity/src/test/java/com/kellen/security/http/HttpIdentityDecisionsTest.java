package com.kellen.security.http;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.security.identity.SpiffeId;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HTTP 身份判定的指标与日志：计 {@code fleet.http.identity.decisions}（链路、路由、结果、原因小写）；非放行各记一条 WARN，
 * 只写链路、路由、调用方身份与原因。
 */
class HttpIdentityDecisionsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(HttpIdentityDecisions.class);

    @BeforeEach
    void start() {
        Metrics.globalRegistry.add(registry);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(logs);
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void countsByRouteResultAndLowerCaseReason() {
        HttpIdentityDecisions.record("server", new HttpAccessDecision("default", HttpAccessReason.CALLER_NOT_ALLOWED,
                Optional.of(SpiffeId.forService("github-dev", "rag"))), "rejected");
        HttpIdentityDecisions.record("server", new HttpAccessDecision("management", HttpAccessReason.ALLOWED,
                Optional.of(SpiffeId.forService("github-dev", "prometheus"))), "allowed");

        assertThat(count("server", "default", "rejected", "caller_not_allowed")).isEqualTo(1.0);
        assertThat(count("server", "management", "allowed", "allowed")).isEqualTo(1.0);
    }

    @Test
    void onlyNonAllowedDecisionsAreLoggedWithRouteCallerAndReason() {
        HttpIdentityDecisions.record("client", new HttpAccessDecision("ai-agent", HttpAccessReason.SERVER_MISMATCH,
                Optional.of(SpiffeId.forService("github-dev", "rag"))), "rejected");
        HttpIdentityDecisions.record("server", new HttpAccessDecision("default", HttpAccessReason.NO_IDENTITY,
                Optional.empty()), "would_reject");
        HttpIdentityDecisions.record("server", new HttpAccessDecision("default", HttpAccessReason.ALLOWED,
                Optional.of(SpiffeId.forService("github-dev", "gateway"))), "allowed");

        assertThat(logs.list).hasSize(2);
        assertThat(logs.list.get(0).getFormattedMessage()).contains("client", "ai-agent", "spiffe://github-dev/rag", "SERVER_MISMATCH");
        assertThat(logs.list.get(1).getFormattedMessage()).contains("本该拒绝", "default", "无", "NO_IDENTITY");
    }

    private double count(String side, String route, String result, String reason) {
        Counter counter = registry.find("fleet.http.identity.decisions").tags("side", side, "route", route, "result", result,
                "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
