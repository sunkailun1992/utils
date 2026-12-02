package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/**
 * Dubbo 扩展点由 Dubbo 自己创建，拿不到 Spring 的 Bean：身份来源、策略与启动模式在 Dubbo 启动前装进这里。
 * 按 {@link ApplicationModel} 安装（测试里一个 JVM 有多个应用），生产装缺省项。
 */
public final class DubboIdentityBridge {

    private static final Map<ApplicationModel, Installed> BY_MODEL = Collections.synchronizedMap(new WeakHashMap<>());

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
        BY_MODEL.put(model, installed);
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
     * 清空，测试用。
     */
    public static void clear() {
        BY_MODEL.clear();
        defaultInstalled = null;
    }
}
