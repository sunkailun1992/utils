package com.kellen.security.oauth2;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 访问 Keycloak 的缺省超时：取令牌的请求、取元数据与公钥的请求，Keycloak 卡住时都要在有限时间内失败，不能无限等待。
 */
class FleetOAuth2PropertiesTest {

    @Test
    void tokenEndpointTimeoutsDefaultToFiveAndTenSeconds() {
        FleetOAuth2Properties.TokenEndpoint endpoint = new FleetOAuth2Properties().getTokenEndpoint();
        assertThat(endpoint.getConnectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(endpoint.getReadTimeout()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void keySetTimeoutsHaveTheDesignedDefaults() {
        FleetOAuth2Properties.JwkSet keySet = new FleetOAuth2Properties().getJwkSet();
        assertThat(keySet.getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(keySet.getReadTimeout()).isEqualTo(Duration.ofSeconds(5));
    }
}
