package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.http.internal.FleetInternalHttpAutoConfiguration;
import com.kellen.http.internal.InstanceCanaryLane;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.rpc.FleetRpcSecurityPolicyAutoConfiguration;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.time.Clock;

/**
 * 事务令牌的验证与签名业务上下文的编解码，配了信任域（{@value FleetWorkloadIdentityAutoConfiguration#TRUST_DOMAIN}）才生效。
 *
 * <p>公钥集合 {@value #JWK_SOURCE} 缺省经内部 HTTP 客户端从 user 取；user 自己提供同名的本地 bean（直接取发布中的公钥集合，不走网络）
 * 时远端的不再创建。有内部 HTTP 客户端与策略表时，另注册向 user 申请事务令牌的客户端（{@link HttpTxnTokenServiceClient}）。
 * 有用户上下文模式时，另注册资源服务器给外部请求开事务令牌会话的工厂（{@link TxnTokenSessions}）。</p>
 */
@AutoConfiguration(after = {FleetInternalHttpAutoConfiguration.class, FleetRpcSecurityPolicyAutoConfiguration.class,
        FleetUserContextAutoConfiguration.class})
@ConditionalOnProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN)
public class FleetTxnTokenAutoConfiguration {

    /** 事务令牌公钥集合的 bean 名。 */
    public static final String JWK_SOURCE = "txnJwkSource";

    /**
     * 经内部 HTTP 客户端按本实例所在的泳道从 user 取的公钥集合。
     *
     * @param http 内部 HTTP 客户端
     * @param lane 本实例所在的灰度泳道
     * @return 从 user 取的公钥集合（带缓存与重取限频；容器关闭时关掉）
     */
    @Bean(JWK_SOURCE)
    @ConditionalOnMissingBean(name = JWK_SOURCE)
    @ConditionalOnBean(FleetInternalHttp.class)
    public JWKSource<SecurityContext> txnJwkSource(FleetInternalHttp http, InstanceCanaryLane lane) {
        return TxnJwkSources.remote(http, lane::snapshot);
    }

    /**
     * 按本信任域验证事务令牌。
     *
     * @param keys        公钥集合
     * @param environment 环境
     * @return 事务令牌验证器
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(name = JWK_SOURCE)
    public TxnTokenVerifier txnTokenVerifier(@Qualifier(JWK_SOURCE) JWKSource<SecurityContext> keys, Environment environment) {
        return new TxnTokenVerifier(keys, trustDomain(environment), Clock.systemUTC());
    }

    /**
     * 按本信任域编解码签名的业务上下文。
     *
     * @param keys        公钥集合
     * @param environment 环境
     * @return 签名业务上下文的编解码器
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(name = JWK_SOURCE)
    public SignedContextCodec signedContextCodec(@Qualifier(JWK_SOURCE) JWKSource<SecurityContext> keys, Environment environment) {
        return new SignedContextCodec(keys, trustDomain(environment), Clock.systemUTC());
    }

    /**
     * 向 user 的令牌服务申请事务令牌的客户端：{@code client_id} 是本服务名，{@code audience} 是信任域，范围由策略表推出。
     *
     * @param http        内部 HTTP 客户端
     * @param policy      策略表
     * @param environment 环境
     * @return 令牌服务客户端
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({FleetInternalHttp.class, RpcAccessPolicy.class})
    public TxnTokenServiceClient txnTokenServiceClient(FleetInternalHttp http, RpcAccessPolicy policy, Environment environment) {
        return new HttpTxnTokenServiceClient(http, environment.getRequiredProperty("spring.application.name"), trustDomain(environment),
                policy);
    }

    /**
     * 资源服务器给每个外部请求开事务令牌会话的工厂：验证器、令牌服务客户端、策略表都可以没有（没有验证器时入站头按公钥集合暂不可用，
     * 没有客户端时拿不到令牌，没有策略表时本服务不是申请方）。
     *
     * @param modes       用户上下文模式
     * @param verifier    事务令牌验证器
     * @param client      令牌服务客户端
     * @param policy      策略表
     * @param environment 环境
     * @return 会话工厂
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(UserContextModes.class)
    public TxnTokenSessions txnTokenSessions(UserContextModes modes, ObjectProvider<TxnTokenVerifier> verifier,
                                             ObjectProvider<TxnTokenServiceClient> client, ObjectProvider<RpcAccessPolicy> policy,
                                             Environment environment) {
        return new TxnTokenSessions(modes, verifier.getIfAvailable(), client.getIfAvailable(), policy.getIfAvailable(),
                environment.getRequiredProperty("spring.application.name"));
    }

    private static String trustDomain(Environment environment) {
        return environment.getRequiredProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN);
    }
}
