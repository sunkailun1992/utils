package com.kellen.config.redis;

import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.test.containers.SharedRedis;
import com.kellen.test.containers.TestSecrets;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redisson.spring.starter.RedissonAutoConfigurationV4;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Redis 出故障时 utils 的 Redis 客户端多久失败、故障去掉后能不能回来：连 CI 里起的 Redis（{@link SharedRedis}），
 * 经 Toxiproxy 造卡住（回复全丢、连接不断）与断开。本机没有 Docker 时整类跳过。
 *
 * <p>Redisson 由 starter 的自动配置按 {@code spring.data.redis.*} 建出，超时用 Nacos 模板 {@code redis.yaml} 的值（命令 1 秒、
 * 连接 2 秒），再加 {@link RedissonRetryAutoConfiguration}（只重发一次，间隔 100–200 毫秒）：卡住时一次读要等两轮命令超时，
 * 约 2.2 秒，断言给到 3 秒。不加这项定制时 Redisson 缺省重发 4 次、间隔 0.5–2 秒，同样卡住要 9 到 12 秒。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisFailureIT {

    /** 卡住或断开后，一次读最多等多久就该失败。 */
    private static final Duration FAILURE_BOUND = Duration.ofSeconds(3);

    /** 两轮命令超时：卡住时第一次读超时后会重发一次，失败不会早于它。 */
    private static final Duration TWO_COMMAND_TIMEOUTS = Duration.ofSeconds(2);

    /** 故障去掉后，读写最多多久恢复。 */
    private static final Duration RECOVERY_BOUND = Duration.ofSeconds(10);

    private final SharedRedis redis = SharedRedis.shared();

    /** 与服务里同一套：starter 建 Redisson 与 StringRedisTemplate，utils 定制重发；连接经 Toxiproxy。 */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    RedissonAutoConfigurationV4.class, RedissonRetryAutoConfiguration.class))
            .withPropertyValues(
                    "spring.data.redis.host=" + redis.host(),
                    "spring.data.redis.port=" + redis.proxiedPort(),
                    "spring.data.redis.password=" + redis.password(),
                    "spring.data.redis.timeout=1s",
                    "spring.data.redis.connect-timeout=2s");

    @AfterEach
    void heal() {
        redis.heal();
    }

    @Test
    void aStuckCommandEndsWithinThreeSeconds() {
        runner.run(context -> {
            StringRedisTemplate template = context.getBean(StringRedisTemplate.class);
            String key = writtenKey(template);
            stick();

            long started = System.nanoTime();
            assertThatThrownBy(() -> template.opsForValue().get(key)).isInstanceOf(QueryTimeoutException.class);
            Duration took = since(started);

            report("卡住后读一个键，" + took.toMillis() + " 毫秒失败（按参数算约 2200 毫秒）");
            assertThat(took).as("第一次读超时后重发了一次").isGreaterThanOrEqualTo(TWO_COMMAND_TIMEOUTS);
            assertThat(took).as("3 秒内失败").isLessThan(FAILURE_BOUND);
        });
    }

    @Test
    void aCutConnectionFailsWithinTheSameBound() {
        runner.run(context -> {
            StringRedisTemplate template = context.getBean(StringRedisTemplate.class);
            String key = writtenKey(template);
            redis.proxy().disable();

            long started = System.nanoTime();
            assertThatThrownBy(() -> template.opsForValue().get(key)).isInstanceOf(DataAccessException.class);
            Duration took = since(started);

            report("断开后读一个键，" + took.toMillis() + " 毫秒失败");
            assertThat(took).isLessThan(FAILURE_BOUND);
        });
    }

    @Test
    void theUserCacheFallsBackToItsLoader() {
        runner.run(context -> {
            StringRedisTemplate template = context.getBean(StringRedisTemplate.class);
            writtenKey(template);
            SecurityUserCache cache = new SecurityUserCache(template, Duration.ofMinutes(1));
            SecurityUser user = new SecurityUser(TestSecrets.name("user-"), "redis-it", "tenant-redis-it", List.of());
            stick();

            long started = System.nanoTime();
            SecurityContextResult result = cache.get(user.getUserId(), user.getTenantId(), SecurityUserCache.route(null),
                    () -> SecurityContextResult.ok(user));
            Duration took = since(started);

            report("卡住时取业务上下文，" + took.toMillis() + " 毫秒后改用加载器的结果");
            assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
            assertThat(result.getUser()).isSameAs(user);
            assertThat(took).isLessThan(FAILURE_BOUND);
        });
    }

    /** 卡住、断开各来一次：每次先确认读失败，{@link SharedRedis#heal()} 后同一个客户端在限定时间内又能读写。 */
    @Test
    void itWorksAgainAfterHealing() {
        runner.run(context -> {
            StringRedisTemplate template = context.getBean(StringRedisTemplate.class);
            String key = writtenKey(template);

            stick();
            assertThatThrownBy(() -> template.opsForValue().get(key)).isInstanceOf(DataAccessException.class);
            redis.heal();
            awaitReadsAndWrites(template, key, "卡住");

            redis.proxy().disable();
            assertThatThrownBy(() -> template.opsForValue().get(key)).isInstanceOf(DataAccessException.class);
            redis.heal();
            awaitReadsAndWrites(template, key, "断开");
        });
    }

    /** 先写一个键再读回：连接都建好、读写正常，之后的失败只能是故障造成的。 */
    private static String writtenKey(StringRedisTemplate template) {
        String key = TestSecrets.name("redis-it-");
        template.opsForValue().set(key, "before-the-fault");
        assertThat(template.opsForValue().get(key)).isEqualTo("before-the-fault");
        return key;
    }

    private void stick() throws IOException {
        redis.proxy().toxics().timeout("stuck", ToxicDirection.DOWNSTREAM, 0);
    }

    /** 每次写一个新值再读回，读到的必须是刚写的：连接上请求与回复错位时读到的会是别的值。 */
    private static void awaitReadsAndWrites(StringRedisTemplate template, String key, String fault) {
        long started = System.nanoTime();
        await().atMost(RECOVERY_BOUND).pollInterval(Duration.ofMillis(100)).ignoreExceptions().untilAsserted(() -> {
            String value = TestSecrets.name("after-");
            template.opsForValue().set(key, value);
            assertThat(template.opsForValue().get(key)).isEqualTo(value);
        });
        report(fault + "去掉后 " + since(started).toMillis() + " 毫秒读写恢复");
    }

    /** 实测值打一行：构建把以“实测 ”开头的标准输出转到构建日志，CI 日志里看得到。 */
    private static void report(String measurement) {
        System.out.println("实测 RedisFailureIT " + measurement);
    }

    private static Duration since(long startedNanos) {
        return Duration.ofNanos(System.nanoTime() - startedNanos);
    }
}
