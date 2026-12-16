package com.kellen.http.internal;

import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.FleetResilienceAutoConfiguration;
import com.kellen.security.http.FleetHttpSecurityAutoConfiguration;
import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.WorkloadIdentitySource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.client.loadbalancer.reactive.ReactiveLoadBalancer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;

/**
 * 内部 HTTP 客户端（{@link FleetInternalHttp}），只在有服务发现与 LoadBalancer 时生效。HTTP 启动模式不是 off 时走 mTLS（需要身份来源），
 * 是 off 时明文。熔断与并发上限用 {@code fleetResilience}（没有时不熔断、不限并发），各段超时与连接池读 {@code fleet.http.internal.*}。
 */
@AutoConfiguration(after = {FleetHttpSecurityAutoConfiguration.class, FleetWorkloadIdentityAutoConfiguration.class,
        FleetResilienceAutoConfiguration.class},
        afterName = {"org.springframework.cloud.client.discovery.simple.SimpleDiscoveryClientAutoConfiguration",
                "org.springframework.cloud.client.discovery.composite.CompositeDiscoveryClientAutoConfiguration",
                "org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration",
                "org.springframework.cloud.loadbalancer.config.BlockingLoadBalancerClientAutoConfiguration",
                "com.alibaba.cloud.nacos.discovery.NacosDiscoveryAutoConfiguration",
                "com.alibaba.cloud.nacos.discovery.NacosDiscoveryClientConfiguration"})
@ConditionalOnClass({LoadBalancerClient.class, WebClient.class})
@ConditionalOnBean({DiscoveryClient.class, LoadBalancerClient.class})
@EnableConfigurationProperties(FleetInternalHttpProperties.class)
public class FleetInternalHttpAutoConfiguration {

    /**
     * @param environment 环境（每次取当前的签名钥）
     * @return 灰度目标
     */
    @Bean
    @ConditionalOnMissingBean
    public CanaryTargetResolver canaryTargetResolver(Environment environment) {
        return new CanaryTargetResolver(() -> environment.getProperty("traffic.governance.canary.signing-key"), Clock.systemUTC());
    }

    /**
     * @param environment 环境（每次读当前的灰度配置与签名钥）
     * @return 本实例所在的灰度泳道（给没有外部请求可跟的内部调用定目标，如取事务令牌的公钥集合）
     */
    @Bean
    @ConditionalOnMissingBean
    public InstanceCanaryLane instanceCanaryLane(Environment environment) {
        return new InstanceCanaryLane(environment, Clock.systemUTC());
    }

    /**
     * @param canary        灰度目标
     * @param loadBalancers 响应式 LoadBalancer
     * @param loadBalancer  阻塞式 LoadBalancer
     * @param identity      身份来源（HTTP 启动模式不是 off 时必须有）
     * @param resilience    熔断与并发上限；没有时不熔断、不限并发
     * @param properties    各段超时与连接池
     * @param environment   环境
     * @return 内部 HTTP 客户端
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public FleetInternalHttp fleetInternalHttp(CanaryTargetResolver canary, ReactiveLoadBalancer.Factory<ServiceInstance> loadBalancers,
                                               LoadBalancerClient loadBalancer, ObjectProvider<WorkloadIdentitySource> identity,
                                               ObjectProvider<FleetResilience> resilience, FleetInternalHttpProperties properties,
                                               Environment environment) {
        boolean tls = SecurityStartupModes.of(HttpAccessPolicy.LINK).orElse(SecurityMode.OFF) != SecurityMode.OFF;
        return new FleetInternalHttp(canary, loadBalancers, loadBalancer, tls ? identity.getObject() : null,
                environment.getProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN),
                resilience.getIfAvailable(FleetResilience::disabled), properties);
    }
}
