package com.kellen.config.dubbo;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 测试支架本身：Dubbo 把提供方绑在通配地址上，消费方连的是回环或本机地址。端口只在其中一种地址上探测，另一种地址上有人占着时探不出来：
 * 只探回环，绑定报 Address already in use（2026-12-25 一次全量里撞过）；只探通配，消费方连进了别的进程（2026-12-15 实测）。
 */
class DubboTestPortsTest {

    @Test
    void aPortHeldOnTheWildcardAddressIsNotHandedOut() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            Deque<Integer> candidates = new ArrayDeque<>(List.of(taken.getLocalPort()));

            int port = DubboTestPorts.free(thenRealOnes(candidates));

            assertThat(candidates).isEmpty();
            assertThat(port).isNotEqualTo(taken.getLocalPort());
        }
    }

    @Test
    void aPortHeldOnTheLoopbackAddressIsNotHandedOut() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Deque<Integer> candidates = new ArrayDeque<>(List.of(taken.getLocalPort()));

            int port = DubboTestPorts.free(thenRealOnes(candidates));

            assertThat(candidates).isEmpty();
            assertThat(port).isNotEqualTo(taken.getLocalPort());
        }
    }

    @Test
    void givesUpAfterTheAttemptLimit() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            AtomicInteger picks = new AtomicInteger();

            assertThatThrownBy(() -> DubboTestPorts.free(() -> {
                picks.incrementAndGet();
                return taken.getLocalPort();
            })).isInstanceOf(IllegalStateException.class).hasMessageContaining(String.valueOf(DubboTestPorts.ATTEMPTS));
            assertThat(picks).hasValue(DubboTestPorts.ATTEMPTS);
        }
    }

    /** Dubbo 随后就在通配地址上绑这个端口：核对用的套接字不能还占着它。 */
    @Test
    void theHandedOutPortCanBeBoundOnTheWildcardAddressRightAway() throws Exception {
        int port = DubboTestPorts.free();

        try (ServerSocket dubboLike = new ServerSocket(port)) {
            assertThat(dubboLike.getLocalPort()).isEqualTo(port);
        }
    }

    private static IntSupplier thenRealOnes(Deque<Integer> first) {
        return () -> first.isEmpty() ? DubboTestPorts.loopbackCandidate() : first.pop();
    }
}
