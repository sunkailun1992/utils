package com.kellen.config.redis;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.config.BaseConfig;
import org.redisson.config.Config;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Redisson 的重发（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）：Redis 卡住时一条命令不能像缺省那样重发 4 次、拖到约 20 秒。
 * starter 按 {@code spring.data.redis.*} 建出的单机、哨兵、集群三种配置，定制以后都只重发 1 次，间隔 100–200 毫秒。
 */
class RedissonRetryAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RedissonRetryAutoConfiguration.class));

    @ParameterizedTest
    @EnumSource(Topology.class)
    void singleSentinelAndClusterRetryOnce(Topology topology) {
        Config config = new Config();
        BaseConfig<?> servers = topology.configure(config);
        assertThat(servers.getRetryAttempts()).as("Redisson 缺省重发 4 次").isEqualTo(4);

        runner.run(context -> context.getBean(RedissonAutoConfigurationCustomizer.class).customize(config));

        assertThat(servers.getRetryAttempts()).isEqualTo(1);
        for (int i = 0; i < 100; i++) {
            assertThat(servers.getRetryDelay().calcDelay(0)).isBetween(Duration.ofMillis(100), Duration.ofMillis(200));
        }
    }

    /** starter 能建出的三种拓扑；地址只是占位，不连 Redis。 */
    enum Topology {

        SINGLE {
            @Override
            BaseConfig<?> configure(Config config) {
                return config.useSingleServer().setAddress("redis://127.0.0.1:6379");
            }
        },

        SENTINEL {
            @Override
            BaseConfig<?> configure(Config config) {
                return config.useSentinelServers().setMasterName("mymaster").addSentinelAddress("redis://127.0.0.1:26379");
            }
        },

        CLUSTER {
            @Override
            BaseConfig<?> configure(Config config) {
                return config.useClusterServers().addNodeAddress("redis://127.0.0.1:7000");
            }
        };

        abstract BaseConfig<?> configure(Config config);
    }
}
