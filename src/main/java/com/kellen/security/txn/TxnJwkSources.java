package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.traffic.CanaryContext;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;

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
     *
     * @param http 内部 HTTP 客户端
     * @param lane 本实例泳道的灰度授权快照，每次取时调用（见 {@link RemoteTxnJwkSetSource}）
     * @return 从 user 取的公钥集合；用完要关（{@link java.io.Closeable}）
     */
    public static JWKSource<SecurityContext> remote(FleetInternalHttp http, Supplier<CanaryContext.Snapshot> lane) {
        return JWKSourceBuilder.create(new RemoteTxnJwkSetSource(http, lane)).build();
    }
}
