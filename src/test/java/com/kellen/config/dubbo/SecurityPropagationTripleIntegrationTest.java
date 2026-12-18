package com.kellen.config.dubbo;

import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.FleetAuthenticationToken;
import com.kellen.security.oauth2.SecurityContextResult;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Triple 连接下，调用端线程的安全上下文不随 Dubbo 调用传给提供方。
 *
 * <p>Dubbo 3.3.7 自带一套 Spring Security 集成：调用端的 {@code authenticationPrepare} 会把
 * {@code SecurityContextHolder} 里的认证对象序列化后放进附件 {@code security_authentication_context}，
 * 资源服务器认证后发起的每次 Dubbo 调用都会带上访问令牌原文。utils 2.1.2 起由
 * {@link SecurityPropagationExclusion} 把这套过滤器排除。</p>
 *
 * <p>提供方与调用端都在本进程，调用端经 {@link InterruptingTcpProxy} 连到只绑回环地址的提供方（同
 * {@link ConsumerRetryTripleIntegrationTest}）。每个用例新建、结束即销毁 {@link FrameworkModel}。</p>
 */
class SecurityPropagationTripleIntegrationTest {

    static final String AUTHENTICATION_ATTACHMENT = "security_authentication_context";

    private final RetryProbeProvider provider = new RetryProbeProvider();

    private FrameworkModel framework;

    private ServiceConfig<RetryProbeService> service;

    private InterruptingTcpProxy proxy;

    private ReferenceConfig<RetryProbeService> reference;

    @BeforeEach
    void exportAndRefer() throws Exception {
        framework = new FrameworkModel();
        ApplicationModel application = framework.defaultApplication();
        // 只测 Triple RPC：不经 Spring 启动的 Dubbo 拿不到 Spring 上下文，Triple 的 Spring REST 适配器会导出失败
        // （同 FleetSecurityContextDroppedConnectionTest）。
        application.modelEnvironment().updateAppConfigMap(Map.of("dubbo.protocol.triple.rest.enabled", "false"));
        ApplicationConfig applicationConfig = new ApplicationConfig("security-propagation-test");
        applicationConfig.setQosEnable(false);
        applicationConfig.setShutwait("100");
        application.getApplicationConfigManager().setApplication(applicationConfig);
        ModuleModel module = application.newModule();

        service = new ServiceConfig<>(module);
        service.setInterface(RetryProbeService.class);
        service.setRef(provider);
        service.setRegistry(new RegistryConfig(RegistryConfig.NO_AVAILABLE));
        ProtocolConfig protocol = new ProtocolConfig("tri", RetryFixtures.freeLoopbackPort());
        protocol.setHost(InetAddress.getLoopbackAddress().getHostAddress());
        service.setProtocol(protocol);
        service.export();

        // Dubbo 连本机回环地址时会换成本机地址（NetUtils#filterLocalHost），代理就监听那个地址。
        proxy = InterruptingTcpProxy.start(InetAddress.getByName(NetUtils.getLocalHost()),
                service.getExportedUrls().get(0).getPort());
        reference = new ReferenceConfig<>(module);
        reference.setInterface(RetryProbeService.class);
        reference.setUrl("tri://" + NetUtils.getLocalHost() + ":" + proxy.port() + "/" + RetryProbeService.class.getName());
        reference.setScope("remote");
        reference.setCheck(false);
        reference.setLazy(true);
        reference.setTimeout(3000);
    }

    @AfterEach
    void stopDubboAndProxy() throws Exception {
        SecurityContextHolder.clearContext();
        reference.destroy();
        service.unexport();
        proxy.close();
        framework.destroy();
    }

    @Test
    void consumerCallCarriesNoAuthenticationAttachment() {
        AtomicReference<Object> seen = new AtomicReference<>();
        provider.onNextCall(() -> seen.set(RpcContext.getServerAttachment().getObjectAttachment(AUTHENTICATION_ATTACHMENT)));
        RetryProbeService probe = reference.get();

        SecurityContextHolder.getContext().setAuthentication(syntheticToken());
        try {
            assertThat(probe.write("a")).isEqualTo("write:a");
        } finally {
            SecurityContextHolder.clearContext();
        }

        assertThat(provider.calls("write")).isEqualTo(1);
        assertThat(seen.get()).as("提供方收到的认证附件").isNull();
    }

    /**
     * 真实导出的提供方 URL 带上两项排除：服务端过滤器链按它激活，Spring Security 的认证解析与异常转换不会装上。
     */
    @Test
    void exportedProviderUrlExcludesSpringSecurityFilters() {
        String filter = service.getExportedUrls().get(0).getParameter(CommonConstants.SERVICE_FILTER_KEY);

        assertThat(filter).isNotNull();
        assertThat(Arrays.stream(filter.split(",")).map(String::trim))
                .contains("-authenticationResolver", "-authenticationExceptionTranslator");
    }

    /**
     * @return 合成的用户认证对象：令牌值是固定的假值，不对应任何真实签发
     */
    private static FleetAuthenticationToken syntheticToken() {
        Jwt jwt = Jwt.withTokenValue("synthetic-token").header("alg", "RS256").subject("kc-synthetic")
                .claim("user_id", "u1").build();
        SecurityUser user = new SecurityUser("u1", "synthetic", "t1", List.of("perm:read"));
        return new FleetAuthenticationToken(jwt, SecurityContextResult.ok(user),
                List.of(new SimpleGrantedAuthority("perm:read")), "u1");
    }
}
