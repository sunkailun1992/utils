package com.kellen.config.dubbo.tls;

import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 建流工厂没装身份桥时：JVM 启动模式是 off 就交给内置工厂；不是 off 就拒绝，不建流。
 */
class ServerIdentityClientStreamFactoryTest {

    private final ServerIdentityClientStreamFactory factory = new ServerIdentityClientStreamFactory();

    private FrameworkModel framework;

    private AbstractConnectionClient client;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        client = mock(AbstractConnectionClient.class);
        when(client.getUrl()).thenReturn(URL.valueOf("tri://127.0.0.1:50051/com.kellen.rpc.user.UserRpcService")
                .setScopeModel(application));
    }

    @AfterEach
    void tearDown() {
        FleetRpcSecurityEnvironmentPostProcessor.resetJvmStartupModeForTests();
        DubboIdentityBridge.clear();
        framework.destroy();
    }

    @Test
    void notInstalledInAJvmStartedOffLeavesTheStreamToTheBuiltInFactory() {
        assertThat(factory.createClientStream(client, framework, Runnable::run, null, null)).isNull();
    }

    @Test
    void notInstalledInAJvmStartedOnIsRejected() {
        FleetRpcSecurityEnvironmentPostProcessor.recordJvmStartupModeForTests(RpcSecurityMode.PERMISSIVE);

        assertThatThrownBy(() -> factory.createClientStream(client, framework, Runnable::run, null, null))
                .isInstanceOfSatisfying(RpcException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));
    }
}
