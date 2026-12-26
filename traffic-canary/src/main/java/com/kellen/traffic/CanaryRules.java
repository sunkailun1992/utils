package com.kellen.traffic;

import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.env.Environment;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 灰度规则（Nacos {@code canary.yaml} 的 {@code traffic.governance.canary}）：整组一次读成不可变快照，校验通过才换上。
 *
 * <p>不用 {@code @ConfigurationProperties} 的 JavaBean：推送后它在原对象上重新绑定，运维把名单整行删掉时，旧名单清不掉。</p>
 *
 * @param enabled    总开关；关着时不再有新的灰度请求，已经在路上的照样走完
 * @param instance   本实例是不是灰度实例，由它登记到注册中心的泳道决定
 * @param service    本服务名（{@code spring.application.name}），只认签给它的凭据
 * @param tag        灰度标签，灰度实例的注册名、Dubbo 标签和消费组后缀都用它
 * @param signingKey 路由凭据的签名密钥；没有密钥等于没有灰度
 * @param services   有灰度实例的服务
 * @param users      走灰度的登录名，已归一成小写
 * @param percent    其余登录用户走灰度的百分比
 */
public record CanaryRules(boolean enabled, boolean instance, String service, String tag, String signingKey,
                          Set<String> services, Set<String> users, int percent) {

    /** 配置前缀。 */
    public static final String PREFIX = "traffic.governance.canary";

    /** 灰度实例登记的泳道。 */
    public static final String CANARY_LANE = "canary";

    /** 正常实例的泳道，熔断与指标也用它。 */
    public static final String STABLE_LANE = "stable";

    private static final String REGISTRATION_METADATA = "spring.cloud.nacos.discovery.metadata";

    /**
     * 构造一组规则；只查非空，取值范围由 {@link #read} 校验。
     *
     * @param enabled    总开关
     * @param instance   本实例是不是灰度实例
     * @param service    本服务名
     * @param tag        灰度标签
     * @param signingKey 签名密钥
     * @param services   有灰度实例的服务（复制一份）
     * @param users      走灰度的登录名（复制一份）
     * @param percent    其余登录用户的百分比
     */
    public CanaryRules {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(tag, "tag");
        Objects.requireNonNull(signingKey, "signingKey");
        services = Set.copyOf(services);
        users = Set.copyOf(users);
    }

    /**
     * 没有灰度：不选、不签、不认。
     *
     * @param service 本服务名
     * @return 全部走正常实例的一组规则
     */
    public static CanaryRules off(String service) {
        return new CanaryRules(false, false, service, "", "", Set.of(), Set.of(), 0);
    }

    /**
     * 灰度实例在注册中心的服务名。
     *
     * @param service 服务名
     * @param tag     灰度标签
     * @return {@code <服务>-canary-<标签>}
     */
    public static String discoveryName(String service, String tag) {
        return service + "-canary-" + tag;
    }

    /**
     * 从环境读整组规则。总开关开着或本实例是灰度实例时，标签与密钥都必须有；否则可以不写，写了就要写对。
     *
     * @param environment 环境（启动时或 Nacos 推送后的同一份快照）
     * @return 读出的规则
     * @throws InvalidCanaryRulesException 有值认不出或超出范围；消息只写键名
     */
    public static CanaryRules read(Environment environment) {
        RawRules raw;
        try {
            raw = bind(environment, BindHandler.DEFAULT);
        } catch (BindException e) {
            ConfigurationProperty property = e.getProperty();
            throw new InvalidCanaryRulesException((property != null ? property.getName() : e.getName()).toString());
        }
        boolean enabled = convert("enabled", raw.enabled(), Boolean.class, false);
        boolean instance = canaryInstance(environment);
        boolean required = enabled || instance;
        String tag = text(raw.tag());
        require(tag.isEmpty() ? !required : CanaryGrant.validLabel(tag) && !STABLE_LANE.equals(tag), "tag");
        String signingKey = text(raw.signingKey());
        require(signingKey.isEmpty() ? !required : CanaryGrant.validKey(signingKey), "signing-key");
        Set<String> services = entries(raw.services());
        require(services.stream().allMatch(CanaryGrant::validLabel), "services");
        Set<String> users = new LinkedHashSet<>();
        entries(raw.users()).forEach(user -> users.add(normalizeLogin(user)));
        int percent = convert("percent", raw.percent(), Integer.class, 0);
        require(percent >= 0 && percent <= 100, "percent");
        return new CanaryRules(enabled, instance, environment.getProperty("spring.application.name", ""), tag, signingKey,
                services, users, percent);
    }

    /**
     * 这一组里认不得的键名（多半是拼错了，或者是已经不用的旧键）。读规则时它们被忽略，调用方记 WARN 并点名。
     *
     * @param environment 环境
     * @return 认不得的键名，排好序；整组读不出时返回空（那种情况由 {@link #read} 报告）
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
     * 这个服务有没有灰度实例。
     *
     * @param target 服务名
     * @return 在 {@code services} 里
     */
    public boolean hasCanary(String target) {
        return services.contains(target);
    }

    /** 不带密钥和登录名，可以直接写日志。 */
    @Override
    public String toString() {
        return "总开关%s，标签 %s，灰度服务 %s，名单 %d 人，其余 %d%%，本实例%s".formatted(enabled ? "开" : "关",
                tag.isEmpty() ? "未设" : tag, new TreeSet<>(services), users.size(), percent, instance ? "是灰度实例" : "是正常实例");
    }

    static boolean canaryInstance(Environment environment) {
        return CANARY_LANE.equals(Binder.get(environment)
                .bind(REGISTRATION_METADATA, Bindable.mapOf(String.class, String.class))
                .orElseGet(Map::of).get("traffic.lane"));
    }

    static String normalizeLogin(String loginName) {
        return loginName.strip().toLowerCase(Locale.ROOT);
    }

    /** 叶子一律按字符串绑定，换算与校验自己做：不合法的值只报键名，不带出原值。 */
    private static RawRules bind(Environment environment, BindHandler handler) {
        return Binder.get(environment).bind(PREFIX, Bindable.of(RawRules.class), handler)
                .orElseGet(() -> new RawRules(null, null, null, null, null, null));
    }

    private static <T> T convert(String key, String value, Class<T> type, T fallback) {
        if (text(value).isEmpty()) {
            return fallback;
        }
        T converted;
        try {
            converted = ApplicationConversionService.getSharedInstance().convert(text(value), type);
        } catch (ConversionException | IllegalArgumentException e) {
            throw new InvalidCanaryRulesException(PREFIX + "." + key);
        }
        return converted != null ? converted : fallback;
    }

    private static Set<String> entries(List<String> values) {
        Set<String> entries = new LinkedHashSet<>();
        if (values != null) {
            values.stream().map(CanaryRules::text).filter(value -> !value.isEmpty()).forEach(entries::add);
        }
        return entries;
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    private static void require(boolean valid, String key) {
        if (!valid) {
            throw new InvalidCanaryRulesException(PREFIX + "." + key);
        }
    }

    /** 原样绑定的结果，叶子都是字符串，没写的是 null。 */
    record RawRules(String enabled, String tag, String signingKey, List<String> services, List<String> users, String percent) {
    }
}
