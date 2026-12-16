package com.kellen.config.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.ConfigPostProcessor;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 去掉 Dubbo 自带 {@code ExceptionFilter} 的配置后处理器：给每个服务的 filter 追加 {@code -exception}，由
 * {@link ProviderExceptionFilter} 接手；原有配置留在前面，不重复加；引用不动。
 */
class ExceptionFilterExclusionTest {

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
    void serviceWithoutFilterGetsTheExclusion() {
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(module);

        new ExceptionFilterExclusion().postProcessServiceConfig(service);

        assertThat(service.getFilter()).isEqualTo("-exception");
    }

    /** 服务原有的 filter 配置保留在前面；处理两次不重复加。 */
    @Test
    void existingFilterIsKeptInFrontAndTheExclusionAddedOnce() {
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(module);
        service.setFilter("-kellenProviderLimit");
        ExceptionFilterExclusion exclusion = new ExceptionFilterExclusion();

        exclusion.postProcessServiceConfig(service);
        exclusion.postProcessServiceConfig(service);

        assertThat(service.getFilter()).isEqualTo("-kellenProviderLimit,-exception");
    }

    /** 引用不动：{@code ExceptionFilter} 只在提供方。 */
    @Test
    void referencesAreLeftAlone() {
        ReferenceConfig<RetryProbeService> reference = new ReferenceConfig<>(module);
        reference.setFilter("-kellenConsumerRetry");
        ReferenceConfig<RetryProbeService> bare = new ReferenceConfig<>(module);

        new ExceptionFilterExclusion().postProcessReferConfig(reference);
        new ExceptionFilterExclusion().postProcessReferConfig(bare);

        assertThat(reference.getFilter()).isEqualTo("-kellenConsumerRetry");
        assertThat(bare.getFilter()).isNull();
    }

    @Test
    void extensionIsActivatedBySpi() {
        List<ConfigPostProcessor> processors = module.getExtensionLoader(ConfigPostProcessor.class)
                .getActivateExtension(URL.valueOf("configPostProcessor://"), (String[]) null);

        assertThat(processors).hasAtLeastOneElementOfType(ExceptionFilterExclusion.class);
    }

    /** Dubbo 导出服务时调用本类：导出的 URL 里服务的 filter 带上 {@code -exception}，与别的后处理器追加的排除项并存。 */
    @Test
    void exportedServicesCarryTheExclusion() {
        ApplicationModel application = module.getApplicationModel();
        ApplicationConfig config = new ApplicationConfig("exception-filter-exclusion-unit");
        config.setQosEnable(false);
        application.getApplicationConfigManager().setApplication(config);
        ServiceConfig<RetryProbeService> service = new ServiceConfig<>(module);
        service.setInterface(RetryProbeService.class);
        service.setRef(new RetryProbeProvider());
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        service.setProtocol(new ProtocolConfig("injvm"));
        try {
            service.export();

            String filter = service.getExportedUrls().get(0).getParameter(CommonConstants.SERVICE_FILTER_KEY);
            assertThat(Arrays.asList(filter.split(","))).contains("-exception", "-authenticationExceptionTranslator");
        } finally {
            service.unexport();
        }
    }
}
