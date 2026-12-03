package com.kellen.security.http;

import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 内部 HTTP 的环境后处理器，在配置导入（Nacos 等）之后运行：第一次运行时按 {@code fleet.security.http.mode} 锁定本 JVM 的 HTTP 启动
 * 模式（记进 {@link SecurityStartupModes}），以后配置刷新重跑时沿用记下的模式（设计：启动时 off 就一直是 off）。
 *
 * <p>启动模式不是 off 时以最高优先级加属性源 {@value #PROPERTY_SOURCE}（第二期计划取舍 3：permissive 与 strict 的端口都用
 * {@code client-auth: want}，由应用层按实时模式拒绝，运行中两者可经 Nacos 互换）：</p>
 * <ul>
 *   <li>主端口：{@code server.ssl.bundle=fleet-identity}、{@code server.ssl.client-auth=want}，并登记 Nacos 实例为
 *   {@code secure}（网关与调用方按 https 连）；网关设 {@code fleet.security.http.server-tls=false}，主端口（浏览器入口）不变。</li>
 *   <li>独立管理端口（{@code management.server.port} 与主端口不同）：{@code management.server.ssl.*} 同上。</li>
 *   <li>显式关掉 SSL（{@code server.ssl.enabled=false} 或独立管理端口的 {@code management.server.ssl.enabled=false}）就启动失败，
 *   不悄悄改写。</li>
 * </ul>
 */
public class FleetHttpSecurityEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** 模式的配置键。 */
    public static final String MODE = HttpSecurityPolicy.PREFIX + ".mode";

    /** 主端口是否走 TLS 的配置键（只有网关设 false）。 */
    public static final String SERVER_TLS = HttpSecurityPolicy.PREFIX + ".server-tls";

    /** 生成的属性源名。 */
    public static final String PROPERTY_SOURCE = "fleetHttpTls";

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 10;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (SecurityStartupModes.of(HttpAccessPolicy.LINK).isEmpty()) {
            SecurityStartupModes.record(HttpAccessPolicy.LINK, startupMode(environment));
        }
        if (SecurityStartupModes.of(HttpAccessPolicy.LINK).orElse(SecurityMode.OFF) == SecurityMode.OFF) {
            return;
        }
        Map<String, Object> tls = tlsProperties(environment);
        environment.getPropertySources().remove(PROPERTY_SOURCE);
        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE, tls));
    }

    private static Map<String, Object> tlsProperties(Environment environment) {
        Map<String, Object> tls = new LinkedHashMap<>();
        if (environment.getProperty(SERVER_TLS, Boolean.class, true)) {
            requireNotDisabled(environment, "server.ssl.enabled");
            tls.put("server.ssl.bundle", FleetIdentitySslBundleRegistrar.BUNDLE);
            tls.put("server.ssl.client-auth", "want");
            tls.put("spring.cloud.nacos.discovery.secure", "true");
        }
        if (separateManagementPort(environment)) {
            requireNotDisabled(environment, "management.server.ssl.enabled");
            tls.put("management.server.ssl.bundle", FleetIdentitySslBundleRegistrar.BUNDLE);
            tls.put("management.server.ssl.client-auth", "want");
        }
        return Collections.unmodifiableMap(tls);
    }

    /**
     * 是否有独立管理端口，与 Spring Boot 的 {@code ManagementPortType} 同一口径：没配或为负（关掉）不算；主端口没配而管理端口是 8080、
     * 或两者相同且不是 0 时与主端口相同；管理端口是 0（随机端口）总是独立的。
     */
    private static boolean separateManagementPort(Environment environment) {
        Integer management = environment.getProperty("management.server.port", Integer.class);
        if (management == null || management < 0) {
            return false;
        }
        Integer server = environment.getProperty("server.port", Integer.class);
        boolean same = (server == null && management == 8080) || (management != 0 && management.equals(server));
        return !same;
    }

    private static void requireNotDisabled(Environment environment, String key) {
        if ("false".equalsIgnoreCase(String.valueOf(environment.getProperty(key)).trim())) {
            throw new IllegalStateException("内部 HTTP 的安全模式不是 off，端口必须走 TLS，但配置了 " + key + "=false：去掉这项；"
                    + "只有网关的主端口（浏览器入口）可以用 " + SERVER_TLS + "=false 保持明文");
        }
    }

    /**
     * 按这个环境的配置算 HTTP 启动模式：{@code fleet.security.http.mode}，没配就是 off。
     *
     * @param environment 环境
     * @return 启动模式
     * @throws IllegalStateException 取值不是 off、permissive、strict 之一
     */
    public static SecurityMode startupMode(Environment environment) {
        String value = environment.getProperty(MODE);
        try {
            return SecurityMode.parse(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(MODE + " 只能是 off、permissive、strict（YAML 里 off 要加引号）：" + value, e);
        }
    }
}
