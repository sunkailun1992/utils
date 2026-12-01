package com.kellen.config.dubbo;

import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.config.ConfigPostProcessor;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 关掉 Dubbo 3.3.7 自带的 Spring Security 认证传递：给每个引用、每个服务的 filter 追加排除项。
 *
 * <p>dubbo.jar 自带这套集成，只要类路径上有 Spring Security 与 Jackson 2 就自动生效，没有开关：</p>
 * <ul>
 *     <li>调用端 {@code authenticationPrepare} 把 {@code SecurityContextHolder} 里的认证对象（含访问令牌原文、全部声明与
 *     业务上下文）序列化进附件 {@code security_authentication_context}；</li>
 *     <li>调用端 {@code contextHolderParametersSelectedTransfer} 把入站请求带来的这个附件原样转给下一跳；</li>
 *     <li>提供方 {@code authenticationResolver} 把附件反序列化进提供方线程的安全上下文，不校验令牌签名；</li>
 *     <li>提供方 {@code authenticationExceptionTranslator} 把提供方方法抛出的 Spring Security 异常改成 {@code RpcException}。</li>
 * </ul>
 * <p>服务群里没有提供方用它，而 Triple 是明文：令牌会被转给不是它受众的服务。这违背 RFC 9700 §4.9.3（资源服务器不得明文
 * 传输访问令牌），也违背 OWASP Identity Propagation Patterns Cheat Sheet（不为转发扩大受众，只发送接收方需要的属性）。
 * 四个都排，本服务就既不产生、也不解析这个附件。</p>
 *
 * <p>附件还有一条与本类无关的透传路：Dubbo 的 {@code ConsumerContextFilter} 在没有 {@code PenetrateAttachmentSelector}
 * 时，把入站请求的全部附件带给下一跳。所以上游仍是 2.1.1、本服务在处理它的请求时又调下游，这个附件会被原样转出去；
 * 服务群全部升到 2.1.2 之后没有产生方，这条路也就空了。</p>
 *
 * <p>Dubbo 在属性绑定之后、拼引用参数和导出 URL 之前调用本类（{@code ReferenceConfig}、{@code ServiceConfig} 的
 * {@code postProcessConfig}），{@code init = false} 的懒引用在第一次使用时同样经过。引用、服务上的 filter 与全局
 * {@code dubbo.consumer.filter}、{@code dubbo.provider.filter} 按 {@code @Parameter(append = true)} 拼在一起，服务自己写的
 * 排除（例如关掉统一重试）照样生效。用户身份走 {@code SecurityContextRpcService#resolve(userId, tenantId)} 或令牌交换，
 * 不靠附件。</p>
 *
 * @author 孙凯伦
 */
@Activate
public class SecurityPropagationExclusion implements ConfigPostProcessor {

    /**
     * 调用端排除项：认证对象写入附件、入站附件转给下一跳。
     */
    static final String CONSUMER_EXCLUSIONS = "-authenticationPrepare,-contextHolderParametersSelectedTransfer";

    /**
     * 提供方排除项：附件反序列化进安全上下文、Spring Security 异常翻译。
     */
    static final String PROVIDER_EXCLUSIONS = "-authenticationResolver,-authenticationExceptionTranslator";

    @Override
    @SuppressWarnings("rawtypes")
    public void postProcessReferConfig(ReferenceConfig referenceConfig) {
        referenceConfig.setFilter(append(referenceConfig.getFilter(), CONSUMER_EXCLUSIONS));
    }

    @Override
    @SuppressWarnings("rawtypes")
    public void postProcessServiceConfig(ServiceConfig serviceConfig) {
        serviceConfig.setFilter(append(serviceConfig.getFilter(), PROVIDER_EXCLUSIONS));
    }

    /**
     * 在 filter 配置后面追加排除项：原值原样保留在前面，已经有的项不重复加。
     *
     * @param filter     原有的 filter 配置，可为 null 或空
     * @param exclusions 逗号分隔的排除项
     * @return 追加后的 filter 配置
     */
    static String append(String filter, String exclusions) {
        if (StringUtils.isBlank(filter)) {
            return exclusions;
        }
        Set<String> present = Arrays.stream(filter.split(",")).map(String::trim).collect(Collectors.toSet());
        StringBuilder appended = new StringBuilder(filter);
        for (String exclusion : exclusions.split(",")) {
            if (present.add(exclusion)) {
                appended.append(',').append(exclusion);
            }
        }
        return appended.toString();
    }
}
