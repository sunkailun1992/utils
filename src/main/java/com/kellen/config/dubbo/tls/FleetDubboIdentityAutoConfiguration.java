package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.tls.patch.ConsumerSslContextRefreshPatch;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.rpc.FleetRpcSecurityPolicyAutoConfiguration;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 服务身份的 Dubbo 接线（设计第一期；第二期计划任务 1 起身份来源由 fleet-identity 的 {@link FleetWorkloadIdentityAutoConfiguration}
 * 建立，本类只接 Dubbo）。
 *
 * <ul>
 *     <li>服务间调用的安全策略由 {@link FleetRpcSecurityPolicyAutoConfiguration} 注册（总是注册）；本类只在 RPC 启动模式（启动时的
 *     {@code fleet.security.rpc.mode}）不是 off 时生效。</li>
 *     <li>把身份来源、策略与启动模式装进 Dubbo 身份桥；证书一换就重建消费端连接客户端的 SslContext（过渡补丁 3），之后新建的连接
 *     出示新证书，已建立的连接不动。都在 Dubbo 导出服务、建连接之前完成（单例、不延迟创建）。</li>
 *     <li>RPC 是 off 时不装身份桥，Dubbo 照旧明文；HTTP 打开时身份来源照样建立，只是不接 Dubbo。</li>
 * </ul>
 */
@AutoConfiguration(after = {FleetRpcSecurityPolicyAutoConfiguration.class, FleetWorkloadIdentityAutoConfiguration.class})
@Conditional(FleetDubboIdentityAutoConfiguration.OnRpcStartupModeNotOff.class)
public class FleetDubboIdentityAutoConfiguration {

    @Bean(destroyMethod = "close")
    @Lazy(false)
    DubboIdentityRuntime fleetDubboIdentityRuntime(WorkloadIdentitySource source, RpcAccessPolicy policy,
                                                   Environment environment) {
        return DubboIdentityRuntime.install(source, policy,
                FleetRpcSecurityEnvironmentPostProcessor.effectiveStartupMode(environment));
    }

    /**
     * 本 JVM 的 RPC 启动模式不是 off（与补丁 1、身份桥同一口径，见 {@link FleetRpcSecurityEnvironmentPostProcessor#effectiveStartupMode}）。
     */
    static final class OnRpcStartupModeNotOff extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            RpcSecurityMode mode = FleetRpcSecurityEnvironmentPostProcessor.effectiveStartupMode(context.getEnvironment());
            return mode == RpcSecurityMode.OFF ? ConditionOutcome.noMatch("fleet.security.rpc.mode 是 off")
                    : ConditionOutcome.match("fleet.security.rpc.mode 是 " + mode);
        }
    }

    /**
     * 身份桥里的安装与证书更换的订阅；关闭时按相反顺序撤下（身份来源由 fleet-identity 关闭）。
     */
    static final class DubboIdentityRuntime implements AutoCloseable {

        private static final Logger log = LoggerFactory.getLogger(DubboIdentityRuntime.class);

        private final DubboIdentityBridge.Installed installed;

        private final AutoCloseable subscription;

        private DubboIdentityRuntime(DubboIdentityBridge.Installed installed, AutoCloseable subscription) {
            this.installed = installed;
            this.subscription = subscription;
        }

        static DubboIdentityRuntime install(WorkloadIdentitySource source, RpcAccessPolicy policy, RpcSecurityMode startupMode) {
            DubboIdentityBridge.Installed installed = new DubboIdentityBridge.Installed(source, policy, startupMode);
            DubboIdentityBridge.installDefault(installed);
            AutoCloseable subscription = source.subscribe(
                    renewed -> ConsumerSslContextRefreshPatch.refreshAll(FrameworkModel.getAllInstances()));
            log.info("Dubbo 服务身份已接上（启动模式 {}）", startupMode);
            return new DubboIdentityRuntime(installed, subscription);
        }

        @Override
        public void close() throws Exception {
            subscription.close();
            if (DubboIdentityBridge.forModel(null).orElse(null) == installed) {
                DubboIdentityBridge.installDefault(null);
            }
        }
    }
}
