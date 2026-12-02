package com.kellen.config.dubbo.tls.patch;

import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 补丁 4 的守护测试（只在 tlsTest 里跑）：Dubbo 仍把这次调用的接口名放在 {@code TripleClientCall} 的私有字段
 * {@code requestMetadata}（{@link RequestMetadata#service}）里，补丁读的就是它。Dubbo 改了这处结构，这条会失败——补丁会读不到、
 * 元数据调用被按“没有期望”拒绝，须先核对新版本的做法；Dubbo 取元数据的引用改为带过滤器链后，按补丁的删除条件删掉它。
 */
@Tag("tls")
class TripleRequestedServicePatchGuardTest {

    @Test
    void tripleClientCallStillCarriesTheRequestedServiceWhereThePatchReadsIt() throws Exception {
        assertThat(TripleRequestedServicePatch.supported()).isTrue();
        assertThat(TripleClientCall.class.getDeclaredField("requestMetadata").getType()).isEqualTo(RequestMetadata.class);
        assertThat(RequestMetadata.class.getField("service").getType()).isEqualTo(String.class);
    }
}
