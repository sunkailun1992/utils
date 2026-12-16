package com.kellen.http.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 内部 HTTP 客户端（{@link FleetInternalHttp}）的各段超时与连接池，键前缀 {@code fleet.http.internal}。建客户端时读一次，改了要重启服务；
 * 不随 {@code fleet.resilience.mode} 变：开关只管熔断和调用方并发上限。
 *
 * @param connectTimeout        建一条连接最多等多久，两种客户端都用；默认 2 秒
 * @param readTimeout           {@code RestClient} 一次调用从发出请求到读完应答的总时限，调用处没另给时用它；默认 5 秒
 * @param responseHeaderTimeout {@code WebClient} 过了熔断以后最多等多久收到响应头（排队取连接、建连接都算在内），超时算目标的失败；
 *                              默认 8 秒
 * @param bodyGapTimeout        {@code WebClient} 收到响应头以后，最多多久没收到正文数据（第一段也算）就结束，不计入熔断；默认 45 秒
 * @param maxConnections        {@code WebClient} 对目标服务每个实例最多开多少条连接（连接池按实例地址分），也就是它的并发上限；
 *                              不用 {@code fleet.resilience.max-concurrent-calls}；默认 50
 * @param acquireTimeout        {@code WebClient} 连接都占着时最多排队等多久，等不到就拒绝，不计入熔断；默认 1 秒
 */
@ConfigurationProperties("fleet.http.internal")
public record FleetInternalHttpProperties(
        @DefaultValue("2s") Duration connectTimeout, @DefaultValue("5s") Duration readTimeout,
        @DefaultValue("8s") Duration responseHeaderTimeout, @DefaultValue("45s") Duration bodyGapTimeout,
        @DefaultValue("50") int maxConnections, @DefaultValue("1s") Duration acquireTimeout) {

    private static final String PREFIX = "fleet.http.internal.";

    /**
     * 校验取值：时长都要大于 0，连接数至少 1。不合法时启动失败，消息里只写键名。
     */
    public FleetInternalHttpProperties {
        requirePositive(connectTimeout, "connect-timeout");
        requirePositive(readTimeout, "read-timeout");
        requirePositive(responseHeaderTimeout, "response-header-timeout");
        requirePositive(bodyGapTimeout, "body-gap-timeout");
        requirePositive(acquireTimeout, "acquire-timeout");
        if (maxConnections < 1) {
            throw new IllegalArgumentException(PREFIX + "max-connections 至少为 1");
        }
    }

    private static void requirePositive(Duration value, String key) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(PREFIX + key + " 必须大于 0");
        }
    }
}
