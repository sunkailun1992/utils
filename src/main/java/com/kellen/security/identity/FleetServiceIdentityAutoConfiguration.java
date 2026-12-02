package com.kellen.security.identity;

import com.kellen.config.dubbo.tls.DubboIdentityBridge;
import com.kellen.config.dubbo.tls.FleetRpcSecurityEnvironmentPostProcessor;
import com.kellen.config.dubbo.tls.patch.ConsumerSslContextRefreshPatch;
import com.kellen.security.identity.openbao.OpenBaoCertificateAuthorityClient;
import com.kellen.security.identity.openbao.OpenBaoSettings;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.random.RandomGenerator;

/**
 * 服务身份与 Dubbo mTLS 的自动配置（设计第一期）。
 *
 * <ul>
 *     <li>总是注册服务间调用的安全策略（{@link RpcSecurityProperties}、{@link RpcAccessPolicy}），白名单随配置刷新即时生效。</li>
 *     <li>启动模式（启动时的 {@code fleet.security.rpc.mode}）不是 off 时：核对信任包指纹与私有目录权限，起续期的身份来源
 *     （证书缺失或过期时用 AppRole 取证，取不到就启动失败），把身份来源、策略与启动模式装进 Dubbo 身份桥；证书一换就刷新
 *     消费端连接（过渡补丁 3）。都在 Dubbo 导出服务、建连接之前完成。</li>
 *     <li>off 时不建身份来源、不装身份桥，Dubbo 照旧明文。</li>
 * </ul>
 */
@AutoConfiguration
@EnableConfigurationProperties(RpcSecurityProperties.class)
public class FleetServiceIdentityAutoConfiguration {

    /**
     * 服务间调用的安全策略：每次判断都读当前配置。
     *
     * @param properties 安全配置
     * @return 策略
     */
    @Bean
    @ConditionalOnMissingBean
    public RpcAccessPolicy rpcAccessPolicy(RpcSecurityProperties properties) {
        return new RpcAccessPolicy(() -> properties);
    }

    /**
     * 启动模式不是 off 时的身份来源与身份桥。
     */
    @Configuration(proxyBeanMethods = false)
    @Conditional(OnStartupModeNotOff.class)
    @EnableConfigurationProperties(IdentityProperties.class)
    static class IdentityConfiguration {

        @Bean(destroyMethod = "close")
        @Lazy(false)
        ServiceIdentityRuntime fleetServiceIdentityRuntime(IdentityProperties identity, RpcSecurityProperties rpc,
                                                           RpcAccessPolicy policy, Environment environment,
                                                           ObjectProvider<MeterRegistry> meterRegistry) {
            return ServiceIdentityRuntime.start(identity, rpc, policy, environment,
                    meterRegistry.getIfAvailable(() -> Metrics.globalRegistry));
        }

        @Bean
        WorkloadIdentitySource workloadIdentitySource(ServiceIdentityRuntime runtime) {
            return runtime.source();
        }
    }

    /**
     * 启动模式不是 off。
     */
    static final class OnStartupModeNotOff extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            RpcSecurityMode mode = FleetRpcSecurityEnvironmentPostProcessor.startupMode(context.getEnvironment());
            return mode == RpcSecurityMode.OFF ? ConditionOutcome.noMatch("fleet.security.rpc.mode 是 off")
                    : ConditionOutcome.match("fleet.security.rpc.mode 是 " + mode);
        }
    }

    /**
     * 身份来源及其附属：续期线程、身份桥里的安装、证书更换的订阅。关闭时按相反顺序撤下。
     */
    static final class ServiceIdentityRuntime implements AutoCloseable {

        private static final Logger log = LoggerFactory.getLogger(ServiceIdentityRuntime.class);

        private final RenewingWorkloadIdentitySource source;

        private final ScheduledExecutorService scheduler;

        private final DubboIdentityBridge.Installed installed;

        private final AutoCloseable subscription;

        private ServiceIdentityRuntime(RenewingWorkloadIdentitySource source, ScheduledExecutorService scheduler,
                                       DubboIdentityBridge.Installed installed, AutoCloseable subscription) {
            this.source = source;
            this.scheduler = scheduler;
            this.installed = installed;
            this.subscription = subscription;
        }

        static ServiceIdentityRuntime start(IdentityProperties identity, RpcSecurityProperties rpc, RpcAccessPolicy policy,
                                            Environment environment, MeterRegistry meterRegistry) {
            RpcSecurityMode startupMode = FleetRpcSecurityEnvironmentPostProcessor.startupMode(environment);
            String serviceName = required(environment.getProperty("spring.application.name"), "spring.application.name");
            String trustDomain = required(rpc.getTrustDomain(), "fleet.security.rpc.trust-domain");
            if (identity.getDirectory() == null) {
                throw missing("fleet.security.identity.directory");
            }
            String bundleSha256 = required(identity.getBundle().getSha256(), "fleet.security.identity.bundle.sha256");
            IdentityProperties.OpenBao openBao = identity.getOpenbao();
            if (openBao.getUri() == null) {
                throw missing("fleet.security.identity.openbao.uri");
            }
            if (!"https".equalsIgnoreCase(openBao.getUri().getScheme())) {
                throw new IllegalStateException("fleet.security.identity.openbao.uri 必须是 https：" + openBao.getUri());
            }

            IdentityFileStore store = new IdentityFileStore(identity.getDirectory(), trustDomain, serviceName);
            WorkloadIdentityValidator validator = new WorkloadIdentityValidator();
            validator.validateBundle(store.loadBundle(), bundleSha256);
            validator.validatePermissions(store);

            SpiffeId self = SpiffeId.forService(trustDomain, serviceName);
            SpiffeId serverIdentity = openBao.getServerIdentity() == null || openBao.getServerIdentity().isBlank()
                    ? SpiffeId.forService(trustDomain, "openbao") : SpiffeId.parse(openBao.getServerIdentity());
            OpenBaoSettings settings = new OpenBaoSettings(openBao.getUri(), openBao.getPkiMount(), openBao.getCertAuthMount(),
                    openBao.getAppRoleMount(), serverIdentity, openBao.getConnectTimeout(), openBao.getReadTimeout());
            CertificateAuthorityClient authority = new OpenBaoCertificateAuthorityClient(settings, store, self,
                    serviceName + "." + trustDomain + ".internal", serviceName);

            Clock clock = Clock.systemUTC();
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "fleet-identity-renewal");
                thread.setDaemon(true);
                return thread;
            });
            RenewingWorkloadIdentitySource source = new RenewingWorkloadIdentitySource(store, self, authority, validator, clock,
                    scheduler, RandomGenerator.getDefault(), new IdentityMetrics(meterRegistry, clock));
            try {
                source.start();
            } catch (RuntimeException e) {
                scheduler.shutdownNow();
                throw e;
            }
            DubboIdentityBridge.Installed installed = new DubboIdentityBridge.Installed(source, policy, startupMode);
            DubboIdentityBridge.installDefault(installed);
            AutoCloseable subscription = source.subscribe(
                    renewed -> ConsumerSslContextRefreshPatch.refreshAll(FrameworkModel.getAllInstances()));
            log.info("服务身份 {} 已就绪（启动模式 {}），证书到期 {}", self, startupMode, source.current().notAfter());
            return new ServiceIdentityRuntime(source, scheduler, installed, subscription);
        }

        RenewingWorkloadIdentitySource source() {
            return source;
        }

        @Override
        public void close() throws Exception {
            subscription.close();
            if (DubboIdentityBridge.forModel(null).orElse(null) == installed) {
                DubboIdentityBridge.installDefault(null);
            }
            source.close();
            scheduler.shutdownNow();
        }

        private static String required(String value, String key) {
            if (value == null || value.isBlank()) {
                throw missing(key);
            }
            return value;
        }

        private static IllegalStateException missing(String key) {
            return new IllegalStateException("服务间调用的安全模式不是 off，但 " + key + " 未配置");
        }
    }
}
