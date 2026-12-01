package com.kellen.security.oauth2;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.kellen.utils.json.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 业务安全上下文的两级缓存：本地 Caffeine → Redis → 加载器（Dubbo 调 user 服务）。
 *
 * <p>按路由分开存：稳定流量一份，每个灰度标签各一份（{@link #route(String)}）。未命中时加载器经 Dubbo 调 user 的
 * {@code resolve}，按同一份灰度授权路由到灰度或稳定的 user；共用一份副本时，灰度算出的权限与活动租户会被稳定实例拿去用，
 * 反过来也一样。依据 Google SRE Workbook 第 16 章“Dependencies and Isolation”（灰度组与对照组共用的后端或数据存储，会让有问题的灰度影响对照组），
 * 以及 Cloudflare Workers 的缓存键默认带 Worker 版本。灰度核验没通过、随后会被拒绝的请求由 {@link FleetJwtAuthenticationConverter}
 * 绕开本缓存：灰度实例上它们没有灰度上下文，结果却可能由灰度代码算出。</p>
 *
 * <p>本地缓存的键是 {@code <userId>:<租户或_>:<路由>}，过期前不访问 Redis。Redis 的键带路由与用户版本号
 * {@code fleet:security:ctx:<路由>:<userId>:<版本>:<租户或_>}；路由只会是 {@code stable} 或 {@code canary-<标签>}，
 * 不会与版本键 {@code fleet:security:ctx:v:<userId>} 同前缀。版本键两路共用，由 user 服务在改动用户时调用
 * {@link #bumpVersion(String)} 自增：本实例各路由立刻失效，其他实例在本地缓存过期后读到新版本。版本键不设过期，
 * 避免过期后版本归零又命中同号旧数据。Redis 副本与 Keycloak 访问令牌同寿（5 分钟）：自增失败时，各实例最多 Redis 时长
 * 加本地时长后读到改动。</p>
 *
 * <p>滚动升级：2.1.1 及更早的实例读写 {@code fleet:security:ctx:<userId>:<版本>:<租户或_>}，与新格式互不读取、互不改写；
 * 版本键共用，user 的改动对两种格式都生效。升级完成后旧格式的副本没人再写，5 分钟内自然过期。</p>
 *
 * <p>只缓存加载成功的结果；用户不存在、停用、租户被拒每次都重新确认。Redis 不可用时直接走加载器，不影响请求。</p>
 *
 * @author 孙凯伦
 */
public class SecurityUserCache {

    /**
     * 业务上下文键前缀。
     */
    static final String KEY_PREFIX = "fleet:security:ctx:";

    /**
     * 版本键前缀。
     */
    static final String VERSION_KEY_PREFIX = KEY_PREFIX + "v:";

    /**
     * 稳定流量的路由段。
     */
    static final String STABLE_ROUTE = "stable";

    /**
     * 灰度路由段的前缀，后接灰度标签；有这个前缀，路由段就不会是版本键里的 {@code v}。
     */
    static final String CANARY_ROUTE_PREFIX = "canary-";

    /**
     * 本地缓存上限。
     */
    static final long DEFAULT_MAXIMUM_SIZE = 10_000;

    /**
     * Redis 副本的存活时长：与 github-dev 域的访问令牌寿命（Keycloak 缺省 5 分钟）相同，版本自增失败时旧副本不会比一张令牌活得更久。
     */
    static final Duration DEFAULT_REDIS_TTL = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(SecurityUserCache.class);

    private final StringRedisTemplate redis;

    private final Duration redisTtl;

    private final Duration localTtl;

    private final Cache<String, SecurityContextResult> local;

    /**
     * 构造缓存：Redis 副本 5 分钟、本地上限 10000 条。
     *
     * @param redis    Redis 客户端，可为 null（只用本地缓存）
     * @param localTtl 本地缓存时长
     */
    public SecurityUserCache(StringRedisTemplate redis, Duration localTtl) {
        this(redis, localTtl, DEFAULT_REDIS_TTL, DEFAULT_MAXIMUM_SIZE, Ticker.systemTicker());
    }

    SecurityUserCache(StringRedisTemplate redis, Duration localTtl, Duration redisTtl, long maximumSize, Ticker ticker) {
        this.redis = redis;
        this.redisTtl = Objects.requireNonNull(redisTtl, "redisTtl");
        this.localTtl = Objects.requireNonNull(localTtl, "localTtl");
        this.local = Caffeine.newBuilder().ticker(ticker).expireAfterWrite(localTtl).maximumSize(maximumSize).build();
    }

    /**
     * 按当前请求的灰度标签取缓存的路由段：没有灰度授权为 {@code stable}，否则为 {@code canary-<标签>}。
     * 标签已由 {@code CanaryGrant} 校验为小写字母、数字与连字符，可以直接放进键里。
     *
     * @param canaryTag 灰度标签，没有灰度授权时为 null
     * @return 路由段
     */
    public static String route(String canaryTag) {
        return canaryTag == null ? STABLE_ROUTE : CANARY_ROUTE_PREFIX + canaryTag;
    }

    /**
     * 取用户在指定活动租户、指定路由下的业务上下文。
     *
     * @param userId   用户 ID
     * @param tenantId 请求头指定的租户，为空表示默认租户
     * @param route    路由段，取 {@link #route(String)} 的结果，不能为 null
     * @param loader   缓存未命中时的加载器，须与选路由时处在同一份灰度上下文里
     * @return 加载结果
     */
    public SecurityContextResult get(String userId, String tenantId, String route, Supplier<SecurityContextResult> loader) {
        Objects.requireNonNull(route, "route");
        String localKey = userId + ":" + tenantPart(tenantId) + ":" + route;
        SecurityContextResult cached = local.getIfPresent(localKey);
        if (cached != null) {
            return cached;
        }
        String redisKey = redisKey(route, userId, tenantId);
        if (redisKey != null) {
            SecurityContextResult shared = readRedis(redisKey);
            if (shared != null) {
                local.put(localKey, shared);
                return shared;
            }
        }
        SecurityContextResult loaded = Objects.requireNonNull(loader.get(), "loader result");
        if (loaded.getStatus() == SecurityContextResult.Status.OK) {
            local.put(localKey, loaded);
            if (redisKey != null) {
                writeRedis(redisKey, loaded);
            }
        }
        return loaded;
    }

    /**
     * 用户改动后换版本：本实例该用户的各路由立刻失效，其他实例在本地缓存过期后失效。Redis 自增失败时版本没变，本实例与其他实例
     * 都会继续读到同版本号下的旧副本，最多 Redis 时长加本地时长后才读到改动。
     *
     * @param userId 用户 ID
     */
    public void bumpVersion(String userId) {
        local.asMap().keySet().removeIf(key -> key.startsWith(userId + ":"));
        if (redis == null) {
            return;
        }
        try {
            redis.opsForValue().increment(VERSION_KEY_PREFIX + userId);
        } catch (RuntimeException ex) {
            log.warn("安全上下文版本自增失败，各实例最多 {} 秒后读到改动（Redis 副本 {} 秒加本地缓存 {} 秒）：{}",
                    redisTtl.plus(localTtl).toSeconds(), redisTtl.toSeconds(), localTtl.toSeconds(), ex.getMessage());
        }
    }

    private String redisKey(String route, String userId, String tenantId) {
        if (redis == null) {
            return null;
        }
        try {
            String version = redis.opsForValue().get(VERSION_KEY_PREFIX + userId);
            return KEY_PREFIX + route + ":" + userId + ":" + (version == null ? "0" : version) + ":" + tenantPart(tenantId);
        } catch (RuntimeException ex) {
            log.warn("读取安全上下文版本失败，本次直接加载：{}", ex.getMessage());
            return null;
        }
    }

    private SecurityContextResult readRedis(String key) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? null : JsonUtil.toBean(json, SecurityContextResult.class);
        } catch (RuntimeException ex) {
            log.warn("读取安全上下文缓存失败，本次直接加载：{}", ex.getMessage());
            return null;
        }
    }

    private void writeRedis(String key, SecurityContextResult result) {
        try {
            redis.opsForValue().set(key, JsonUtil.toJsonStr(result), redisTtl);
        } catch (RuntimeException ex) {
            log.warn("写入安全上下文缓存失败：{}", ex.getMessage());
        }
    }

    private static String tenantPart(String tenantId) {
        return tenantId == null || tenantId.isBlank() ? "_" : tenantId;
    }
}
