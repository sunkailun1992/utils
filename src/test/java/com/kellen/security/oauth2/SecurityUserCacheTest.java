package com.kellen.security.oauth2;

import com.github.benmanes.caffeine.cache.Ticker;
import com.kellen.security.SecurityUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 业务上下文缓存：本地 Caffeine → Redis（按路由与用户版本号分键）→ 加载器。Redis 用内存表模拟，时间用可拨动的时钟。
 */
@ExtendWith(OutputCaptureExtension.class)
class SecurityUserCacheTest {

    private static final String STABLE = "stable";

    private static final String CANARY_GRAY = "canary-gray";

    private final Map<String, String> redisData = new ConcurrentHashMap<>();

    private final FakeTicker ticker = new FakeTicker();

    private StringRedisTemplate redis;

    private ValueOperations<String, String> values;

    private final AtomicInteger loads = new AtomicInteger();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(invocation -> redisData.get(invocation.<String>getArgument(0)));
        doAnswer(invocation -> redisData.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(values).set(anyString(), anyString(), any(Duration.class));
        when(values.increment(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            long next = Long.parseLong(redisData.getOrDefault(key, "0")) + 1;
            redisData.put(key, String.valueOf(next));
            return next;
        });
    }

    private SecurityUserCache cache() {
        return new SecurityUserCache(redis, Duration.ofSeconds(30), Duration.ofMinutes(30), 10_000, ticker);
    }

    private Supplier<SecurityContextResult> loader(SecurityContextResult result) {
        return () -> {
            loads.incrementAndGet();
            return result;
        };
    }

    private static SecurityContextResult okUser(String userId, String tenantId) {
        return SecurityContextResult.ok(SecurityUser.builder().userId(userId).username("name-" + userId).tenantId(tenantId)
                .deptId("d1").dataScope("DEPT").dataScopeDeptIds(List.of("d1", "d2")).authorities(List.of("a:b", "ROLE_admin"))
                .enabled(true).tenantIds(List.of(tenantId)).idpSubject("kc-" + userId).build());
    }

    @Test
    void loadsOncePerUserWithinTtl() {
        SecurityUserCache cache = cache();
        SecurityContextResult result = okUser("u1", "t1");
        cache.get("u1", null, STABLE, loader(result));
        ticker.advance(Duration.ofSeconds(29));
        cache.get("u1", null, STABLE, loader(result));
        assertThat(loads).hasValue(1);
        assertThat(redisData).containsKey("fleet:security:ctx:stable:u1:0:_");
    }

    @Test
    void redisPayloadSurvivesLocalExpiryAndRoundTripsUser() {
        SecurityUserCache cache = cache();
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        ticker.advance(Duration.ofSeconds(31));
        SecurityContextResult fromRedis = cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(1);
        SecurityUser user = fromRedis.getUser();
        assertThat(fromRedis.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(user.getUserId()).isEqualTo("u1");
        assertThat(user.getUsername()).isEqualTo("name-u1");
        assertThat(user.getTenantId()).isEqualTo("t1");
        assertThat(user.getDeptId()).isEqualTo("d1");
        assertThat(user.getDataScope()).isEqualTo("DEPT");
        assertThat(user.getDataScopeDeptIds()).containsExactly("d1", "d2");
        assertThat(user.getAuthorities()).containsExactly("a:b", "ROLE_admin");
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getTenantIds()).containsExactly("t1");
        assertThat(user.getIdpSubject()).isEqualTo("kc-u1");
    }

    /**
     * 副本里没有 idpSubject（2.0.7 及更早的 user 服务不提供）时照常读出，该字段为空。
     */
    @Test
    void redisPayloadWithoutIdpSubjectStillReads() {
        redisData.put("fleet:security:ctx:stable:u1:0:_", "{\"status\":\"OK\",\"user\":{\"userId\":\"u1\",\"username\":\"name-u1\","
                + "\"tenantId\":\"t1\",\"authorities\":[\"a:b\"],\"enabled\":true,\"tenantIds\":[\"t1\"]}}");
        SecurityContextResult fromRedis = cache().get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(0);
        assertThat(fromRedis.getUser().getUserId()).isEqualTo("u1");
        assertThat(fromRedis.getUser().getIdpSubject()).isNull();
    }

    /**
     * Redis 副本与 Keycloak 访问令牌同寿（5 分钟）：版本自增失败时，旧副本最多再用这么久。
     */
    @Test
    void redisCopyLivesAsLongAsAnAccessToken() {
        new SecurityUserCache(redis, Duration.ofSeconds(30)).get("u1", null, STABLE, loader(okUser("u1", "t1")));
        verify(values).set(eq("fleet:security:ctx:stable:u1:0:_"), anyString(), eq(Duration.ofMinutes(5)));
    }

    /**
     * 版本自增失败时，本实例与其他实例都会继续读到同版本号下的 Redis 旧副本，最多 Redis 时长加本地时长后才读到改动。
     */
    @Test
    void failedVersionBumpReportsTheRealStalenessBound(CapturedOutput output) {
        when(values.increment(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        new SecurityUserCache(redis, Duration.ofSeconds(30), Duration.ofMinutes(5), 10_000, ticker).bumpVersion("u1");
        assertThat(output.getAll()).contains("安全上下文版本自增失败").contains("330 秒");
    }

    @Test
    void bumpVersionSwitchesRedisKeyAndReloads() {
        SecurityUserCache cache = cache();
        cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        cache.bumpVersion("u1");
        assertThat(redisData).containsEntry("fleet:security:ctx:v:u1", "1");
        cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(2);
        assertThat(redisData).containsKeys("fleet:security:ctx:stable:u1:0:_", "fleet:security:ctx:stable:u1:1:_");
    }

    @Test
    void anotherInstanceSeesBumpAfterItsLocalTtl() {
        SecurityUserCache first = cache();
        SecurityUserCache second = cache();
        first.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        second.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        first.bumpVersion("u1");
        ticker.advance(Duration.ofSeconds(31));
        second.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(2);
    }

    @Test
    void tenantIsPartOfTheKey() {
        SecurityUserCache cache = cache();
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", "t2", STABLE, loader(okUser("u1", "t2")));
        assertThat(loads).hasValue(2);
        assertThat(redisData).containsKeys("fleet:security:ctx:stable:u1:0:t1", "fleet:security:ctx:stable:u1:0:t2");
    }

    /**
     * 灰度与稳定各存一份：同一用户、同一租户，两条路由各加载一次，之后各自命中。
     */
    @Test
    void routesAreCachedSeparately() {
        SecurityUserCache cache = cache();
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", "t1", CANARY_GRAY, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(2);
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", "t1", CANARY_GRAY, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(2);
    }

    @Test
    void redisKeysCarryTheRouteSegment() {
        SecurityUserCache cache = cache();
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", "t1", CANARY_GRAY, loader(okUser("u1", "t1")));
        assertThat(redisData).containsOnlyKeys("fleet:security:ctx:stable:u1:0:t1", "fleet:security:ctx:canary-gray:u1:0:t1");
    }

    /**
     * 2.1.1 及更早的实例按 {@code fleet:security:ctx:<用户>:<版本>:<租户>} 存。滚动升级期间新旧格式互不读取：
     * 新实例不读旧格式的副本，也不改写它，自己加载后写新格式的键。
     */
    @Test
    void newKeyFormatDiffersFromTheOldFormat() {
        String oldPayload = "{\"status\":\"OK\",\"user\":{\"userId\":\"u1\",\"username\":\"old-format\","
                + "\"tenantId\":\"t1\",\"authorities\":[\"a:b\"],\"enabled\":true,\"tenantIds\":[\"t1\"]}}";
        redisData.put("fleet:security:ctx:u1:0:t1", oldPayload);
        SecurityContextResult result = cache().get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(1);
        assertThat(result.getUser().getUsername()).isEqualTo("name-u1");
        assertThat(redisData).containsOnlyKeys("fleet:security:ctx:u1:0:t1", "fleet:security:ctx:stable:u1:0:t1")
                .containsEntry("fleet:security:ctx:u1:0:t1", oldPayload);
    }

    /**
     * 版本键各路由共用：改动用户后只自增一次，两条路由都重新加载。
     */
    @Test
    void bumpVersionInvalidatesEveryRoute() {
        SecurityUserCache cache = cache();
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", "t1", CANARY_GRAY, loader(okUser("u1", "t1")));
        cache.bumpVersion("u1");
        cache.get("u1", "t1", STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", "t1", CANARY_GRAY, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(4);
        verify(values, times(1)).increment("fleet:security:ctx:v:u1");
        assertThat(redisData).containsEntry("fleet:security:ctx:v:u1", "1")
                .containsKeys("fleet:security:ctx:stable:u1:1:t1", "fleet:security:ctx:canary-gray:u1:1:t1");
    }

    /**
     * 路由只会是 stable 或 canary-&lt;标签&gt;，标签恰好是 v 也不会和版本键 {@code fleet:security:ctx:v:<用户>} 同前缀。
     */
    @Test
    void routeNeverCollidesWithTheVersionKey() {
        assertThat(SecurityUserCache.route("v")).isEqualTo("canary-v");
        cache().get("u1", "t1", SecurityUserCache.route("v"), loader(okUser("u1", "t1")));
        assertThat(redisData).containsOnlyKeys("fleet:security:ctx:canary-v:u1:0:t1");
        assertThat(redisData.keySet()).noneMatch(key -> key.startsWith("fleet:security:ctx:v:"));
    }

    @Test
    void routeIsStableWithoutTagAndCanaryWithTag() {
        assertThat(SecurityUserCache.route(null)).isEqualTo("stable");
        assertThat(SecurityUserCache.route("gray")).isEqualTo("canary-gray");
    }

    @Test
    void routeIsRequired() {
        SecurityUserCache cache = cache();
        assertThatThrownBy(() -> cache.get("u1", "t1", null, loader(okUser("u1", "t1"))))
                .isInstanceOf(NullPointerException.class);
        assertThat(loads).hasValue(0);
    }

    @Test
    void onlyOkResultsAreCached() {
        SecurityUserCache cache = cache();
        SecurityContextResult disabled = SecurityContextResult.of(SecurityContextResult.Status.DISABLED);
        cache.get("u2", null, STABLE, loader(disabled));
        cache.get("u2", null, STABLE, loader(disabled));
        assertThat(loads).hasValue(2);
        assertThat(redisData).isEmpty();
    }

    @Test
    void redisUnavailableFallsBackToLoader() {
        when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        when(values.increment(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        SecurityUserCache cache = cache();
        SecurityContextResult result = cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(result.getUser().getUserId()).isEqualTo("u1");
        assertThat(loads).hasValue(1);
        cache.bumpVersion("u1");
        cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(2);
    }

    @Test
    void worksWithoutRedis() {
        SecurityUserCache cache = new SecurityUserCache(null, Duration.ofSeconds(30), Duration.ofMinutes(30), 10_000, ticker);
        cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(1);
        cache.bumpVersion("u1");
        cache.get("u1", null, STABLE, loader(okUser("u1", "t1")));
        assertThat(loads).hasValue(2);
    }

    /**
     * 可拨动的时钟。
     */
    static final class FakeTicker implements Ticker {

        private final AtomicLong nanos = new AtomicLong();

        void advance(Duration duration) {
            nanos.addAndGet(duration.toNanos());
        }

        @Override
        public long read() {
            return nanos.get();
        }
    }
}
