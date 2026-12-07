package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.BindException;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 测试支架本身（只在 tlsTest 里跑）：取空闲端口与 Dubbo 绑定之间有空档，端口可能已被别的连接或服务占去（Address already in use）。
 * 这时导出换一个端口重来，用例不因此偶发失败；只有端口被占用才重来，次数有上限，别的导出失败照抛。
 */
@Tag("tls")
class TlsDubboHarnessTest {

    @Test
    void exportMovesToAnotherPortWhenThePickedOneIsTaken() throws Exception {
        // Dubbo 把回环地址当作任意地址、在通配地址上绑定，占端口也要占通配地址
        try (ServerSocket taken = new ServerSocket(0);
             TlsDubboHarness harness = new TlsDubboHarness(RpcSecurityMode.STRICT, TlsDubboHarness.rules("user", "ai"))) {
            Deque<Integer> picks = new ArrayDeque<>(List.of(taken.getLocalPort()));
            harness.ports = () -> picks.isEmpty() ? TlsDubboHarness.freePort() : picks.pop();

            ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")),
                    new IdentityRecordingProvider());

            assertThat(picks).isEmpty();
            assertThat(service.getExportedUrls().get(0).getPort()).isNotEqualTo(taken.getLocalPort());
            assertThat(harness.refer(harness.withIdentity("ai", harness.identity("ai")), service).read("k")).isEqualTo("read:k");
        }
    }

    @Test
    void exportGivesUpAfterTheAttemptLimit() throws Exception {
        try (ServerSocket taken = new ServerSocket(0);
             TlsDubboHarness harness = new TlsDubboHarness(RpcSecurityMode.STRICT, TlsDubboHarness.rules("user", "ai"))) {
            AtomicInteger picks = new AtomicInteger();
            harness.ports = () -> {
                picks.incrementAndGet();
                return taken.getLocalPort();
            };
            ApplicationModel user = harness.withIdentity("user", harness.identity("user"));

            assertThatThrownBy(() -> harness.export(user, new IdentityRecordingProvider()))
                    .hasRootCauseInstanceOf(BindException.class);
            assertThat(picks).hasValue(TlsDubboHarness.EXPORT_ATTEMPTS);
        }
    }

    @Test
    void otherExportFailuresAreNotRetried() {
        try (TlsDubboHarness harness = new TlsDubboHarness(RpcSecurityMode.STRICT, TlsDubboHarness.rules("user", "ai"))) {
            AtomicInteger picks = new AtomicInteger();
            harness.ports = () -> {
                picks.incrementAndGet();
                return TlsDubboHarness.freePort();
            };
            ApplicationModel user = harness.withIdentity("user", harness.identity("user"));

            // 守卫拒绝导出（去掉了全部默认过滤器）：不是端口问题，第一次就照抛
            assertThatThrownBy(() -> harness.export(user, RetryProbeService.class, new IdentityRecordingProvider(), null, "-default"))
                    .hasStackTraceContaining("kellenServiceIdentity");
            assertThat(picks).hasValue(1);
        }
    }
}
