package com.kellen.config.web;

import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.security.config.TenantProperties;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.traffic.TrafficGovernanceProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Instant;
import java.util.Set;

import static com.kellen.traffic.CanaryTestPolicies.KEY;
import static com.kellen.traffic.CanaryTestPolicies.MARKED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 认证之后的灰度核对：灰度实例只收带有效凭据的请求，正常实例两种都收，伪造、过期、给别的服务的一律 403。
 */
class CanaryRequestTest {

    private final ReqInterceptor stable = interceptor(CanaryTestPolicies.stable("report"));

    private final ReqInterceptor canary = interceptor(CanaryTestPolicies.canary("report"));

    @AfterEach
    void clear() throws Exception {
        stable.afterCompletion(new MockHttpServletRequest(), new MockHttpServletResponse(), this, null);
    }

    @Test
    void rawHeaderCannotSetCanaryOnANormalInstance() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader("X-Canary-Tag", "gray");
        assertThat(stable.preHandle(request, new MockHttpServletResponse(), this)).isTrue();
        assertThat(CanaryContext.get()).isNull();
    }

    @Test
    void verifiedGrantIsScopedToTheRequest() throws Exception {
        var request = request("report", Instant.now().plusSeconds(30));
        assertThat(canary.preHandle(request, new MockHttpServletResponse(), this)).isTrue();
        assertThat(CanaryContext.get()).isEqualTo(MARKED);
        canary.afterConcurrentHandlingStarted(request, new MockHttpServletResponse(), this);
        assertThat(CanaryContext.get()).isNull();
    }

    /** 灰度请求经过没有灰度实例的服务：正常处理，标记不丢；指标记在正常泳道。 */
    @Test
    void aNormalInstanceServesAMarkedRequest() throws Exception {
        try (var observation = mockStatic(TrafficRouteObservation.class)) {
            assertThat(stable.preHandle(request("report", Instant.now().plusSeconds(30)), new MockHttpServletResponse(), this))
                    .isTrue();
            observation.verify(() -> TrafficRouteObservation.record("http_provider", "stable", "selected"));
            observation.verifyNoMoreInteractions();
        }
        assertThat(CanaryContext.get()).isEqualTo(MARKED);
    }

    @Test
    void canaryRejectsAbsentInvalidExpiredWrongServiceAndDuplicateGrants() throws Exception {
        assertForbidden(canary, new MockHttpServletRequest());
        assertInvalidGrantsAreForbidden(canary);
    }

    /** 正常实例不要求凭据，但带来的凭据不对，说明有人伪造或配错了，不能当普通请求放过去。 */
    @Test
    void aNormalInstanceAlsoRejectsInvalidGrants() throws Exception {
        assertThat(stable.preHandle(new MockHttpServletRequest(), new MockHttpServletResponse(), this)).isTrue();
        assertInvalidGrantsAreForbidden(stable);
    }

    /**
     * 异步请求算完以后 Spring MVC 会把同一个请求再派发一次、再走一遍拦截器。那时凭据早已过期，不能把算好的结果拦成 403。
     */
    @Test
    void aLongAsyncRequestIsNotRejectedWhenItsGrantHasExpired() throws Exception {
        Instant start = Instant.parse("2026-12-27T00:00:00Z");
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(start);
        ReqInterceptor interceptor = interceptor(
                new CanaryPolicy(CanaryTestPolicies.rules("report", true, Set.of("report")), clock));
        var request = request("report", start.plusSeconds(45));
        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), this)).isTrue();
        interceptor.afterConcurrentHandlingStarted(request, new MockHttpServletResponse(), this);

        when(clock.instant()).thenReturn(start.plusSeconds(300));
        var response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, this)).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(CanaryContext.get()).isEqualTo(MARKED);
    }

    private void assertInvalidGrantsAreForbidden(ReqInterceptor interceptor) throws Exception {
        assertForbidden(interceptor, request("user", Instant.now().plusSeconds(30)));
        assertForbidden(interceptor, request("report", Instant.now().minusSeconds(1)));
        assertForbidden(interceptor, request("report", Instant.now().plusSeconds(120)));
        var differentLane = new MockHttpServletRequest();
        differentLane.addHeader(CanaryGrant.HEADER, CanaryGrant.issue("report", "red", Instant.now().plusSeconds(30), KEY));
        assertForbidden(interceptor, differentLane);
        var invalid = new MockHttpServletRequest();
        invalid.addHeader(CanaryGrant.HEADER, "v1.report.gray.forged");
        assertForbidden(interceptor, invalid);
        var duplicate = request("report", Instant.now().plusSeconds(30));
        duplicate.addHeader(CanaryGrant.HEADER, "duplicate");
        assertForbidden(interceptor, duplicate);
    }

    private static ReqInterceptor interceptor(CanaryPolicy policy) {
        return new ReqInterceptor(new TenantProperties(), new TrafficGovernanceProperties(), policy);
    }

    private static MockHttpServletRequest request(String service, Instant expiry) {
        var request = new MockHttpServletRequest();
        request.addHeader(CanaryGrant.HEADER, CanaryGrant.issue(service, "gray", expiry, KEY));
        return request;
    }

    private void assertForbidden(ReqInterceptor interceptor, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, this)).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(CanaryContext.get()).isNull();
    }
}
