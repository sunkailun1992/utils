package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dubbo 扩展点由 Dubbo 自己创建，拿不到 Spring 的 Bean：身份来源、策略与启动模式在 Dubbo 启动前装进这里。
 * 按 {@link ApplicationModel} 安装（测试里一个 JVM 有多个应用），生产装缺省项。
 */
public final class DubboIdentityBridge {

    /** 每次 RPC 都要查（消费方过滤器、建流工厂、提供方过滤器），查找不加锁；单独安装随应用模型销毁移除。 */
    private static final Map<ApplicationModel, Installed> BY_MODEL = new ConcurrentHashMap<>();

    private static volatile Installed defaultInstalled;

    private DubboIdentityBridge() {
    }

    /**
     * 装进来的东西。
     *
     * @param source      身份来源
     * @param policy      策略
     * @param startupMode 启动时的模式
     */
    public record Installed(WorkloadIdentitySource source, RpcAccessPolicy policy, RpcSecurityMode startupMode) {

        /**
         * 当前生效的模式。
         *
         * @return 按 {@link RpcSecurityMode#effective} 算出的模式
         */
        public RpcSecurityMode effectiveMode() {
            return RpcSecurityMode.effective(startupMode, policy.liveMode());
        }
    }

    /**
     * 装缺省项，没有单独安装的应用模型都用它。
     *
     * @param installed 装进来的东西
     */
    public static void installDefault(Installed installed) {
        defaultInstalled = installed;
    }

    /**
     * 给某个应用模型单独安装。
     *
     * @param model     应用模型
     * @param installed 装进来的东西
     */
    public static void install(ApplicationModel model, Installed installed) {
        if (BY_MODEL.put(model, installed) == null) {
            model.addDestroyListener(destroyed -> BY_MODEL.remove(destroyed));
        }
    }

    /**
     * 先查该模型，再查缺省项。
     *
     * @param model 应用模型，可以为空
     * @return 装进来的东西
     */
    public static Optional<Installed> forModel(ApplicationModel model) {
        Installed installed = model == null ? null : BY_MODEL.get(model);
        return Optional.ofNullable(installed != null ? installed : defaultInstalled);
    }

    /**
     * 本 JVM 启动模式不是 off（环境后处理器第一次运行时记下），这个应用模型却没有可用的安装：比如排除了自动配置，或某个 Bean
     * 在身份桥装好之前就触发了 Dubbo 引用。这时 {@code dubbo.ssl.*} 已写好，放过去会落到 Dubbo 内置的证书提供器，它读证书失败会
     * 退回明文，所以调用方必须拒绝，不能当作 off 放行。
     *
     * @param model 应用模型，可以为空
     * @return 是否该拒绝
     */
    public static boolean missingWhileEnabled(ApplicationModel model) {
        return forModel(model).isEmpty() && FleetRpcSecurityEnvironmentPostProcessor.jvmStartupMode()
                .filter(mode -> mode != RpcSecurityMode.OFF).isPresent();
    }

    /**
     * 清空，测试用。
     */
    public static void clear() {
        BY_MODEL.clear();
        defaultInstalled = null;
    }
}
