package com.kellen.config.dubbo.tls.patch;

import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 读不到接口名时返回空，由建流工厂按“没有期望”拒绝（失败即关闭）；能读到的情形见 {@code FilterlessInvokerTlsIntegrationTest}。
 */
class TripleRequestedServicePatchTest {

    @Test
    void noCallGivesNoService() {
        assertThat(TripleRequestedServicePatch.of(null)).isEmpty();
    }

    @Test
    void callWhoseRequestMetadataIsNotSetGivesNoService() {
        assertThat(TripleRequestedServicePatch.of(mock(TripleClientCall.class))).isEmpty();
    }
}
