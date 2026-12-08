package com.kellen.security.oauth2;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.kellen.security.txn.SignedContextCodec;
import com.kellen.security.txn.TxnTokenRejectedException;
import com.kellen.utils.json.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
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
 * <p>签名的形式（第三期，{@link #getSigned}）：值是 user 签的业务上下文的 JWS 原文（{@link SignedSecurityContext}），Redis 键
 * {@code fleet:security:sctx:<路由>:<userId>:<版本>:<租户或_>}，与不签名的形式分开、共用版本键，寿命同样 5 分钟（与签名同寿）。
 * 不论来自 Redis 还是加载器，都先用 {@link SignedContextCodec} 核对签名、有效期、用户与（请求带了时的）租户再用：Redis 副本验不过就删掉、
 * 重新加载；加载器的结果验不过按暂不可用处理。请求没带租户时键尾是 {@code _}，签名里的租户由 user 定，读出时不核租户。本地缓存存验过的
 * 结果，键与不签名的形式分开，最多用到签名可用的最后一刻，不论本地缓存时长配多长。</p>
 *
 * @author 孙凯伦
 */
public class SecurityUserCache {

    /**
     * 业务上下文键前缀。
     */
    static final String KEY_PREFIX = "fleet:security:ctx:";

    /**
     * 签名业务上下文的键前缀（第三期）。
     */
    static final String SIGNED_KEY_PREFIX = "fleet:security:sctx:";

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

    private final Cache<String, SignedEntry> signedLocal;

    private final SignedContextCodec codec;

    /**
     * 构造缓存：Redis 副本 5 分钟、本地上限 10000 条；不缓存签名的形式。
     *
     * @param redis    Redis 客户端，可为 null（只用本地缓存）
     * @param localTtl 本地缓存时长
     */
    public SecurityUserCache(StringRedisTemplate redis, Duration localTtl) {
        this(redis, localTtl, null);
    }

    /**
     * 构造缓存：Redis 副本 5 分钟、本地上限 10000 条，两种形式都缓存。
     *
     * @param redis    Redis 客户端，可为 null（只用本地缓存）
     * @param localTtl 本地缓存时长
     * @param codec    核对签名业务上下文的核对器；为空时 {@link #getSigned} 不可用
     */
    public SecurityUserCache(StringRedisTemplate redis, Duration localTtl, SignedContextCodec codec) {
        this(redis, localTtl, DEFAULT_REDIS_TTL, DEFAULT_MAXIMUM_SIZE, Ticker.systemTicker(), codec);
    }

    SecurityUserCache(StringRedisTemplate redis, Duration localTtl, Duration redisTtl, long maximumSize, Ticker ticker) {
        this(redis, localTtl, redisTtl, maximumSize, ticker, null);
    }

    SecurityUserCache(StringRedisTemplate redis, Duration localTtl, Duration redisTtl, long maximumSize, Ticker ticker,
                      SignedContextCodec codec) {
        this.redis = redis;
        this.redisTtl = Objects.requireNonNull(redisTtl, "redisTtl");
        this.localTtl = Objects.requireNonNull(localTtl, "localTtl");
        this.local = Caffeine.newBuilder().ticker(ticker).expireAfterWrite(localTtl).maximumSize(maximumSize).build();
        this.signedLocal = Caffeine.newBuilder().ticker(ticker).expireAfterWrite(localTtl).maximumSize(maximumSize).build();
        this.codec = codec;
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
        String localKey = localKey(userId, tenantId, route);
        SecurityContextResult cached = local.getIfPresent(localKey);
        if (cached != null) {
            return cached;
        }
        String redisKey = redisKey(KEY_PREFIX, route, userId, tenantId);
        if (redisKey != null) {
            SecurityContextResult shared = readUnsigned(redisKey);
            if (shared != null) {
                local.put(localKey, shared);
                return shared;
            }
        }
        SecurityContextResult loaded = Objects.requireNonNull(loader.get(), "loader result");
        if (loaded.getStatus() == SecurityContextResult.Status.OK) {
            local.put(localKey, loaded);
            if (redisKey != null) {
                writeRedis(redisKey, () -> JsonUtil.toJsonStr(loaded));
            }
        }
        return loaded;
    }

    /**
     * 取用户在指定活动租户、指定路由下签名的业务上下文（第三期）。
     *
     * @param userId   用户 ID
     * @param tenantId 请求头指定的租户，为空表示默认租户（读出时不核租户，默认租户由 user 定）
     * @param route    路由段，取 {@link #route(String)} 的结果，不能为 null
     * @param loader   缓存未命中时的加载器（凭事务令牌向 user 取），须与选路由时处在同一份灰度上下文里
     * @return 结果与 user 给的原样；结果为 {@code OK} 时用户取自验过的签名
     * @throws FleetSecurityContextUnavailableException 加载器给出的签名业务上下文验不过，或取不到公钥集合（这时 Redis 里的副本不删、
     *                                                  也不重新加载）
     * @throws IllegalStateException                    构造时没有给核对器
     */
    public SignedContextResult getSigned(String userId, String tenantId, String route, Supplier<SignedSecurityContext> loader) {
        Objects.requireNonNull(route, "route");
        if (codec == null) {
            throw new IllegalStateException("缓存没有配核对签名业务上下文的 SignedContextCodec");
        }
        String expectedTenant = tenantId == null || tenantId.isBlank() ? null : tenantId;
        String localKey = localKey(userId, tenantId, route);
        SignedEntry cached = signedLocal.getIfPresent(localKey);
        if (cached != null) {
            if (codec.usable(cached.verified())) {
                return cached.result();
            }
            signedLocal.invalidate(localKey);
        }
        String redisKey = redisKey(SIGNED_KEY_PREFIX, route, userId, tenantId);
        if (redisKey != null) {
            String shared = readRedis(redisKey);
            if (shared != null) {
                Optional<SignedContextCodec.Verified> verified = verify(shared, userId, expectedTenant);
                if (verified.isPresent()) {
                    return remember(localKey, SignedSecurityContext.ok(shared), verified.get());
                }
                log.warn("Redis 里的签名业务上下文核对不通过（签名、有效期、用户或租户不对），删掉后重新加载");
                deleteRedis(redisKey);
            }
        }
        SignedSecurityContext loaded = Objects.requireNonNull(loader.get(), "loader result");
        if (loaded.getStatus() != SecurityContextResult.Status.OK) {
            return new SignedContextResult(SecurityContextResult.of(loaded.getStatus()), loaded);
        }
        SignedContextCodec.Verified verified = verify(loaded.getJws(), userId, expectedTenant).orElseThrow(() -> {
            log.warn("user 返回的签名业务上下文核对不通过（签名、有效期、用户或租户不对），按暂不可用处理");
            return new FleetSecurityContextUnavailableException("user 返回的签名业务上下文核对不通过", null);
        });
        SignedContextResult result = remember(localKey, loaded, verified);
        if (redisKey != null) {
            writeRedis(redisKey, loaded::getJws);
        }
        return result;
    }

    /**
     * 核对签名业务上下文；取不到公钥集合时按暂不可用抛出：副本本身没问题，不删也不重新加载（终审 Important 5）。
     */
    private Optional<SignedContextCodec.Verified> verify(String jws, String userId, String expectedTenant) {
        try {
            return codec.verify(jws, userId, expectedTenant);
        } catch (TxnTokenRejectedException e) {
            throw new FleetSecurityContextUnavailableException("取不到 user 的公钥集合，签名业务上下文暂时核对不了", e);
        }
    }

    /**
     * 用户改动后换版本：本实例该用户的各路由立刻失效，其他实例在本地缓存过期后失效。Redis 自增失败时版本没变，本实例与其他实例
     * 都会继续读到同版本号下的旧副本，最多 Redis 时长加本地时长后才读到改动。
     *
     * @param userId 用户 ID
     */
    public void bumpVersion(String userId) {
        String prefix = userId + ":";
        local.asMap().keySet().removeIf(key -> key.startsWith(prefix));
        signedLocal.asMap().keySet().removeIf(key -> key.startsWith(prefix));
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

    private SignedContextResult remember(String localKey, SignedSecurityContext signed, SignedContextCodec.Verified verified) {
        SignedContextResult result = new SignedContextResult(SecurityContextResult.ok(verified.user()), signed);
        signedLocal.put(localKey, new SignedEntry(result, verified));
        return result;
    }

    private static String localKey(String userId, String tenantId, String route) {
        return userId + ":" + tenantPart(tenantId) + ":" + route;
    }

    private String redisKey(String prefix, String route, String userId, String tenantId) {
        if (redis == null) {
            return null;
        }
        try {
            String version = redis.opsForValue().get(VERSION_KEY_PREFIX + userId);
            return prefix + route + ":" + userId + ":" + (version == null ? "0" : version) + ":" + tenantPart(tenantId);
        } catch (RuntimeException ex) {
            log.warn("读取安全上下文版本失败，本次直接加载：{}", ex.getMessage());
            return null;
        }
    }

    private SecurityContextResult readUnsigned(String key) {
        String json = readRedis(key);
        try {
            return json == null ? null : JsonUtil.toBean(json, SecurityContextResult.class);
        } catch (RuntimeException ex) {
            log.warn("读取安全上下文缓存失败，本次直接加载：{}", ex.getMessage());
            return null;
        }
    }

    private String readRedis(String key) {
        try {
            return redis.opsForValue().get(key);
        } catch (RuntimeException ex) {
            log.warn("读取安全上下文缓存失败，本次直接加载：{}", ex.getMessage());
            return null;
        }
    }

    private void writeRedis(String key, Supplier<String> value) {
        try {
            redis.opsForValue().set(key, value.get(), redisTtl);
        } catch (RuntimeException ex) {
            log.warn("写入安全上下文缓存失败：{}", ex.getMessage());
        }
    }

    private void deleteRedis(String key) {
        try {
            redis.delete(key);
        } catch (RuntimeException ex) {
            log.warn("删除核对不通过的安全上下文缓存失败：{}", ex.getMessage());
        }
    }

    private static String tenantPart(String tenantId) {
        return tenantId == null || tenantId.isBlank() ? "_" : tenantId;
    }

    /**
     * {@link #getSigned} 的结果。
     *
     * @param result 业务上下文；状态为 {@code OK} 时用户取自验过的签名
     * @param signed user 给的原样（状态为 {@code OK} 时带 JWS）
     */
    public record SignedContextResult(SecurityContextResult result, SignedSecurityContext signed) {
    }

    /**
     * 本地缓存里验过的签名业务上下文。
     *
     * @param result   结果
     * @param verified 核对结果（含可用到的最后一刻）
     */
    private record SignedEntry(SignedContextResult result, SignedContextCodec.Verified verified) {
    }
}
