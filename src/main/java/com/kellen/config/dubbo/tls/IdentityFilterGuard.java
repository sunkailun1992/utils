package com.kellen.config.dubbo.tls;

import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.config.AbstractConfig;
import org.apache.dubbo.config.ConfigPostProcessor;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ScopeModel;
import org.apache.dubbo.rpc.model.ScopeModelUtil;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 安全过滤器不能被配置去掉：启动模式不是 {@code off} 时，服务或引用最终的 filter 配置去掉了其中任何一个，就在导出或引用之前失败。
 * 提供方是身份过滤器 {@code kellenServiceIdentity} 与事务令牌过滤器 {@code kellenTxnTokenProvider}，消费方是身份过滤器
 * {@code kellenServerExpectation} 与事务令牌过滤器 {@code kellenTxnTokenConsumer}（两个事务令牌过滤器是设计第三期加的）。
 *
 * <p>白名单、服务端期望与用户上下文都在这些过滤器里执行，而 Dubbo 的 filter 配置能把它们去掉：{@code -名字} 去掉一个，{@code -default}
 * 去掉全部默认启用的。配置来源除了服务自己的 yml，还有 Dubbo 从配置中心读的外部配置（没配配置中心时 Dubbo 把注册中心当配置中心，
 * 读注册分组里的 {@code dubbo.properties}，而服务账号对注册分组有写权限）。设计要求策略不能让受它约束的服务自己改，所以这里不论
 * 配置从哪来，都按 Dubbo 拼 URL 的口径（提供方或消费方配置在前、服务或引用自己的在后，见 {@link AbstractConfig#appendParameters}）
 * 算出最终的 filter，过滤器不在就拒绝导出或引用，不放出一个不核对身份或用户上下文的提供方或消费方。显式列回（例如
 * {@code -default,kellenServerExpectation,kellenTxnTokenConsumer}）的照常放行；只列回身份过滤器的，按去掉了事务令牌过滤器拒绝。</p>
 *
 * <p>引用另有一项：没写协议的引用限定为 Triple 协议族（{@code tri,grpc}，2.1.7 起）。只有它们在建流前核对服务端证书；不限定时引用
 * 订阅提供方的全部协议，提供方同时导出别的协议就会被负载均衡随机选到、在消费方按 {@code no_tls} 拒绝。写明了协议的引用与 Dubbo
 * 内部模块的引用不动。</p>
 *
 * <p>唯一放过的是 Dubbo 自己的元数据服务（见 {@link #dubboOwnMetadataService}）：Dubbo 在应用的内部模块里导出它们，固定
 * {@code filter=-default}，拦下它提供方就不导出元数据服务，消费方本地元数据缓存未命中时找不到服务（2.1.5 的回归，2.1.6 修）。</p>
 *
 * <p>Dubbo 在属性绑定（含外部配置）之后、拼 URL 与导出之前调用本类；它把全部后处理器放进 HashSet 再调用，顺序不固定，另一个后处理器
 * {@code SecurityPropagationExclusion} 只追加 Spring Security 那四个过滤器的排除项，不影响这里的判断。</p>
 */
@Activate
public class IdentityFilterGuard implements ConfigPostProcessor {

    static final String PROVIDER_FILTER = "kellenServiceIdentity";

    static final String CONSUMER_FILTER = "kellenServerExpectation";

    /** 消费方的事务令牌过滤器（设计第三期）。 */
    static final String TXN_CONSUMER_FILTER = "kellenTxnTokenConsumer";

    /** 提供方的事务令牌过滤器（设计第三期）。 */
    static final String TXN_PROVIDER_FILTER = "kellenTxnTokenProvider";

    private static final List<String> PROVIDER_FILTERS = List.of(PROVIDER_FILTER, TXN_PROVIDER_FILTER);

    private static final List<String> CONSUMER_FILTERS = List.of(CONSUMER_FILTER, TXN_CONSUMER_FILTER);

    @Override
    @SuppressWarnings("rawtypes")
    public void postProcessServiceConfig(ServiceConfig serviceConfig) {
        if (!enforced(serviceConfig.getScopeModel()) || dubboOwnMetadataService(serviceConfig)) {
            return;
        }
        Map<String, String> parameters = new HashMap<>();
        if (serviceConfig.getProvider() != null) {
            AbstractConfig.appendParameters(parameters, serviceConfig.getProvider());
        }
        AbstractConfig.appendParameters(parameters, serviceConfig);
        require(parameters.get(CommonConstants.SERVICE_FILTER_KEY), PROVIDER_FILTERS, "导出", serviceConfig.getInterface());
    }

    @Override
    @SuppressWarnings("rawtypes")
    public void postProcessReferConfig(ReferenceConfig referenceConfig) {
        if (!enforced(referenceConfig.getScopeModel())) {
            return;
        }
        Map<String, String> parameters = new HashMap<>();
        if (referenceConfig.getConsumer() != null) {
            AbstractConfig.appendParameters(parameters, referenceConfig.getConsumer());
        }
        AbstractConfig.appendParameters(parameters, referenceConfig);
        require(parameters.get(CommonConstants.REFERENCE_FILTER_KEY), CONSUMER_FILTERS, "引用", referenceConfig.getInterface());
        ScopeModel scope = referenceConfig.getScopeModel();
        if (StringUtils.isEmpty(parameters.get(CommonConstants.PROTOCOL_KEY)) && (scope == null || !scope.isInternal())) {
            // 只有 Triple 协议族在建流前核对服务端证书。没写协议的引用会订阅提供方的全部协议（ProtocolServiceKey 空协议匹配全部），
            // 提供方同时导出别的协议时负载均衡会随机选到它，被期望过滤器按 no_tls 拒绝、不换实例；限定协议就只选 Triple 的实例
            referenceConfig.setProtocol(String.join(",", ServerExpectationFilter.TRIPLE_PROTOCOLS));
        }
    }

    /**
     * Dubbo 自己的元数据服务：{@code InternalServiceConfigBuilder} 在应用的内部模块里建（{@code ScopeModel#isInternal()}），固定
     * {@code filter=-default}（框架接口不经过滤器链），接口只认 {@code MetadataService}、{@code MetadataServiceV2}，与消费端不经过滤器链
     * 时只认的两个接口相同（{@link ServerIdentityClientStreamFactory#DUBBO_METADATA_SERVICES}）。调用方仍要过 mTLS 握手（信任域内的
     * 证书），即设计里“框架接口接受信任域内任意身份”。业务模块里同名的接口、内部模块里别的服务（指标服务、MCP 等）照常核对。
     *
     * @param serviceConfig 服务配置
     * @return 是否 Dubbo 自己导出的元数据服务
     */
    static boolean dubboOwnMetadataService(ServiceConfig<?> serviceConfig) {
        ScopeModel scope = serviceConfig.getScopeModel();
        return scope != null && scope.isInternal()
                && ServerIdentityClientStreamFactory.DUBBO_METADATA_SERVICES.contains(serviceConfig.getInterface());
    }

    /**
     * 按 Dubbo 选取激活扩展的规则判断：{@code -名字} 一定去掉；{@code -default} 去掉全部默认启用的，显式列出的除外。
     *
     * @param filters 最终的 filter 配置，可为空
     * @param name    过滤器的扩展名
     * @return 过滤器是否仍在
     */
    static boolean active(String filters, String name) {
        if (filters == null || filters.isBlank()) {
            return true;
        }
        List<String> names = Arrays.stream(filters.split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
        if (names.contains(CommonConstants.REMOVE_VALUE_PREFIX + name)) {
            return false;
        }
        return !names.contains(CommonConstants.REMOVE_VALUE_PREFIX + CommonConstants.DEFAULT_KEY) || names.contains(name);
    }

    private static void require(String filters, List<String> names, String action, String interfaceName) {
        for (String name : names) {
            if (!active(filters, name)) {
                throw new IllegalStateException("服务间调用的安全模式不是 off，但接口 " + interfaceName + " 最终的 filter 配置（" + filters
                        + "）去掉了安全过滤器 " + name + "，拒绝" + action + "。检查服务与 Dubbo 配置中心里的 dubbo.provider.filter、"
                        + "dubbo.consumer.filter 以及服务或引用自己的 filter");
            }
        }
    }

    private static boolean enforced(ScopeModel scopeModel) {
        ApplicationModel application = ScopeModelUtil.getApplicationModel(scopeModel);
        return DubboIdentityBridge.forModel(application).filter(installed -> installed.startupMode() != RpcSecurityMode.OFF).isPresent()
                || DubboIdentityBridge.missingWhileEnabled(application);
    }
}
