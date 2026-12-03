package com.kellen.config.dubbo.tls;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.TestPki;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 身份桥按应用模型查找：每次 RPC 都要查（消费方过滤器、建流工厂、提供方过滤器），查找不加锁；单独安装随应用模型销毁而移除，
 * 不靠弱引用等垃圾回收。
 */
class DubboIdentityBridgeTest {

    private final TestPki pki = TestPki.create("github-dev");

    private final FrameworkModel framework = new FrameworkModel();

    @AfterEach
    void tearDown() {
        DubboIdentityBridge.clear();
        framework.destroy();
    }

    @Test
    void anInstallationForAModelIsRemovedWhenTheModelIsDestroyed() {
        ApplicationModel application = framework.newApplication();
        DubboIdentityBridge.Installed installed = installed();
        DubboIdentityBridge.install(application, installed);
        assertThat(DubboIdentityBridge.forModel(application)).containsSame(installed);

        application.destroy();

        assertThat(DubboIdentityBridge.forModel(application)).isEmpty();
    }

    @Test
    void aModelWithoutItsOwnInstallationFallsBackToTheDefault() {
        DubboIdentityBridge.Installed fallback = installed();
        DubboIdentityBridge.installDefault(fallback);

        assertThat(DubboIdentityBridge.forModel(framework.newApplication())).containsSame(fallback);
        assertThat(DubboIdentityBridge.forModel(null)).containsSame(fallback);
    }

    private DubboIdentityBridge.Installed installed() {
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain("github-dev");
        properties.setServices(TlsDubboHarness.rules("user", "ai"));
        return new DubboIdentityBridge.Installed(new FakeIdentitySource(pki, "ai"), new RpcAccessPolicy(() -> properties),
                RpcSecurityMode.STRICT);
    }
}
