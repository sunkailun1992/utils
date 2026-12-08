package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.traffic.CanaryContext;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 事务令牌公钥集合的来源。
 */
public final class TxnJwkSources {

    private TxnJwkSources() {
    }

    /**
     * 用 {@link JWKSourceBuilder} 的缺省值包一层：缓存 5 分钟、刷新超时 15 秒、到期前 30 秒提前刷新、重取限频（30 秒内最多取两次）。
     * 遇到不认识的 {@code kid} 重取一次（轮换后新版本立即可用），30 秒内再遇到不认识的不再取（OIDC Core 第 10.1.1 节）。
     * 限频挡下时最近一次真的去取若是失败的，报公钥集合暂不可用，不当成不认识的钥（见 {@link #cached}）。
     *
     * @param http 内部 HTTP 客户端
     * @param lane 本实例泳道的灰度授权快照，每次取时调用（见 {@link RemoteTxnJwkSetSource}）
     * @return 从 user 取的公钥集合；用完要关（{@link java.io.Closeable}）
     */
    public static JWKSource<SecurityContext> remote(FleetInternalHttp http, Supplier<CanaryContext.Snapshot> lane) {
        return cached(new RemoteTxnJwkSetSource(http, lane));
    }

    /**
     * 给公钥集合的来源加上 {@link #remote} 所说的缓存、提前刷新与重取限频。
     *
     * <p>Nimbus 的限频层也挡缓存为空或到期时的阻塞加载：user 不可用期间每 30 秒只有前两次真的去取，其余抛
     * {@link RateLimitReachedException}。这时最近一次真的去取若是失败的，改抛 {@link JWKSetUnavailableException}，验证方报
     * {@code keys_unavailable}（技术故障），不当成不认识的钥（终审 Important 5）；最近一次取成功时照旧，由验证方报
     * {@code unknown_key}。</p>
     *
     * @param origin 每次调用都真的去取的来源
     * @return 带缓存与限频的公钥集合；用完要关（{@link Closeable}）
     */
    static JWKSource<SecurityContext> cached(JWKSetSource<SecurityContext> origin) {
        LastFetch lastFetch = new LastFetch(origin);
        return new UnavailableWhileFailing(JWKSourceBuilder.create(lastFetch).build(), lastFetch);
    }

    /**
     * 记下最近一次真的去取是否失败（被限频层挡下的不算取）。
     */
    private static final class LastFetch implements JWKSetSource<SecurityContext> {

        private final JWKSetSource<SecurityContext> origin;

        private volatile boolean failed;

        LastFetch(JWKSetSource<SecurityContext> origin) {
            this.origin = Objects.requireNonNull(origin, "origin");
        }

        @Override
        public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator refreshEvaluator, long currentTime, SecurityContext context)
                throws KeySourceException {
            try {
                JWKSet keys = origin.getJWKSet(refreshEvaluator, currentTime, context);
                failed = false;
                return keys;
            } catch (KeySourceException | RuntimeException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            origin.close();
        }
    }

    /**
     * 限频层挡下重取、而最近一次真的去取是失败的：报公钥集合暂不可用。
     *
     * @param cached    带缓存与限频的公钥集合
     * @param lastFetch 最近一次真的去取的结果
     */
    private record UnavailableWhileFailing(JWKSource<SecurityContext> cached, LastFetch lastFetch)
            implements JWKSource<SecurityContext>, Closeable {

        @Override
        public List<JWK> get(JWKSelector jwkSelector, SecurityContext context) throws KeySourceException {
            try {
                return cached.get(jwkSelector, context);
            } catch (RateLimitReachedException e) {
                if (lastFetch.failed) {
                    throw new JWKSetUnavailableException("最近一次取公钥集合失败，限频期内不再去取", e);
                }
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            if (cached instanceof Closeable closeable) {
                closeable.close();
            }
        }
    }
}
