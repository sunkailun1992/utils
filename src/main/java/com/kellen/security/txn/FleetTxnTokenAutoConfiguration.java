package com.kellen.security.txn;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.http.internal.FleetInternalHttpAutoConfiguration;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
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
 * 时远端的不再创建。</p>
 */
@AutoConfiguration(after = FleetInternalHttpAutoConfiguration.class)
@ConditionalOnProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN)
public class FleetTxnTokenAutoConfiguration {

    /** 事务令牌公钥集合的 bean 名。 */
    public static final String JWK_SOURCE = "txnJwkSource";

    /**
     * 经内部 HTTP 客户端从 user 取的公钥集合。
     *
     * @param http 内部 HTTP 客户端
     * @return 从 user 取的公钥集合（带缓存与重取限频；容器关闭时关掉）
     */
    @Bean(JWK_SOURCE)
    @ConditionalOnMissingBean(name = JWK_SOURCE)
    @ConditionalOnBean(FleetInternalHttp.class)
    public JWKSource<SecurityContext> txnJwkSource(FleetInternalHttp http) {
        return TxnJwkSources.remote(http);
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

    private static String trustDomain(Environment environment) {
        return environment.getRequiredProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN);
    }
}
