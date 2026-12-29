package com.kellen.test.containers;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * broker 的监听端口怎么挑：不能是 Docker 会随机分给别的容器的号（2026-12-29 CI 上撞过一次，broker 起不来，
 * 报 port is already allocated），也不能已经有人占用。这里只建容器对象、不启动，不需要 Docker。
 */
class SharedRocketMqTest {

    @Test
    void theBrokerPortIsNeverOneThatDockerOrTheSystemAssignsByItself() throws Exception {
        assertThat(SharedRocketMq.HIGHEST_LISTEN_PORT).as("挑号范围的上限要低于系统自动分配的起点")
                .isLessThan(firstAutomaticallyAssignedPort());
        assertThat(hostPortOfANewBroker())
                .isBetween(SharedRocketMq.LOWEST_LISTEN_PORT, SharedRocketMq.HIGHEST_LISTEN_PORT);
    }

    /** 别的进程在监听的端口要跳过，不论它绑的是通配地址还是只绑回环地址。 */
    @Test
    void aPortThatSomeoneListensOnIsSkipped() throws Exception {
        for (String address : new String[] {"0.0.0.0", "127.0.0.1"}) {
            try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName(address))) {
                Deque<Integer> candidates = new ArrayDeque<>(List.of(taken.getLocalPort()));

                int port = SharedRocketMq.freeListenPort(
                        () -> candidates.isEmpty() ? SharedRocketMq.listenPortCandidate() : candidates.pop());

                assertThat(candidates).as(address).isEmpty();
                assertThat(port).as(address).isNotEqualTo(taken.getLocalPort());
            }
        }
    }

    @Test
    void givesUpWhenEveryCandidateIsTaken() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            AtomicInteger picks = new AtomicInteger();

            assertThatThrownBy(() -> SharedRocketMq.freeListenPort(() -> {
                picks.incrementAndGet();
                return taken.getLocalPort();
            })).isInstanceOf(IllegalStateException.class).hasMessageContaining("占用");
            assertThat(picks).hasValue(SharedRocketMq.PORT_ATTEMPTS);
        }
    }

    /** broker 随后就要用这个端口：核对用的套接字不能还占着它。 */
    @Test
    void thePickedPortCanBeBoundRightAway() throws Exception {
        int port = SharedRocketMq.freeListenPort(SharedRocketMq::listenPortCandidate);

        try (ServerSocket brokerLike = new ServerSocket(port)) {
            assertThat(brokerLike.getLocalPort()).isEqualTo(port);
        }
    }

    private static int hostPortOfANewBroker() {
        try (Network network = Network.newNetwork();
                GenericContainer<?> broker = SharedRocketMq.broker(network, "access-key", "secret-key")) {
            assertThat(broker.getPortBindings()).hasSize(1);
            return Integer.parseInt(broker.getPortBindings().get(0).split(":")[0]);
        }
    }

    /** Linux 上读内核参数，Docker 用的是同一个；别的系统上 Docker 跑在 Linux 虚拟机里，按内核的缺省值算。 */
    private static int firstAutomaticallyAssignedPort() throws IOException {
        Path range = Path.of("/proc/sys/net/ipv4/ip_local_port_range");
        if (!Files.isReadable(range)) {
            return 32_768;
        }
        // 内核参数只能一次读完：Files.readString 看到文件大小是 0，先只读一个字节，再读就到头了，32768 只剩 3。
        try (BufferedReader reader = Files.newBufferedReader(range)) {
            return Integer.parseInt(reader.readLine().split("\\s+")[0]);
        }
    }
}
