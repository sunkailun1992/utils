package com.kellen.config.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ConfigPostProcessor;
import org.apache.dubbo.config.ConsumerConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.spring.security.filter.AuthenticationExceptionTranslatorFilter;
import org.apache.dubbo.spring.security.filter.ContextHolderAuthenticationPrepareFilter;
import org.apache.dubbo.spring.security.filter.ContextHolderAuthenticationResolverFilter;
import org.apache.dubbo.spring.security.filter.ContextHolderParametersSelectedTransferFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.kellen.config.dubbo.SecurityPropagationExclusion.CONSUMER_EXCLUSIONS;
import static com.kellen.config.dubbo.SecurityPropagationExclusion.PROVIDER_EXCLUSIONS;
import static com.kellen.config.dubbo.SecurityPropagationExclusion.append;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 排除 Dubbo 自带 Spring Security 过滤器的配置后处理器：追加规则、两个处理钩子与 SPI 激活。
 */
class SecurityPropagationExclusionTest {

    private FrameworkModel framework;

    private ModuleModel module;

    @BeforeEach
    void newModel() {
        framework = new FrameworkModel();
        module = framework.newApplication().getDefaultModule();
    }

    @AfterEach
    void destroyModel() {
        framework.destroy();
    }

    @Test
    void blankFilterBecomesTheExclusions() {
        assertThat(append(null, CONSUMER_EXCLUSIONS)).isEqualTo(CONSUMER_EXCLUSIONS);
        assertThat(append("", CONSUMER_EXCLUSIONS)).isEqualTo(CONSUMER_EXCLUSIONS);
    }

    @Test
    void existingFilterIsKeptInFront() {
        assertThat(append("-kellenConsumerRetry", CONSUMER_EXCLUSIONS)).isEqualTo("-kellenConsumerRetry," + CONSUMER_EXCLUSIONS);
    }

    @Test
    void exclusionAlreadyPresentIsNotRepeated() {
        List<String> items = Arrays.asList(append("-authenticationPrepare", CONSUMER_EXCLUSIONS).split(","));

        assertThat(items).containsExactly("-authenticationPrepare", "-contextHolderParametersSelectedTransfer");
    }

    @Test
    void appendingTwiceChangesNothing() {
        String once = append("-kellenConsumerRetry", CONSUMER_EXCLUSIONS);

        assertThat(append(once, CONSUMER_EXCLUSIONS)).isEqualTo(once);
    }

    @Test
    void referenceGetsTheConsumerExclusions() {
        ReferenceConfig<RetryProbeService> reference = new ReferenceConfig<>(module);
        reference.setFilter("-kellenConsumerRetry");

        new SecurityPropagationExclusion().postProcessReferConfig(reference);

        assertThat(reference.getFilter()).isEqualTo("-kellenConsumerRetry," + CONSUMER_EXCLUSIONS);
    }

    @Test
    void serviceGetsTheProviderExclusions() {
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(module);

        new SecurityPropagationExclusion().postProcessServiceConfig(service);

        assertThat(service.getFilter()).isEqualTo(PROVIDER_EXCLUSIONS);
    }

    @Test
    void extensionIsActivatedBySpi() {
        List<ConfigPostProcessor> processors = module.getExtensionLoader(ConfigPostProcessor.class)
                .getActivateExtension(URL.valueOf("configPostProcessor://"), (String[]) null);

        assertThat(processors).hasAtLeastOneElementOfType(SecurityPropagationExclusion.class);
    }

    /**
     * {@code init = false} 的懒引用在第一次使用时初始化，Dubbo 实际拼出的引用参数里要带上排除项（后处理器在拼参数之前执行）。
     */
    @Test
    void lazyReferenceGetsTheExclusions() {
        ReferenceConfig<RetryProbeService> reference = directReference();
        reference.setInit(false);
        try {
            reference.get();

            assertThat(items(finalReferenceFilter(reference)))
                    .contains("-authenticationPrepare", "-contextHolderParametersSelectedTransfer");
        } finally {
            reference.destroy();
        }
    }

    /**
     * 服务在调用端全局写的排除（例如关掉统一重试）与本类的排除按 Dubbo 的 append 规则拼在一起，两者都生效。
     */
    @Test
    void consumerLevelFilterIsKeptAlongsideExclusions() {
        ReferenceConfig<RetryProbeService> reference = directReference();
        ConsumerConfig consumer = new ConsumerConfig(module);
        consumer.setFilter("-kellenConsumerRetry");
        reference.setConsumer(consumer);
        try {
            reference.get();
            String filter = finalReferenceFilter(reference);

            assertThat(items(filter))
                    .contains("-kellenConsumerRetry", "-authenticationPrepare", "-contextHolderParametersSelectedTransfer");
            assertThat(clusterFilters(filter))
                    .noneMatch(ConsumerRetryClusterFilter.class::isInstance)
                    .noneMatch(ContextHolderAuthenticationPrepareFilter.class::isInstance);
        } finally {
            reference.destroy();
        }
    }

    /**
     * 只排掉这四个 Spring Security 过滤器，utils 自己的过滤器都还在；不排时它们确实是激活的，避免空过。
     */
    @Test
    void activatedFiltersExcludeOnlySpringSecurityOnes() {
        assertThat(clusterFilters(null))
                .hasAtLeastOneElementOfType(ContextHolderAuthenticationPrepareFilter.class)
                .hasAtLeastOneElementOfType(ContextHolderParametersSelectedTransferFilter.class);
        assertThat(clusterFilters(CONSUMER_EXCLUSIONS))
                .noneMatch(ContextHolderAuthenticationPrepareFilter.class::isInstance)
                .noneMatch(ContextHolderParametersSelectedTransferFilter.class::isInstance)
                .hasAtLeastOneElementOfType(DubboCanaryClusterFilter.class)
                .hasAtLeastOneElementOfType(ConsumerRetryClusterFilter.class);
        assertThat(consumerFilters(CONSUMER_EXCLUSIONS))
                .hasAtLeastOneElementOfType(UnprocessedRequestFilter.class)
                .hasAtLeastOneElementOfType(DubboContextPropagationFilter.class);

        assertThat(providerFilters(null))
                .hasAtLeastOneElementOfType(ContextHolderAuthenticationResolverFilter.class)
                .hasAtLeastOneElementOfType(AuthenticationExceptionTranslatorFilter.class);
        assertThat(providerFilters(PROVIDER_EXCLUSIONS))
                .noneMatch(ContextHolderAuthenticationResolverFilter.class::isInstance)
                .noneMatch(AuthenticationExceptionTranslatorFilter.class::isInstance)
                .hasAtLeastOneElementOfType(DubboContextPropagationFilter.class);
    }

    /**
     * @return 指向不存在地址的直连懒引用（不检查提供方、不建连接）
     */
    private ReferenceConfig<RetryProbeService> directReference() {
        ApplicationModel application = module.getApplicationModel();
        if (application.getApplicationConfigManager().getApplication().isEmpty()) {
            ApplicationConfig config = new ApplicationConfig("security-propagation-unit");
            config.setQosEnable(false);
            application.getApplicationConfigManager().setApplication(config);
        }
        ReferenceConfig<RetryProbeService> reference = new ReferenceConfig<>(module);
        reference.setInterface(RetryProbeService.class);
        reference.setUrl("tri://provider.test:31001/" + RetryProbeService.class.getName());
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        return reference;
    }

    private static String finalReferenceFilter(ReferenceConfig<?> reference) {
        return (String) reference.getServiceMetadata().getAttachments().get(CommonConstants.REFERENCE_FILTER_KEY);
    }

    private static List<String> items(String filter) {
        return Arrays.asList(filter.split(","));
    }

    private List<ClusterFilter> clusterFilters(String filter) {
        return module.getExtensionLoader(ClusterFilter.class)
                .getActivateExtension(consumerUrl(filter), CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER);
    }

    private List<Filter> consumerFilters(String filter) {
        return module.getExtensionLoader(Filter.class)
                .getActivateExtension(consumerUrl(filter), CommonConstants.REFERENCE_FILTER_KEY, CommonConstants.CONSUMER);
    }

    private URL consumerUrl(String filter) {
        return filter == null ? RetryFixtures.providerUrl(module, 31001)
                : RetryFixtures.providerUrl(module, 31001, CommonConstants.REFERENCE_FILTER_KEY, filter);
    }

    private List<Filter> providerFilters(String filter) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put("side", "provider");
        parameters.put("interface", RetryFixtures.INTERFACE);
        if (filter != null) {
            parameters.put(CommonConstants.SERVICE_FILTER_KEY, filter);
        }
        URL url = new URL("tri", "provider.test", 31001, RetryFixtures.INTERFACE, parameters).setScopeModel(module);
        return module.getExtensionLoader(Filter.class)
                .getActivateExtension(url, CommonConstants.SERVICE_FILTER_KEY, CommonConstants.PROVIDER);
    }
}
