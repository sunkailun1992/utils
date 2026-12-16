package com.kellen.resilience;

import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 熔断与并发上限的一组配置（Nacos {@code traffic-governance.yaml} 的 {@code fleet.resilience}，设计稿“开关与配置”）：
 * 整组一次读成不可变快照，校验通过才换上。
 *
 * <p>个别目标另设时写法与全局相同：{@code targets."[目标名]".breaker.*} 与 {@code targets."[目标名]".max-concurrent-calls}，
 * 没写的项继承全局。接口全名带点，键要写成 {@code "[全名]"}。</p>
 *
 * @param mode                  档位
 * @param defaults              全局阈值，没有单独设置的目标都用它
 * @param maxConcurrentRequests Dubbo 提供方每个进程同时处理的请求上限
 * @param targets               单独设置的目标，键是目标名（Dubbo 接口全名或 HTTP 服务名）
 */
public record ResilienceSettings(ResilienceMode mode, Limits defaults, int maxConcurrentRequests, Map<String, Limits> targets) {

    /** 配置前缀。 */
    public static final String PREFIX = "fleet.resilience";

    private static final Limits DESIGN_LIMITS = new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50);

    private static final int DESIGN_MAX_CONCURRENT_REQUESTS = 32;

    /** 没有配置时的一组：{@link ResilienceMode#OFF}，其余是设计稿的缺省值。 */
    public static final ResilienceSettings DISABLED =
            new ResilienceSettings(ResilienceMode.OFF, DESIGN_LIMITS, DESIGN_MAX_CONCURRENT_REQUESTS, Map.of());

    private static final int MAX_WINDOW = 1000;

    private static final int MAX_CONCURRENCY = 10_000;

    private static final Duration MIN_OPEN_DURATION = Duration.ofMillis(100);

    private static final Duration MAX_OPEN_DURATION = Duration.ofMinutes(10);

    /**
     * 构造一组配置；只查非空，取值范围由 {@link #read} 校验。
     *
     * @param mode                  档位
     * @param defaults              全局阈值
     * @param maxConcurrentRequests 提供方每个进程的并发上限
     * @param targets               单独设置的目标（复制一份，之后不再读）
     */
    public ResilienceSettings {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(defaults, "defaults");
        targets = Map.copyOf(targets);
    }

    /**
     * 统计窗口的类型。
     */
    public enum WindowType {

        /** 最近若干次调用。 */
        COUNT,

        /** 最近若干秒内的调用。 */
        TIME
    }

    /**
     * 一个目标的熔断阈值与调用方并发上限。
     *
     * @param windowType         统计窗口的类型
     * @param windowSize         窗口大小：按次数时是次数，按时间时是秒数
     * @param minimumCalls       窗口里至少有这么多次调用才计算失败率
     * @param failureRate        失败率达到这个百分比就打开
     * @param openDuration       打开后多久转为试探
     * @param maxConcurrentCalls 调用方对这个目标同时进行的调用上限
     */
    public record Limits(WindowType windowType, int windowSize, int minimumCalls, float failureRate,
                         Duration openDuration, int maxConcurrentCalls) {

        /**
         * 构造一组阈值；只查非空，取值范围由 {@link ResilienceSettings#read} 校验。
         *
         * @param windowType         统计窗口的类型
         * @param windowSize         窗口大小
         * @param minimumCalls       最少调用次数
         * @param failureRate        失败率阈值（百分比）
         * @param openDuration       打开时长
         * @param maxConcurrentCalls 调用方并发上限
         */
        public Limits {
            Objects.requireNonNull(windowType, "windowType");
            Objects.requireNonNull(openDuration, "openDuration");
        }
    }

    /**
     * 从环境读整组配置。没有 {@code fleet.resilience} 时返回 {@link #DISABLED}；写了配置而没写档位时也按 {@link ResilienceMode#OFF}。
     *
     * @param environment 环境（启动时或 Nacos 推送后的同一份快照）
     * @return 读出的配置
     * @throws InvalidResilienceSettingsException 有值认不出、超出范围或彼此矛盾；消息只写键名
     */
    public static ResilienceSettings read(Environment environment) {
        RawSettings raw;
        try {
            raw = bind(environment, BindHandler.DEFAULT);
        } catch (BindException e) {
            throw new InvalidResilienceSettingsException(keyOf(e));
        }
        if (raw == null) {
            return DISABLED;
        }
        ResilienceMode mode = valueOr(PREFIX + ".mode", raw.mode(), ResilienceMode.class, ResilienceMode.OFF);
        Limits defaults = merge(DESIGN_LIMITS, raw.breaker(), raw.maxConcurrentCalls(), PREFIX);
        int maxConcurrentRequests = valueOr(PREFIX + ".max-concurrent-requests", raw.maxConcurrentRequests(), Integer.class,
                DESIGN_MAX_CONCURRENT_REQUESTS);
        require(maxConcurrentRequests >= 1 && maxConcurrentRequests <= MAX_CONCURRENCY, PREFIX + ".max-concurrent-requests");
        Map<String, Limits> targets = new HashMap<>();
        if (raw.targets() != null) {
            raw.targets().forEach((name, target) -> targets.put(name, target == null ? defaults
                    : merge(defaults, target.breaker(), target.maxConcurrentCalls(), PREFIX + ".targets[" + name + "]")));
        }
        return new ResilienceSettings(mode, defaults, maxConcurrentRequests, targets);
    }

    /**
     * {@code fleet.resilience} 下认不得的键名（多半是拼错了）。读配置时它们被忽略，调用方记 WARN 并点名。
     *
     * @param environment 环境
     * @return 认不得的键名，排好序；有值不合法、整组读不出时返回空（那种情况由 {@link #read} 报告）
     */
    public static List<String> unknownKeys(Environment environment) {
        try {
            bind(environment, new NoUnboundElementsBindHandler(BindHandler.DEFAULT));
            return List.of();
        } catch (BindException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof UnboundConfigurationPropertiesException unbound) {
                    return unbound.getUnboundProperties().stream()
                            .map(ConfigurationProperty::getName)
                            .map(Object::toString)
                            .sorted()
                            .toList();
                }
            }
            return List.of();
        }
    }

    /**
     * 一个目标生效的阈值。
     *
     * @param target 目标名
     * @return 单独设置过的返回它的阈值，否则返回全局阈值
     */
    public Limits limitsFor(String target) {
        return targets.getOrDefault(target, defaults);
    }

    /**
     * 叶子一律按字符串绑定，换算与校验自己做：这样认不得的键与不合法的值分得开，两种情况都能只报键名。
     */
    private static RawSettings bind(Environment environment, BindHandler handler) {
        return Binder.get(environment).bind(PREFIX, Bindable.of(RawSettings.class), handler).orElse(null);
    }

    private static String keyOf(BindException e) {
        ConfigurationProperty property = e.getProperty();
        return (property != null ? property.getName() : e.getName()).toString();
    }

    private static Limits merge(Limits base, RawBreaker breaker, String maxConcurrentCalls, String prefix) {
        RawBreaker set = breaker != null ? breaker : RawBreaker.NONE;
        WindowType windowType = valueOr(prefix + ".breaker.window-type", set.windowType(), WindowType.class, base.windowType());
        int windowSize = valueOr(prefix + ".breaker.window-size", set.windowSize(), Integer.class, base.windowSize());
        require(windowSize >= 1 && windowSize <= MAX_WINDOW, prefix + ".breaker.window-size");
        int minimumCalls = valueOr(prefix + ".breaker.minimum-calls", set.minimumCalls(), Integer.class, base.minimumCalls());
        require(minimumCalls >= 1 && minimumCalls <= MAX_WINDOW && (windowType != WindowType.COUNT || minimumCalls <= windowSize),
                prefix + ".breaker.minimum-calls");
        float failureRate = valueOr(prefix + ".breaker.failure-rate", set.failureRate(), Float.class, base.failureRate());
        require(failureRate > 0 && failureRate <= 100, prefix + ".breaker.failure-rate");
        Duration openDuration = valueOr(prefix + ".breaker.open-duration", set.openDuration(), Duration.class, base.openDuration());
        require(openDuration.compareTo(MIN_OPEN_DURATION) >= 0 && openDuration.compareTo(MAX_OPEN_DURATION) <= 0,
                prefix + ".breaker.open-duration");
        int calls = valueOr(prefix + ".max-concurrent-calls", maxConcurrentCalls, Integer.class, base.maxConcurrentCalls());
        require(calls >= 1 && calls <= MAX_CONCURRENCY, prefix + ".max-concurrent-calls");
        return new Limits(windowType, windowSize, minimumCalls, failureRate, openDuration, calls);
    }

    /**
     * 按 Spring Boot 绑定配置时的同一套规则换算（时长的 {@code 10s}、枚举不分大小写、布尔 false 认作 off）。
     * 空值当作没写。
     */
    private static <T> T valueOr(String key, String value, Class<T> type, T fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        T converted;
        try {
            converted = Conversion.SERVICE.convert(value.strip(), type);
        } catch (ConversionException | IllegalArgumentException e) {
            throw new InvalidResilienceSettingsException(key);
        }
        return converted != null ? converted : fallback;
    }

    private static void require(boolean valid, String key) {
        if (!valid) {
            throw new InvalidResilienceSettingsException(key);
        }
    }

    /** 共享的转换服务，第一次读配置时才初始化。 */
    private static final class Conversion {

        private static final ConversionService SERVICE = ApplicationConversionService.getSharedInstance();
    }

    /** {@code fleet.resilience} 原样绑定的结果，叶子都是字符串，没写的是 null。 */
    record RawSettings(String mode, RawBreaker breaker, String maxConcurrentCalls, String maxConcurrentRequests,
                       Map<String, RawTarget> targets) {
    }

    /** {@code breaker} 原样绑定的结果。 */
    record RawBreaker(String windowType, String windowSize, String minimumCalls, String failureRate, String openDuration) {

        static final RawBreaker NONE = new RawBreaker(null, null, null, null, null);
    }

    /** 一个目标原样绑定的结果。 */
    record RawTarget(RawBreaker breaker, String maxConcurrentCalls) {
    }
}
