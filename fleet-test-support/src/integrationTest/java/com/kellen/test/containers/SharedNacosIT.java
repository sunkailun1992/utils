package com.kellen.test.containers;

import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingFactory;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.kellen.test.containers.SharedNacos.NacosConnection;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

/**
 * 共用 Nacos 的探针：开着鉴权时，带账号口令与 gRPC 端口偏移的客户端能注册并查到实例；
 * 错的口令被拒；容器日志里没有凭据。
 */
@Testcontainers(disabledWithoutDocker = true)
class SharedNacosIT {

    /** 客户端按 HTTP 端口加偏移找 gRPC 端口；容器端口是随机映射的，偏移要显式给。 */
    private static final String GRPC_PORT_OFFSET = "nacos.server.grpc.port.offset";
    private static final String INSTANCE_IP = "127.0.0.1";
    private static final int INSTANCE_PORT = 18080;

    @Test
    void instanceRegisteredWithAuthIsDiscoverable() throws Exception {
        NacosConnection nacos = SharedNacos.shared();
        String service = TestSecrets.name("it-");
        NamingService naming = NamingFactory.createNamingService(clientProperties(nacos, nacos.password()));
        try {
            naming.registerInstance(service, INSTANCE_IP, INSTANCE_PORT);

            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                    assertThat(naming.getAllInstances(service, false))
                            .extracting(Instance::getIp, Instance::getPort)
                            .containsExactly(tuple(INSTANCE_IP, INSTANCE_PORT)));
        } finally {
            naming.shutDown();
        }
    }

    @Test
    void wrongPasswordIsRejected() {
        NacosConnection nacos = SharedNacos.shared();

        Throwable thrown = catchThrowable(() -> registerOnce(nacos, TestSecrets.password()));

        assertThat(thrown).isInstanceOf(NacosException.class);
        assertThat(((NacosException) thrown).getErrCode()).as("服务端的鉴权失败码").isEqualTo(NacosException.NO_RIGHT);
    }

    @Test
    void containerLogsCarryNoSecret() throws Exception {
        NacosConnection nacos = SharedNacos.shared();
        // 先走一遍对的与错的口令，让登录相关的日志都出现过，再核对。
        registerOnce(nacos, nacos.password());
        catchThrowable(() -> registerOnce(nacos, TestSecrets.password()));

        TestSecrets.assertAbsent(SharedNacos.logs());
    }

    private static void registerOnce(NacosConnection nacos, String password) throws NacosException {
        NamingService naming = NamingFactory.createNamingService(clientProperties(nacos, password));
        try {
            naming.registerInstance(TestSecrets.name("it-"), INSTANCE_IP, INSTANCE_PORT);
        } finally {
            naming.shutDown();
        }
    }

    private static Properties clientProperties(NacosConnection nacos, String password) {
        Properties properties = new Properties();
        properties.setProperty(PropertyKeyConst.SERVER_ADDR, nacos.serverAddr());
        properties.setProperty(PropertyKeyConst.USERNAME, nacos.username());
        properties.setProperty(PropertyKeyConst.PASSWORD, password);
        properties.setProperty(GRPC_PORT_OFFSET, Integer.toString(nacos.grpcPortOffset()));
        return properties;
    }
}
