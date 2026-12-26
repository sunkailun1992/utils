package com.kellen.config.dubbo;

import com.kellen.config.web.ReqConfig;
import com.kellen.security.config.TenantProperties;
import com.kellen.security.rpc.FleetRpcSecurityPolicyAutoConfiguration;
import com.kellen.traffic.CanaryAutoConfiguration;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.spring.extension.SpringExtensionInjector;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;

import java.time.Instant;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 按 Dubbo 运行时的方式创建过滤器，验证它们拿到的是 Spring 里的灰度规则、策略表和绑定好的配置。
 *
 * <p>Dubbo 创建扩展后按 setter 名到 Spring 容器里取 Bean，不按类型找，对不上就静默跳过；直接 new 过滤器再调 setter 的单元测试
 * 覆盖不到这条路径。</p>
 */
class DubboContextPropagationFilterInjectionTest {

    private static final String SERVICE = "com.kellen.TestService";

    /** report 的灰度实例；策略表里测试接口由 user 提供，user 也有灰度实例。 */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CanaryAutoConfiguration.class, FleetRpcSecurityPolicyAutoConfiguration.class))
            .withUserConfiguration(ServiceWiring.class)
            .withPropertyValues(
                    "spring.application.name=report",
                    "spring.cloud.nacos.discovery.metadata.[traffic.lane]=canary",
                    "traffic.governance.canary.enabled=true",
                    "traffic.governance.canary.tag=" + CanaryTestPolicies.TAG,
                    "traffic.governance.canary.signing-key=" + CanaryTestPolicies.KEY,
                    "traffic.governance.canary.services=report,user",
                    "fleet.security.rpc.services.[" + SERVICE + "].provider=user",
                    "tenant.header-names=X-Kellen-Tenant");

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        CanaryContext.clear();
    }

    @Test
    void injectedFilterAcceptsGrantSignedWithConfiguredKey() {
        runner.run(context -> withDubboModule(context, module -> {
            RpcInvocation invocation = invocation();
            invocation.setAttachment(CanaryGrant.ATTACHMENT, CanaryTestPolicies.grantFor("report"));

            assertThat(contextFilter(module).invoke(invoker(CommonConstants.PROVIDER), invocation).getValue()).isEqualTo("ok");
        }));
    }

    @Test
    void injectedFilterRejectsCallWithoutGrantOnACanaryInstance() {
        runner.run(context -> withDubboModule(context, module ->
                assertThatThrownBy(() -> contextFilter(module).invoke(invoker(CommonConstants.PROVIDER), invocation()))
                        .isInstanceOf(RpcException.class)
                        .hasMessageContaining("requires a grant")));
    }

    /** 选路过滤器两个 Bean 都按名字注入：缺灰度规则就不会加标签，缺策略表就会报“不在策略表里”。 */
    @Test
    void injectedRoutingFilterSignsForTheProviderInThePolicy() {
        runner.run(context -> withDubboModule(context, module -> {
            CanaryContext.set(CanaryTestPolicies.MARKED);
            RpcInvocation invocation = invocation();

            module.getExtensionLoader(ClusterFilter.class).getExtension("kellenCanaryRouting")
                    .invoke(invoker(CommonConstants.CONSUMER), invocation);

            assertThat(invocation.getAttachment(CommonConstants.TAG_KEY)).isEqualTo(CanaryTestPolicies.TAG);
            CanaryGrant grant = CanaryGrant.verify(invocation.getAttachment(CanaryGrant.ATTACHMENT), CanaryTestPolicies.KEY,
                    Instant.now());
            assertThat(grant).isNotNull();
            assertThat(grant.service()).isEqualTo("user");
        }));
    }

    @Test
    void injectedFilterAttachesTenantUnderConfiguredHeaderNames() {
        runner.run(context -> withDubboModule(context, module -> {
            TenantContextHolder.setTenantId("1001");
            RpcInvocation invocation = invocation();

            contextFilter(module).invoke(invoker(CommonConstants.CONSUMER), invocation);

            assertThat(invocation.getAttachment("X-Kellen-Tenant")).isEqualTo("1001");
            assertThat(invocation.getAttachment("tenantId")).isNull();
        }));
    }

    @Test
    void ambiguousPropertiesBeansAreNotAliased() {
        new ApplicationContextRunner()
                .withUserConfiguration(DubboExtensionPropertiesAliasConfig.class, TwoTenantPropertiesBeans.class)
                .run(context -> assertThat(context.containsBean("tenantProperties")).isFalse());
    }

    /**
     * 与 Dubbo 的 {@code DubboContextPostProcessor} 一致：应用级、模块级注入器都绑定 Spring 容器，再由扩展加载器创建过滤器。
     */
    private static void withDubboModule(ApplicationContext context, Consumer<ModuleModel> assertions) {
        FrameworkModel framework = new FrameworkModel();
        try {
            ApplicationModel application = framework.newApplication();
            ModuleModel module = application.newModule();
            SpringExtensionInjector.get(application).init(context);
            SpringExtensionInjector.get(module).init(context);
            assertions.accept(module);
        } finally {
            framework.destroy();
        }
    }

    private static Filter contextFilter(ModuleModel module) {
        return module.getExtensionLoader(Filter.class).getExtension("kellenContextPropagation");
    }

    private static RpcInvocation invocation() {
        return new RpcInvocation("test", "TestService", "", new Class<?>[0], new Object[0]);
    }

    @SuppressWarnings("unchecked")
    private static Invoker<Object> invoker(String side) {
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(URL.valueOf("tri://127.0.0.1:20880/" + SERVICE)
                .addParameter(CommonConstants.SIDE_KEY, side));
        when(invoker.getInterface()).thenReturn(Object.class);
        when(invoker.invoke(any())).thenReturn(new AppResponse("ok"));
        return invoker;
    }

    /**
     * 模拟业务服务的装配：{@link ReqConfig} 注册配置属性，Dubbo 相关配置随业务服务对 {@code com.kellen} 的组件扫描进入容器。
     */
    @Configuration(proxyBeanMethods = false)
    @Import(ReqConfig.class)
    @ComponentScan(basePackageClasses = DubboContextPropagationFilter.class,
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*Test.*"))
    static class ServiceWiring {
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoTenantPropertiesBeans {

        @Bean
        TenantProperties primaryTenant() {
            return new TenantProperties();
        }

        @Bean
        TenantProperties secondaryTenant() {
            return new TenantProperties();
        }
    }
}
