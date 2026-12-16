package com.kellen.config.redis;

import org.redisson.config.BaseConfig;
import org.redisson.config.Config;
import org.redisson.config.EqualJitterDelay;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

import java.time.Duration;

/**
 * Redisson 的重发（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）：缺省每条命令等 3 秒、失败再重发 4 次，Redis 卡住时一条命令
 * 最坏约 20 秒。这里改成只重发 1 次，间隔 100–200 毫秒（{@link EqualJitterDelay}：基准与上限都是 200 毫秒，取一半加随机的另一半）。
 *
 * <p>命令超时和连接超时不在这里设：starter 从 {@code spring.data.redis.timeout}、{@code connect-timeout} 带过去（Nacos {@code redis.yaml}
 * 里是 1 秒、2 秒），按这两个值，Redis 卡住时一条命令最坏约 2.2 秒。只处理 starter 按 {@code spring.data.redis.*} 能建出的单机、哨兵、
 * 集群三种配置；服务自己用 {@code spring.redisson.config} 写了别的拓扑时不改。</p>
 *
 * @author 孙凯伦
 */
@AutoConfiguration(beforeName = {
        "org.redisson.spring.starter.RedissonAutoConfigurationV2",
        "org.redisson.spring.starter.RedissonAutoConfigurationV4"})
@ConditionalOnClass(RedissonAutoConfigurationCustomizer.class)
public class RedissonRetryAutoConfiguration {

    /** 失败以后再发几次。 */
    static final int RETRY_ATTEMPTS = 1;

    /** 重发间隔的基准与上限：第一次重发等 100–200 毫秒。 */
    static final Duration RETRY_DELAY = Duration.ofMillis(200);

    /**
     * 由 Spring Boot 按自动配置加载。
     */
    public RedissonRetryAutoConfiguration() {
    }

    /**
     * 把 starter 建好的配置改成只重发 1 次、间隔 100–200 毫秒。
     *
     * @return Redisson 配置定制
     */
    @Bean
    public RedissonAutoConfigurationCustomizer fleetRedissonRetryCustomizer() {
        return config -> {
            BaseConfig<?> servers = servers(config);
            if (servers != null) {
                servers.setRetryAttempts(RETRY_ATTEMPTS);
                servers.setRetryDelay(new EqualJitterDelay(RETRY_DELAY, RETRY_DELAY));
            }
        };
    }

    private static BaseConfig<?> servers(Config config) {
        if (config.isSingleConfig()) {
            return config.useSingleServer();
        }
        if (config.isSentinelConfig()) {
            return config.useSentinelServers();
        }
        if (config.isClusterConfig()) {
            return config.useClusterServers();
        }
        return null;
    }
}
