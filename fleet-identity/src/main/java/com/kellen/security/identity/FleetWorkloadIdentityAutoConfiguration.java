package com.kellen.security.identity;

import com.kellen.security.identity.openbao.OpenBaoCertificateAuthorityClient;
import com.kellen.security.identity.openbao.OpenBaoSettings;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.random.RandomGenerator;

/**
 * 服务身份的自动配置：本 JVM 记下的启动模式里有一条链路（服务间 RPC、内部 HTTP）不是 off，就核对信任包指纹与私有目录权限，起续期的
 * 身份来源（证书缺失或过期时用 AppRole 取证，取不到就启动失败）。都是 off 时不建。
 *
 * <p>不引用任何 Dubbo、Servlet 类型：Dubbo 的接线在 utils 的 {@code FleetDubboIdentityAutoConfiguration}，HTTP 服务端与出站客户端
 * 各自注入 {@link WorkloadIdentitySource}。身份来源是单例且不延迟创建，在 Web 服务器与 Dubbo 启动之前就绪。</p>
 */
@AutoConfiguration
@Conditional(FleetWorkloadIdentityAutoConfiguration.OnAnyLinkNotOff.class)
@EnableConfigurationProperties(IdentityProperties.class)
public class FleetWorkloadIdentityAutoConfiguration {

    /**
     * 信任域的配置键，RPC 与 HTTP 共用（第二期起；第一期是 {@code fleet.security.rpc.trust-domain}，不再读）。
     */
    public static final String TRUST_DOMAIN = "fleet.security.trust-domain";

    @Bean(destroyMethod = "close")
    @Lazy(false)
    WorkloadIdentityRuntime fleetWorkloadIdentityRuntime(IdentityProperties identity, Environment environment,
                                                         ObjectProvider<MeterRegistry> meterRegistry) {
        return WorkloadIdentityRuntime.start(identity, environment, meterRegistry.getIfAvailable(() -> Metrics.globalRegistry));
    }

    /**
     * 身份来源。生命周期归 {@link WorkloadIdentityRuntime}（连同续期线程一起关），这里不另设销毁方法。
     *
     * @param runtime 身份来源及其续期线程
     * @return 身份来源
     */
    @Bean(destroyMethod = "")
    WorkloadIdentitySource workloadIdentitySource(WorkloadIdentityRuntime runtime) {
        return runtime.source();
    }

    /**
     * 本 JVM 记下的启动模式里有一条链路不是 off。只看记下的（各链路的环境后处理器锁定的），不按环境回退：网关会导入含
     * {@code fleet.security.rpc.mode} 的策略文件，但它没有 RPC 链路。
     */
    static final class OnAnyLinkNotOff extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return SecurityStartupModes.anyNotOff() ? ConditionOutcome.match("启动模式 " + startupModes())
                    : ConditionOutcome.noMatch("没有链路的启动模式不是 off（" + startupModes() + "）");
        }
    }

    /**
     * 身份来源及其续期线程；关闭时先停身份来源再停线程。
     */
    static final class WorkloadIdentityRuntime implements AutoCloseable {

        private static final Logger log = LoggerFactory.getLogger(WorkloadIdentityRuntime.class);

        private final RenewingWorkloadIdentitySource source;

        private final ScheduledExecutorService scheduler;

        private WorkloadIdentityRuntime(RenewingWorkloadIdentitySource source, ScheduledExecutorService scheduler) {
            this.source = source;
            this.scheduler = scheduler;
        }

        static WorkloadIdentityRuntime start(IdentityProperties identity, Environment environment, MeterRegistry meterRegistry) {
            String serviceName = required(environment.getProperty("spring.application.name"), "spring.application.name");
            String trustDomain = required(environment.getProperty(TRUST_DOMAIN), TRUST_DOMAIN);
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
            boolean kubernetes = openBao.getBootstrap() == IdentityProperties.Bootstrap.KUBERNETES;
            if (kubernetes && openBao.getKubernetes().getTokenFile() == null) {
                throw missing("fleet.security.identity.openbao.kubernetes.token-file");
            }

            IdentityFileStore store = new IdentityFileStore(identity.getDirectory(), trustDomain, serviceName,
                    identity.getBundle().getFile());
            WorkloadIdentityValidator validator = new WorkloadIdentityValidator();
            validator.validateBundle(store.loadBundle(), bundleSha256);
            if (kubernetes) {
                // Kubernetes 里私有目录是每个 Pod 新建的内存盘，两层目录由服务自己建。AppRole 取证不建：目录与凭据由登记步骤放好，
                // 路径写错要报缺文件，不能悄悄建一个空的出来。
                store.createPrivateDirectories();
            }
            validator.validatePermissions(store);

            SpiffeId self = SpiffeId.forService(trustDomain, serviceName);
            OpenBaoSettings settings = OpenBaoSettings.from(openBao, trustDomain);
            CertificateAuthorityClient authority = new OpenBaoCertificateAuthorityClient(settings, store, self,
                    serviceName + "." + trustDomain + ".internal", serviceName, bundleSha256);

            Clock clock = Clock.systemUTC();
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "fleet-identity-renewal");
                thread.setDaemon(true);
                return thread;
            });
            // 身份来源启动时自己再读一次身份文件，装进内存的是那一次读到的信任包：指纹交给它，由它对那一份再核对。上面那次核对
            // 只管在建目录、查权限之前尽早失败，两次读取之间文件可能被换（信任包可以放在私有目录之外）。
            RenewingWorkloadIdentitySource source = new RenewingWorkloadIdentitySource(store, self, authority, validator, clock,
                    scheduler, RandomGenerator.getDefault(), new IdentityMetrics(meterRegistry, clock), bundleSha256);
            try {
                source.start();
            } catch (RuntimeException e) {
                scheduler.shutdownNow();
                throw e;
            }
            log.info("服务身份 {} 已就绪（启动模式 {}），证书到期 {}", self, startupModes(), source.current().notAfter());
            return new WorkloadIdentityRuntime(source, scheduler);
        }

        RenewingWorkloadIdentitySource source() {
            return source;
        }

        @Override
        public void close() {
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
            return new IllegalStateException("服务身份已启用（启动模式 " + startupModes() + "），但 " + key + " 未配置");
        }
    }

    private static String startupModes() {
        return "rpc=" + SecurityStartupModes.of("rpc").map(Enum::name).orElse("未记")
                + "，http=" + SecurityStartupModes.of("http").map(Enum::name).orElse("未记");
    }
}
