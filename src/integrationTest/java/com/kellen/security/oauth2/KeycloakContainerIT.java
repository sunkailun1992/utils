package com.kellen.security.oauth2;

import com.kellen.test.containers.SharedKeycloak;
import com.kellen.test.containers.SharedKeycloak.KeycloakConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 对容器里真实 Keycloak 26.8.2 的端到端测试（HTTP），用 fleet-test-support 的 {@link SharedKeycloak}。
 *
 * <p>测试域 {@code github-dev} 由 fleet-test-support 的 realm 模板导入，与 utils/ops/github-dev/keycloak/terraform 一致；
 * github-api 作用域的三个映射器（受众 github-api、github-ai 与 user_id）直接挂在网关客户端上：导入文件里写 clientScopes
 * 会让 Keycloak 不再建内置作用域，签出的令牌声明与正式域相同。客户端密钥与测试口令每次启动现生成。</p>
 *
 * <p>CI 里运行；本机没有 Docker 时跳过。同样三条走 HTTPS 见 {@link KeycloakTlsContainerIT}。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class KeycloakContainerIT extends KeycloakEndToEndTestSupport {

    @DynamicPropertySource
    static void container(DynamicPropertyRegistry registry) {
        register(registry, () -> SharedKeycloak.shared().issuer(), () -> SharedKeycloak.shared().aiClientSecret());
    }

    @Override
    protected Account account() {
        KeycloakConnection keycloak = SharedKeycloak.shared();
        return new Account(keycloak.issuer(), keycloak.testUsername(), keycloak.testPassword(), keycloak.testUserId(),
                keycloak.gatewayClientSecret());
    }
}
