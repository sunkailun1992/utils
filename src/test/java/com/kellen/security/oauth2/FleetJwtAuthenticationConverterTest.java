package com.kellen.security.oauth2;

import com.kellen.config.web.CanaryGrantBindingFilter;
import com.kellen.security.SecurityUser;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 转换器在请求时才取业务上下文提供方：启动检查保证它存在，万一请求时仍取不到，按 user 服务不可用处理（503），
 * 不再当成用户不存在。业务上下文按请求的灰度路由分开缓存：认证阶段的查询按当时的灰度授权路由，结果存在同一路由下。
 */
class FleetJwtAuthenticationConverterTest {

    @AfterEach
    void clearCanary() {
        CanaryContext.clear();
    }

    @Test
    void providerMissingAtRequestTimeIsServiceUnavailable() {
        ObjectProvider<SecurityContextRpcService> none = new DefaultListableBeanFactory().getBeanProvider(SecurityContextRpcService.class);
        FleetJwtAuthenticationConverter converter = new FleetJwtAuthenticationConverter(new FleetOAuth2Properties(),
                new SecurityUserCache(null, Duration.ZERO), none);
        assertThatThrownBy(() -> converter.convert(jwt())).isInstanceOf(FleetSecurityContextUnavailableException.class);
    }

    @Test
    void canaryAndStableRequestsLoadSeparately() {
        RecordingContextService service = new RecordingContextService();
        FleetJwtAuthenticationConverter converter = converter(new SecurityUserCache(null, Duration.ofSeconds(30)), service);
        CanaryContext.set(canary("gray"));
        converter.convert(jwt());
        CanaryContext.clear();
        converter.convert(jwt());
        assertThat(service.tagsSeen).containsExactly("gray", null);
        CanaryContext.set(canary("gray"));
        converter.convert(jwt());
        CanaryContext.clear();
        converter.convert(jwt());
        assertThat(service.tagsSeen).containsExactly("gray", null);
    }

    /**
     * resolve 时看到的灰度标签换成路由，就是结果存放的路由：灰度对应 canary-gray，没有灰度对应 stable。
     */
    @Test
    void cacheRouteMatchesTheRouteSeenByResolve() {
        SecurityUserCache grayCache = new SecurityUserCache(null, Duration.ofSeconds(30));
        RecordingContextService grayService = new RecordingContextService();
        CanaryContext.set(canary("gray"));
        converter(grayCache, grayService).convert(jwt());
        CanaryContext.clear();
        assertThat(grayService.tagsSeen).containsExactly("gray");
        assertThat(cachedUnder(grayCache, SecurityUserCache.route(grayService.tagsSeen.get(0)))).isTrue();
        assertThat(cachedUnder(grayCache, "canary-gray")).isTrue();
        assertThat(cachedUnder(grayCache, "stable")).isFalse();

        SecurityUserCache stableCache = new SecurityUserCache(null, Duration.ofSeconds(30));
        RecordingContextService stableService = new RecordingContextService();
        converter(stableCache, stableService).convert(jwt());
        assertThat(stableService.tagsSeen).containsExactly((String) null);
        assertThat(cachedUnder(stableCache, SecurityUserCache.route(stableService.tagsSeen.get(0)))).isTrue();
        assertThat(cachedUnder(stableCache, "stable")).isTrue();
        assertThat(cachedUnder(stableCache, "canary-gray")).isFalse();
    }

    /**
     * 灰度核验没通过、随后会被拒绝的请求不读也不写缓存：在场的 stable 副本不读，自己算出的结果也不记下。
     */
    @Test
    void requestRejectedByCanaryRulesBypassesTheCache() {
        SecurityUserCache seeded = new SecurityUserCache(null, Duration.ofSeconds(30));
        seeded.get("u1", null, "stable", () -> SecurityContextResult.ok(SecurityUser.builder().userId("u1").username("stable-copy")
                .tenantId("t1").authorities(List.of("perm:read")).enabled(true).tenantIds(List.of("t1")).idpSubject("kc-1").build()));
        RecordingContextService seededService = new RecordingContextService();
        SecurityUserCache fresh = new SecurityUserCache(null, Duration.ofSeconds(30));
        RecordingContextService freshService = new RecordingContextService();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE, Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            converter(seeded, seededService).convert(jwt());
            converter(fresh, freshService).convert(jwt());
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        assertThat(seededService.tagsSeen).as("不读 stable 副本").hasSize(1);
        assertThat(freshService.tagsSeen).hasSize(1);
        assertThat(cachedUnder(fresh, "stable")).as("不写进 stable 一路").isFalse();
    }

    private static FleetJwtAuthenticationConverter converter(SecurityUserCache cache, SecurityContextRpcService service) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("securityContextRpcService", service);
        return new FleetJwtAuthenticationConverter(new FleetOAuth2Properties(), cache,
                beans.getBeanProvider(SecurityContextRpcService.class));
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue("t").header("alg", "RS256").subject("kc-1").claim("user_id", "u1").build();
    }

    private static CanaryContext.Snapshot canary(String tag) {
        return new CanaryContext.Snapshot(new CanaryGrant("probe", tag, Instant.now().plusSeconds(30)), "synthetic-grant");
    }

    /**
     * 该路由下是否已有缓存：探测用的加载器返回停用结果，停用结果不缓存，探测本身不留痕。
     */
    private static boolean cachedUnder(SecurityUserCache cache, String route) {
        AtomicBoolean loaded = new AtomicBoolean();
        cache.get("u1", null, route, () -> {
            loaded.set(true);
            return SecurityContextResult.of(SecurityContextResult.Status.DISABLED);
        });
        return !loaded.get();
    }

    /**
     * 记下每次 resolve 时当前线程的灰度标签，没有灰度记 null。
     */
    private static final class RecordingContextService implements SecurityContextRpcService {

        private final List<String> tagsSeen = new ArrayList<>();

        @Override
        public SecurityContextResult resolve(String userId, String requestedTenantId) {
            CanaryContext.Snapshot canary = CanaryContext.get();
            tagsSeen.add(canary == null ? null : canary.grant().tag());
            return SecurityContextResult.ok(SecurityUser.builder().userId(userId).username("name-" + userId).tenantId("t1")
                    .authorities(List.of("perm:read")).enabled(true).tenantIds(List.of("t1")).idpSubject("kc-1").build());
        }
    }
}
