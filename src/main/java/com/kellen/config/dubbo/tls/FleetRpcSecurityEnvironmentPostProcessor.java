package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.tls.patch.NettyEndpointVerificationPatch;
import com.kellen.security.identity.IdentityFileStore;
import com.kellen.security.rpc.RpcSecurityMode;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * 启动早期（Nacos 等配置导入之后）：服务间调用的安全模式不是 {@code off} 时，先打过渡补丁 1 并自检，再以最低优先级把
 * {@code dubbo.ssl.*} 指向身份文件，让以后去掉我们的证书提供器时 Dubbo 内置实现能直接接管。{@code off} 时什么都不做：
 * 若配了 {@code dubbo.ssl.*}，Dubbo 内置实现会接管并打开 TLS。
 */
public class FleetRpcSecurityEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /**
     * 生成的属性源名。
     */
    public static final String PROPERTY_SOURCE = "fleetDubboSsl";

    private final Properties system;

    private final Supplier<String> probe;

    /**
     * 生产用：作用于本 JVM 的系统属性。
     */
    public FleetRpcSecurityEnvironmentPostProcessor() {
        this(System.getProperties(), NettyEndpointVerificationPatch::probeNetty);
    }

    FleetRpcSecurityEnvironmentPostProcessor(Properties system, Supplier<String> probe) {
        this.system = system;
        this.probe = probe;
    }

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 10;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        RpcSecurityMode mode = startupMode(environment);
        if (mode == RpcSecurityMode.OFF) {
            return;
        }
        NettyEndpointVerificationPatch.apply(system);
        NettyEndpointVerificationPatch.selfCheck(probe);
        IdentityFileStore store = new IdentityFileStore(Path.of(required(environment, "fleet.security.identity.directory")),
                required(environment, "fleet.security.rpc.trust-domain"), required(environment, "spring.application.name"));
        Map<String, Object> ssl = new LinkedHashMap<>();
        ssl.put("dubbo.ssl.server-key-cert-chain-path", store.certificateFile().toString());
        ssl.put("dubbo.ssl.server-private-key-path", store.privateKeyFile().toString());
        ssl.put("dubbo.ssl.server-trust-cert-collection-path", store.bundleFile().toString());
        ssl.put("dubbo.ssl.client-key-cert-chain-path", store.certificateFile().toString());
        ssl.put("dubbo.ssl.client-private-key-path", store.privateKeyFile().toString());
        ssl.put("dubbo.ssl.client-trust-cert-collection-path", store.bundleFile().toString());
        environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE, ssl));
    }

    /**
     * 启动模式：启动时的 {@code fleet.security.rpc.mode}，没配就是 off。自动配置与本处用同一个口径。
     *
     * @param environment 环境
     * @return 启动模式
     */
    public static RpcSecurityMode startupMode(Environment environment) {
        return Binder.get(environment).bind("fleet.security.rpc.mode", RpcSecurityMode.class).orElse(RpcSecurityMode.OFF);
    }

    private static String required(ConfigurableEnvironment environment, String key) {
        String value = environment.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("服务间调用的安全模式不是 off，但 " + key + " 未配置");
        }
        return value;
    }
}
