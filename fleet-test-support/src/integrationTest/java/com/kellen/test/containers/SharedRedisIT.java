package com.kellen.test.containers;

import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 共用 Redis 的探针：直连端口与代理端口通到同一个 Redis；{@link SharedRedis#heal()} 去掉卡住与断开，代理端口又能用。
 */
@Testcontainers(disabledWithoutDocker = true)
class SharedRedisIT {

    /** 探针客户端等回复、等连接的时限（毫秒）：故障没去干净时几秒内失败，不会挂住。 */
    private static final int PROBE_TIMEOUT_MILLIS = 5_000;

    private final SharedRedis redis = SharedRedis.shared();

    @AfterEach
    void heal() {
        redis.heal();
    }

    @Test
    void bothPortsReachTheSameRedis() {
        String key = TestSecrets.name("shared-redis-");
        RedissonClient direct = client(redis.port());
        RedissonClient proxied = client(redis.proxiedPort());
        try {
            direct.getBucket(key, StringCodec.INSTANCE).set("written-directly");

            assertThat(proxied.<String>getBucket(key, StringCodec.INSTANCE).get()).isEqualTo("written-directly");
        } finally {
            proxied.shutdown();
            direct.shutdown();
        }
    }

    @Test
    void healRemovesEveryFault() throws IOException {
        redis.proxy().toxics().timeout("stuck", ToxicDirection.DOWNSTREAM, 0);
        redis.proxy().disable();

        redis.heal();

        assertThat(redis.proxy().toxics().getAll()).isEmpty();
        assertThat(redis.proxy().isEnabled()).isTrue();
        String key = TestSecrets.name("shared-redis-");
        RedissonClient proxied = client(redis.proxiedPort());
        try {
            proxied.getBucket(key, StringCodec.INSTANCE).set("through-the-proxy");

            assertThat(proxied.<String>getBucket(key, StringCodec.INSTANCE).get()).isEqualTo("through-the-proxy");
        } finally {
            proxied.shutdown();
        }
    }

    private RedissonClient client(int port) {
        Config config = new Config().setPassword(redis.password());
        config.useSingleServer()
                .setAddress("redis://" + redis.host() + ":" + port)
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(0)
                .setConnectTimeout(PROBE_TIMEOUT_MILLIS)
                .setTimeout(PROBE_TIMEOUT_MILLIS)
                .setRetryAttempts(0);
        return Redisson.create(config);
    }
}
