package com.kellen.security.oauth2;

import com.kellen.security.SecurityUser;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.txn.SignedContextCodec;
import com.kellen.security.txn.test.TestTxnTokens;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.KeySourceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 签名的业务上下文缓存（计划任务 6、取舍 8）：Redis 只存 user 签的 JWS 原文，键前缀 {@code fleet:security:sctx:}，与旧格式分开、
 * 共用版本键；不论来自 Redis 还是加载器都先验再用，只缓存 {@code OK}。Redis 用内存表模拟，时间用可拨动的时钟。
 */
class SecurityUserCacheSignedTest {

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    private static final String STABLE = "stable";

    private static final String KEY_U1_T1 = "fleet:security:sctx:stable:u1:0:t1";

    /** user 签的业务上下文到期（5 分钟）再加 60 秒偏差的那一刻仍可用，再过 1 秒才不可用。 */
    private static final Duration LAST_USABLE_MOMENT = Duration.ofMinutes(5).plusSeconds(60);

    private final Map<String, String> redisData = new ConcurrentHashMap<>();

    private final SecurityUserCacheTest.FakeTicker ticker = new SecurityUserCacheTest.FakeTicker();

    private final MutableClock clock = new MutableClock(NOW);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final SignedContextCodec codec = new SignedContextCodec(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);

    private final AtomicInteger loads = new AtomicInteger();

    private StringRedisTemplate redis;

    private ValueOperations<String, String> values;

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
        when(redis.delete(anyString())).thenAnswer(invocation -> redisData.remove(invocation.<String>getArgument(0)) != null);
    }

    @Test
    void storesOnlyTheSignedFormUnderTheSctxPrefix() throws Exception {
        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(result.result().getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(result.result().getUser().getUserId()).isEqualTo("u1");
        assertThat(redisData).containsOnlyKeys(KEY_U1_T1);
        String stored = redisData.get(KEY_U1_T1);
        assertThat(stored).isEqualTo(result.signed().getJws()).matches("[^.]+\\.[^.]+\\.[^.]+");
        assertThat(JWSObject.parse(stored).getHeader().getType().getType()).isEqualTo("fleet-ctx+jwt");
        assertThat(redisData.keySet()).noneMatch(key -> key.startsWith("fleet:security:ctx:"));
    }

    @Test
    void tamperedRedisCopyIsReloaded() {
        redisData.put(KEY_U1_T1, tamper(sign(user("u1", "t1"))));

        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(result.result().getUser().getUserId()).isEqualTo("u1");
        assertThat(redisData).containsEntry(KEY_U1_T1, result.signed().getJws());
    }

    @Test
    void redisDownStillLoadsAndVerifies() {
        when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(result.result().getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(result.result().getUser().getUserId()).isEqualTo("u1");
    }

    /**
     * 删不掉核对不通过的副本、写不进新副本，都只记日志，照样返回验过的结果。
     */
    @Test
    void failedRedisDeletesAndWritesAreBypassed() {
        when(redis.delete(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        doThrow(new RedisConnectionFailureException("down")).when(values).set(anyString(), anyString(), any(Duration.class));
        redisData.put(KEY_U1_T1, tamper(sign(user("u1", "t1"))));

        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(result.result().getUser().getUserId()).isEqualTo("u1");
    }

    @Test
    void aCopyForAnotherUserIsReloaded() {
        redisData.put(KEY_U1_T1, sign(user("u2", "t1")));

        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(result.result().getUser().getUserId()).isEqualTo("u1");
    }

    @Test
    void aCopyForAnotherTenantIsReloaded() {
        redisData.put(KEY_U1_T1, sign(user("u1", "t2")));

        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(result.result().getUser().getTenantId()).isEqualTo("t1");
    }

    /**
     * 核对不通过的副本先删掉：重新加载的结果不是 {@code OK}（不写 Redis）时，它也不会留下来。
     */
    @Test
    void anUnusableCopyIsDeletedEvenWhenTheReloadIsNotOk() {
        redisData.put(KEY_U1_T1, sign(user("u2", "t1")));

        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", "t1", STABLE,
                loader(SignedSecurityContext.of(SecurityContextResult.Status.DISABLED)));

        assertThat(result.result().getStatus()).isEqualTo(SecurityContextResult.Status.DISABLED);
        assertThat(redisData).doesNotContainKey(KEY_U1_T1);
    }

    /**
     * 请求没带租户：键尾是 {@code _}，签名里的租户是 user 定的默认租户，读出时不核租户。
     */
    @Test
    void defaultTenantRequestCachesUnderUnderscoreAndVerifies() {
        SecurityUserCache cache = cache();
        cache.getSigned("u1", null, STABLE, loader(user("u1", "t1")));
        assertThat(redisData).containsOnlyKeys("fleet:security:sctx:stable:u1:0:_");

        ticker.advance(Duration.ofSeconds(31));
        SecurityUserCache.SignedContextResult fromRedis = cache.getSigned("u1", null, STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(fromRedis.result().getUser().getTenantId()).isEqualTo("t1");
    }

    @Test
    void aLocalHitNeedsNeitherRedisNorTheLoader() {
        SecurityUserCache cache = cache();
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));
        redisData.clear();
        ticker.advance(Duration.ofSeconds(29));

        SecurityUserCache.SignedContextResult hit = cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(1);
        assertThat(hit.result().getUser().getUserId()).isEqualTo("u1");
        assertThat(redisData).isEmpty();
    }

    @Test
    void bumpVersionInvalidatesBothFormats() {
        SecurityUserCache cache = cache();
        AtomicInteger unsignedLoads = new AtomicInteger();
        Supplier<SecurityContextResult> unsigned = () -> {
            unsignedLoads.incrementAndGet();
            return SecurityContextResult.ok(user("u1", "t1"));
        };
        cache.get("u1", "t1", STABLE, unsigned);
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        cache.bumpVersion("u1");
        cache.get("u1", "t1", STABLE, unsigned);
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(unsignedLoads).hasValue(2);
        assertThat(loads).hasValue(2);
        assertThat(redisData).containsEntry("fleet:security:ctx:v:u1", "1")
                .containsKeys("fleet:security:ctx:stable:u1:1:t1", "fleet:security:sctx:stable:u1:1:t1");
    }

    @Test
    void onlyOkResultsAreCached() {
        SecurityUserCache cache = cache();
        Supplier<SignedSecurityContext> disabled = loader(SignedSecurityContext.of(SecurityContextResult.Status.DISABLED));

        SecurityUserCache.SignedContextResult first = cache.getSigned("u2", null, STABLE, disabled);
        cache.getSigned("u2", null, STABLE, disabled);

        assertThat(first.result().getStatus()).isEqualTo(SecurityContextResult.Status.DISABLED);
        assertThat(first.signed().getStatus()).isEqualTo(SecurityContextResult.Status.DISABLED);
        assertThat(loads).hasValue(2);
        assertThat(redisData).isEmpty();
    }

    /**
     * 到期加 60 秒偏差的那一刻仍可用（与 {@code SignedContextCodecTest} 相同），所以多走 1 秒。
     */
    @Test
    void anExpiredCopyIsReloaded() {
        SecurityUserCache cache = cache();
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        Duration pastUsable = LAST_USABLE_MOMENT.plusSeconds(1);
        ticker.advance(pastUsable);
        clock.advance(pastUsable);
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        assertThat(loads).hasValue(2);
    }

    /**
     * 本地缓存时长配得比签名寿命长时，本地副本也只用到签名可用的最后一刻。
     */
    @Test
    void aLocalCopyIsNotUsedPastItsSignature() {
        SecurityUserCache cache = new SecurityUserCache(null, Duration.ofMinutes(10), Duration.ofMinutes(5), 10_000, ticker, codec);
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));

        ticker.advance(LAST_USABLE_MOMENT);
        clock.advance(LAST_USABLE_MOMENT);
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));
        assertThat(loads).as("最后一刻仍用本地副本").hasValue(1);

        ticker.advance(Duration.ofSeconds(1));
        clock.advance(Duration.ofSeconds(1));
        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));
        assertThat(loads).hasValue(2);
    }

    /**
     * 取不到公钥集合（user 的公钥接口不可用）是技术故障，不是副本不对：抛暂不可用，Redis 里的副本不删、也不重新加载
     * （终审 Important 5）。
     */
    @Test
    void keysUnavailableKeepsTheRedisCopyAndFailsAsUnavailable() {
        redisData.put(KEY_U1_T1, sign(user("u1", "t1")));
        SignedContextCodec blind = new SignedContextCodec((selector, context) -> {
            throw new KeySourceException("connection refused");
        }, TestTxnTokens.TRUST_DOMAIN, clock);
        SecurityUserCache cache = new SecurityUserCache(redis, Duration.ofSeconds(30), Duration.ofMinutes(5), 10_000, ticker, blind);

        assertThatThrownBy(() -> cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1"))))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(redisData).containsKey(KEY_U1_T1);
        assertThat(loads).hasValue(0);
    }

    /**
     * 加载器的结果验不过（这里是别的用户的）按技术故障处理：抛出，不进本地缓存，也不写 Redis。
     */
    @Test
    void aLoaderResultThatFailsVerificationIsATechnicalFailure() {
        SecurityUserCache cache = cache();

        assertThatThrownBy(() -> cache.getSigned("u1", "t1", STABLE, loader(user("u2", "t1"))))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(redisData).isEmpty();

        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));
        assertThat(loads).hasValue(2);
    }

    /**
     * 加载器给的是别的租户的（请求指定了 t1）：验不过，按技术故障处理。
     */
    @Test
    void aLoaderResultForAnotherTenantIsATechnicalFailure() {
        SecurityUserCache cache = cache();

        assertThatThrownBy(() -> cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t2"))))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(redisData).isEmpty();
    }

    /**
     * 灰度与稳定各存一份（同不签名的形式）：同一用户、同一租户，两条路由各加载一次。
     */
    @Test
    void signedRoutesAreCachedSeparately() {
        SecurityUserCache cache = cache();

        cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1")));
        cache.getSigned("u1", "t1", "canary-gray", loader(user("u1", "t1")));

        assertThat(loads).hasValue(2);
        assertThat(redisData).containsOnlyKeys(KEY_U1_T1, "fleet:security:sctx:canary-gray:u1:0:t1");
    }

    /**
     * 空白的租户与没带租户相同：键尾是 {@code _}，读出时不核租户。
     */
    @Test
    void aBlankTenantIsTheDefaultTenant() {
        SecurityUserCache.SignedContextResult result = cache().getSigned("u1", " ", STABLE, loader(user("u1", "t1")));

        assertThat(result.result().getUser().getTenantId()).isEqualTo("t1");
        assertThat(redisData).containsOnlyKeys("fleet:security:sctx:stable:u1:0:_");
    }

    @Test
    void routeIsRequiredForSignedContexts() {
        SecurityUserCache cache = cache();

        assertThatThrownBy(() -> cache.getSigned("u1", "t1", null, loader(user("u1", "t1"))))
                .isInstanceOf(NullPointerException.class);
        assertThat(loads).hasValue(0);
    }

    @Test
    void aCacheWithoutACodecRefusesSignedContexts() {
        SecurityUserCache cache = new SecurityUserCache(redis, Duration.ofSeconds(30));

        assertThatThrownBy(() -> cache.getSigned("u1", "t1", STABLE, loader(user("u1", "t1"))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(loads).hasValue(0);
    }

    private SecurityUserCache cache() {
        return new SecurityUserCache(redis, Duration.ofSeconds(30), Duration.ofMinutes(5), 10_000, ticker, codec);
    }

    /** 每次调用时现签（签发时刻取当时的时钟）。 */
    private Supplier<SignedSecurityContext> loader(SecurityUser user) {
        return () -> {
            loads.incrementAndGet();
            return SignedSecurityContext.ok(sign(user));
        };
    }

    private Supplier<SignedSecurityContext> loader(SignedSecurityContext result) {
        return () -> {
            loads.incrementAndGet();
            return result;
        };
    }

    private String sign(SecurityUser user) {
        return codec.encode(user, clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v1", tokens.signer());
    }

    private static SecurityUser user(String userId, String tenantId) {
        return SecurityUser.builder().userId(userId).username("name-" + userId).tenantId(tenantId).deptId("d1").dataScope("DEPT")
                .dataScopeDeptIds(List.of("d1")).authorities(List.of("a:b")).enabled(true).tenantIds(List.of(tenantId))
                .idpSubject("kc-" + userId).build();
    }

    /** 改载荷里的一个字符。 */
    private static String tamper(String jws) {
        String[] parts = jws.split("\\.");
        char[] payload = parts[1].toCharArray();
        payload[12] = payload[12] == 'A' ? 'B' : 'A';
        return parts[0] + "." + new String(payload) + "." + parts[2];
    }
}
