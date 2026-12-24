package com.kellen.security.identity.openbao;

import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.SpiffeId;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 由 {@code fleet.security.identity.openbao} 组装连接参数：缺省用 AppRole 取证、不带命名空间；配了 Kubernetes 取证或命名空间才带上。
 */
class OpenBaoSettingsTest {

    @Test
    void bootstrapsWithAppRoleAndNoNamespaceByDefault() {
        OpenBaoSettings settings = OpenBaoSettings.from(openBao(), "github-dev");

        assertThat(settings.kubernetes()).isNull();
        assertThat(settings.namespace()).isNull();
        assertThat(settings.appRoleMount()).isEqualTo("approle");
        assertThat(settings.serverIdentity()).isEqualTo(SpiffeId.parse("spiffe://github-dev/openbao"));
    }

    @Test
    void kubernetesBootstrapCarriesTheMountRoleAndTokenFile() {
        IdentityProperties.OpenBao openBao = openBao();
        openBao.setBootstrap(IdentityProperties.Bootstrap.KUBERNETES);
        openBao.getKubernetes().setRole("user-ci");
        openBao.getKubernetes().setTokenFile(Path.of("/var/run/secrets/fleet/openbao/token"));

        OpenBaoSettings settings = OpenBaoSettings.from(openBao, "github-ci");

        assertThat(settings.kubernetes()).isEqualTo(
                new OpenBaoSettings.KubernetesLogin("kubernetes", "user-ci", Path.of("/var/run/secrets/fleet/openbao/token")));
    }

    /** 只填了 Kubernetes 的几项、取证方式没改时仍是 AppRole：免得一份留着 kubernetes.* 的配置在本机悄悄换了取证方式。 */
    @Test
    void kubernetesSettingsAloneDoNotSwitchTheBootstrap() {
        IdentityProperties.OpenBao openBao = openBao();
        openBao.getKubernetes().setTokenFile(Path.of("/var/run/secrets/fleet/openbao/token"));

        assertThat(OpenBaoSettings.from(openBao, "github-dev").kubernetes()).isNull();
    }

    @Test
    void blankNamespaceMeansNone() {
        IdentityProperties.OpenBao openBao = openBao();
        openBao.setNamespace("  ");

        assertThat(OpenBaoSettings.from(openBao, "github-dev").namespace()).isNull();
    }

    /** user 签事务令牌的 Transit 会话与领证书在同一个命名空间里，超时仍用它自己的。 */
    @Test
    void transitSessionsUseTheSameNamespaceWithTheirOwnTimeouts() {
        IdentityProperties.OpenBao openBao = openBao();
        openBao.setNamespace("github-test");

        OpenBaoSettings transit = OpenBaoSettings.forTransit(openBao, "github-test");

        assertThat(transit.namespace()).isEqualTo("github-test");
        assertThat(OpenBaoSettings.from(openBao, "github-test").namespace()).isEqualTo("github-test");
        assertThat(transit.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(transit.readTimeout()).isEqualTo(Duration.ofSeconds(2));
    }

    private static IdentityProperties.OpenBao openBao() {
        IdentityProperties.OpenBao openBao = new IdentityProperties.OpenBao();
        openBao.setUri(URI.create("https://openbao.internal:8200"));
        return openBao;
    }
}
