package com.kellen.config.dubbo;

import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.config.ConfigPostProcessor;
import org.apache.dubbo.config.ServiceConfig;

/**
 * 关掉 Dubbo 3.3.7 自带的 {@code ExceptionFilter}：给每个服务的 filter 追加 {@code -exception}，由 {@link ProviderExceptionFilter} 接手它
 * 的两件事（记日志、把异常换成调用方解得开的）。
 *
 * <p>{@code ExceptionFilter} 写在 Dubbo 序列化白名单（3.2 起缺省 STRICT）之前：{@code java.*}、{@code javax.*}、{@code jakarta.*}
 * 开头的异常与 {@code RpcException} 原样放过，原因链与被抑制的异常不管，所以挡不住编码失败断整条连接；包一层时又把原异常的整段栈
 * 放进消息发给调用方。它的两件事都在过滤器回调（{@code Filter.Listener}）里做，回调在整条链返回之后才执行：与出口整形叠在一起时，
 * 它看到的已是整形后的异常，每个都再记一行 ERROR，记的是没有原异常的内容；同步抛出的（{@code onError}）不分有意无意都记，身份校验、
 * 并发上限的拒绝也成了 ERROR。所以替换、不叠加（设计补充“提供方异常的出口整形”）。</p>
 *
 * <p>做法与 {@link SecurityPropagationExclusion} 相同：Dubbo 在属性绑定之后、拼导出 URL 之前调用本类（{@code ServiceConfig} 的
 * {@code postProcessConfig}），服务原有的 filter 配置留在前面，已有的项不重复加；与 {@code dubbo.provider.filter} 按
 * {@code @Parameter(append = true)} 拼在一起。引用不动：{@code ExceptionFilter} 只在提供方。</p>
 *
 * <p>不设开关：这是传输上的正确性修正，退回按 utils 版本回滚。用 filter 配置去掉 {@code kellenProviderException} 时，
 * {@code ExceptionFilter} 仍然不在，两边都不整形，不要这样配。</p>
 *
 * @author 孙凯伦
 */
@Activate
public class ExceptionFilterExclusion implements ConfigPostProcessor {

    /**
     * 提供方排除项：Dubbo 自带的 {@code ExceptionFilter}（扩展名 {@code exception}）。
     */
    static final String PROVIDER_EXCLUSION = "-exception";

    @Override
    @SuppressWarnings("rawtypes")
    public void postProcessServiceConfig(ServiceConfig serviceConfig) {
        serviceConfig.setFilter(SecurityPropagationExclusion.append(serviceConfig.getFilter(), PROVIDER_EXCLUSION));
    }
}
