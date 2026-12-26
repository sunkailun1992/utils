package com.kellen.config.web;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.TrafficGovernanceHeaders;
import com.kellen.traffic.TrafficGovernanceProperties;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.kellen.traffic.CanaryTestPolicies.KEY;
import static com.kellen.traffic.CanaryTestPolicies.MARKED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 认证之前写入灰度上下文的过滤器：有效凭据在链里可见，没带或无效时什么都不写、也不拒绝，返回后恢复进入前的上下文。
 */
class CanaryGrantBindingFilterTest {

    private final CanaryGrantBindingFilter filter = filter(CanaryTestPolicies.canary("report"));

    private final AtomicReference<CanaryContext.Snapshot> seenCanary = new AtomicReference<>();

    private final AtomicReference<TrafficGovernanceContext.Snapshot> seenTraffic = new AtomicReference<>();

    private final List<String> chainCalls = new ArrayList<>();

    private final FilterChain chain = (request, response) -> {
        chainCalls.add("called");
        seenCanary.set(CanaryContext.get());
        seenTraffic.set(TrafficGovernanceContext.get());
    };

    @AfterEach
    void clearContexts() {
        CanaryContext.clear();
        TrafficGovernanceContext.clear();
    }

    @Test
    void validGrantIsVisibleInsideTheChain() throws Exception {
        filter.doFilter(request(CanaryTestPolicies.grantFor("report")), new MockHttpServletResponse(), chain);

        assertThat(seenCanary.get()).isEqualTo(MARKED);
        assertThat(CanaryContext.get()).as("返回后恢复为进入前的值").isNull();
    }

    /** 本服务没有灰度实例时，灰度请求由正常实例处理，标记留着给下一跳用。 */
    @Test
    void aNormalInstanceKeepsTheMark() throws Exception {
        MockHttpServletRequest request = request(CanaryTestPolicies.grantFor("report"));

        filter(CanaryTestPolicies.stable("report", "user")).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(seenCanary.get()).isEqualTo(MARKED);
        assertThat(request.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE)).isNull();
    }

    @Test
    void absentOrInvalidGrantBindsNothingAndDoesNotReject() throws Exception {
        MockHttpServletRequest duplicate = request(CanaryTestPolicies.grantFor("report"));
        duplicate.addHeader(CanaryGrant.HEADER, "duplicate");
        List<MockHttpServletRequest> requests = List.of(
                new MockHttpServletRequest(),
                request("v1.report.gray.forged"),
                request(CanaryGrant.issue("report", "gray", Instant.now().minusSeconds(1), KEY)),
                request(CanaryTestPolicies.grantFor("user")),
                request(CanaryGrant.issue("report", "red", Instant.now().plusSeconds(30), KEY)),
                duplicate);
        for (MockHttpServletRequest request : requests) {
            chainCalls.clear();
            seenCanary.set(null);
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter.doFilter(request, response, chain);

            assertThat(chainCalls).as("不拒绝，照常放行").hasSize(1);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(seenCanary.get()).as("没带或无效的凭据不写入").isNull();
        }
    }

    /**
     * 核对没通过、随后会被 ReqInterceptor 拒绝的请求在请求上留标记，资源服务器据此不让它经过业务上下文缓存。
     */
    @Test
    void rejectedGrantIsMarkedOnTheRequest() throws Exception {
        MockHttpServletRequest missing = new MockHttpServletRequest();
        MockHttpServletRequest forged = request("v1.report.gray.forged");
        MockHttpServletRequest valid = request(CanaryTestPolicies.grantFor("report"));
        for (MockHttpServletRequest request : List.of(missing, forged, valid)) {
            filter.doFilter(request, new MockHttpServletResponse(), chain);
        }

        assertThat(missing.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE)).isEqualTo(Boolean.TRUE);
        assertThat(forged.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE)).isEqualTo(Boolean.TRUE);
        assertThat(valid.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE)).isNull();
    }

    /** 正常实例上不带凭据的就是普通请求，照常放行，不留标记。 */
    @Test
    void missingGrantOnANormalInstanceIsNotMarked() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();

        filter(CanaryTestPolicies.stable("report")).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chainCalls).hasSize(1);
        assertThat(request.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE)).isNull();
    }

    @Test
    void previousContextsAreRestored() throws Exception {
        CanaryContext.Snapshot oldCanary = new CanaryContext.Snapshot("old");
        TrafficGovernanceContext.Snapshot oldTraffic = new TrafficGovernanceContext.Snapshot("0.9.0", "green", "old", null);
        CanaryContext.set(oldCanary);
        TrafficGovernanceContext.set(oldTraffic);

        filter.doFilter(request(CanaryTestPolicies.grantFor("report")), new MockHttpServletResponse(), chain);

        assertThat(seenCanary.get()).isEqualTo(MARKED);
        assertThat(CanaryContext.get()).isSameAs(oldCanary);
        assertThat(TrafficGovernanceContext.get()).isSameAs(oldTraffic);
    }

    @Test
    void trafficSnapshotTakesHeadersAndGrantTag() throws Exception {
        MockHttpServletRequest request = request(CanaryTestPolicies.grantFor("report"));
        request.addHeader(TrafficGovernanceHeaders.RELEASE_VERSION, "2.0.0");
        request.addHeader(TrafficGovernanceHeaders.TRAFFIC_LANE, "blue");

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(seenTraffic.get()).isEqualTo(new TrafficGovernanceContext.Snapshot("2.0.0", "blue", "gray", null));
    }

    private static CanaryGrantBindingFilter filter(CanaryPolicy policy) {
        return new CanaryGrantBindingFilter(new TrafficGovernanceProperties(), policy);
    }

    private static MockHttpServletRequest request(String grant) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CanaryGrant.HEADER, grant);
        return request;
    }
}
