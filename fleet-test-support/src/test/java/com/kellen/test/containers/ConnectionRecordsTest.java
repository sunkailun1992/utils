package com.kellen.test.containers;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 连接信息会进断言失败消息和日志：toString 只带地址与账号名，口令和密钥一律隐去。 */
class ConnectionRecordsTest {

    @Test
    void toStringNeverShowsSecrets() {
        String secret = TestSecrets.password();

        assertThat(new SharedRocketMq.RocketMqConnection("127.0.0.1:9876", "it-user", secret))
                .hasToString("RocketMqConnection[nameServer=127.0.0.1:9876, accessKey=it-user, secretKey=<hidden>]");
        assertThat(new SharedNacos.NacosConnection("127.0.0.1:8848", 1000, "nacos", secret))
                .hasToString("NacosConnection[serverAddr=127.0.0.1:8848, grpcPortOffset=1000, username=nacos,"
                        + " password=<hidden>]");
        assertThat(new SharedRustFs.RustFsConnection("http://127.0.0.1:9000", "ak-user", secret, "us-east-1"))
                .hasToString("RustFsConnection[endpoint=http://127.0.0.1:9000, accessKey=ak-user,"
                        + " secretKey=<hidden>, region=us-east-1]");
        assertThat(new SharedPostgres.PostgresConnection("jdbc:postgresql://127.0.0.1:5432/fleet_pg_test_container",
                "fleet_test", secret))
                .hasToString("PostgresConnection[jdbcUrl=jdbc:postgresql://127.0.0.1:5432/fleet_pg_test_container,"
                        + " username=fleet_test, password=<hidden>]");
        assertThat(new SharedRedis("127.0.0.1", 6379, 8666, secret, null))
                .hasToString("SharedRedis[host=127.0.0.1, port=6379, proxiedPort=8666, password=<hidden>]");
    }
}
