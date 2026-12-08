package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.traffic.CanaryContext;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.proc.SecurityContext;
import io.micrometer.core.instrument.Metrics;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.text.ParseException;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 从 user 取事务令牌的公钥集合（计划取舍 9）：经内部 HTTP 客户端（mTLS）{@code GET} {@value TxnTokens#JWKS_PATH}。
 *
 * <p>按本实例所在的泳道取（任务 18 取舍，修正计划取舍 9）：在 {@code CanaryContext.callWith(本实例泳道的快照, …)} 里取。稳定实例的快照是
 * {@code null}，取稳定 user；灰度泳道实例（见 {@link com.kellen.http.internal.InstanceCanaryLane}）取本泳道的 user，选不到不回落。
 * 不看请求的灰度：公钥缓存是全局的，不能随触发它的那个请求走灰度。
 * 每次取的总时限是 5 秒（{@code TxnTokens#SERVICE_TIMEOUT}）。每次取按 {@code fleet.txn.jwks.fetches{result}} 计数；失败（含超时）以
 * {@link JWKSetUnavailableException} 交给 Nimbus 的缓存与限频层。
 * 缓存、提前刷新与重取限频由 {@link TxnJwkSources#remote} 加在外面，这里每次调用都真的去取。</p>
 */
public final class RemoteTxnJwkSetSource implements JWKSetSource<SecurityContext> {

    /** 取公钥集合的计数器。 */
    static final String METRIC = "fleet.txn.jwks.fetches";

    /** 公钥集合的媒体类型（RFC 7517 第 8.5 节）。 */
    private static final MediaType JWK_SET = MediaType.parseMediaType("application/jwk-set+json");

    private final RestClient client;

    private final Supplier<CanaryContext.Snapshot> lane;

    /**
     * 用内部 HTTP 客户端调 user。
     *
     * @param http 内部 HTTP 客户端
     * @param lane 本实例泳道的灰度授权快照（{@link com.kellen.http.internal.InstanceCanaryLane#snapshot()}），每次取时调用；稳定实例给 {@code null}
     */
    public RemoteTxnJwkSetSource(FleetInternalHttp http, Supplier<CanaryContext.Snapshot> lane) {
        this.client = http.restClient(TxnTokens.TOKEN_SERVICE, TxnTokens.SERVICE_TIMEOUT).build();
        this.lane = Objects.requireNonNull(lane, "lane");
    }

    /**
     * @param refreshEvaluator 不用（每次都取）
     * @param currentTime      不用
     * @param context          不用
     * @return user 发布的公钥集合（只留公钥部分）
     * @throws KeySourceException 取不到（含本实例泳道签不出授权、本泳道没有 user）或不是公钥集合
     */
    @Override
    public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator refreshEvaluator, long currentTime, SecurityContext context)
            throws KeySourceException {
        try {
            String body = CanaryContext.callWith(lane.get(), () -> client.get().uri(TxnTokens.JWKS_PATH)
                    .accept(JWK_SET, MediaType.APPLICATION_JSON).retrieve().body(String.class));
            JWKSet keys = JWKSet.parse(body).toPublicJWKSet();
            count("success");
            return keys;
        } catch (ParseException | RuntimeException e) {
            count("failure");
            throw new JWKSetUnavailableException("取 user 的事务令牌公钥集合失败", e);
        }
    }

    /**
     * 连接由内部 HTTP 客户端管理，这里没有要关的。
     */
    @Override
    public void close() {
    }

    private static void count(String result) {
        Metrics.globalRegistry.counter(METRIC, "result", result).increment();
    }
}
