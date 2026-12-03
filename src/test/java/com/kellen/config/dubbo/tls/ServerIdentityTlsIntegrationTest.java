package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.rpc.ServerExpectation;
import com.kellen.security.rpc.ServerExpectation.AnyInTrustDomain;
import com.kellen.security.rpc.ServerExpectation.Exact;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.kellen.config.dubbo.tls.TlsDubboHarness.rule;
import static com.kellen.config.dubbo.tls.TlsDubboHarness.rules;
import static com.kellen.security.rpc.RpcSecurityMode.PERMISSIVE;
import static com.kellen.security.rpc.RpcSecurityMode.STRICT;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Triple 加 TLS（只在 tlsTest 里跑）：消费方建流前核对服务端证书的身份等于策略表里的提供方，不符就不发请求（两种模式
 * 都拒绝）；策略表里没有的接口，严格模式不发起调用，宽松模式记“本该拒绝”、接受信任域内任意已认证身份；消费方装了身份就只走
 * TLS，不退回明文。
 */
@Tag("tls")
class ServerIdentityTlsIntegrationTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private TlsDubboHarness harness;

    @BeforeEach
    void setUp() {
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void tearDown() {
        ExpectationRecordingStreamFactory.stop();
        if (harness != null) {
            harness.close();
        }
        Metrics.globalRegistry.remove(registry);
    }

    @ParameterizedTest
    @EnumSource(value = RpcSecurityMode.class, names = {"STRICT", "PERMISSIVE"})
    void serverWithTheWrongIdentityReceivesNoRequest(RpcSecurityMode mode) {
        harness = new TlsDubboHarness(mode, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> impostor = harness.export(harness.withIdentity("rag", harness.identity("rag")), provider);

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("ai", harness.identity("ai")), impostor).read("k"))
                .isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("consumer", "rejected", "server_mismatch")).isEqualTo(1.0);
        assertThat(count("dubbo.consumer.retries")).isZero();
    }

    @Test
    void expectationReachesTheStreamFactoryForSyncAsyncAndServerStreamCalls() throws Exception {
        Map<String, RpcSecurityProperties.ServiceRule> policy = rules("user", "ai");
        policy.put(StreamingProbeService.class.getName(), rule("user", "ai"));
        harness = new TlsDubboHarness(STRICT, policy);
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        ServiceConfig<RetryProbeService> probeService = harness.export(user, new IdentityRecordingProvider());
        ServiceConfig<StreamingProbeService> streamingService =
                harness.export(user, StreamingProbeService.class, new EchoStreamingProvider(), null);
        ApplicationModel ai = harness.withIdentity("ai", harness.identity("ai"));
        RetryProbeService probe = harness.refer(ai, probeService);
        StreamingProbeService streaming =
                harness.reference(ai, StreamingProbeService.class, TlsDubboHarness.address(streamingService)).get();
        CollectingObserver responses = new CollectingObserver();
        ExpectationRecordingStreamFactory.start();

        assertThat(probe.read("sync")).isEqualTo("read:sync");
        assertThat(probe.readAsync("async").get(3, SECONDS)).isEqualTo("read:async");
        streaming.watch("stream", responses);
        assertThat(responses.completed.get(3, SECONDS)).containsExactly("watch:stream");

        assertThat(ExpectationRecordingStreamFactory.stop())
                .containsExactly(Optional.of(exact("user")), Optional.of(exact("user")), Optional.of(exact("user")));
    }

    /**
     * 双向流（客户端流在调用端与它走同一段代码）：建流时同样取到期望，核对过服务端身份才建流；提供方在流开始时核对调用方身份并放行。
     */
    @Test
    void bidirectionalStreamIsCheckedOnBothSidesBeforeAnyMessage() throws Exception {
        Map<String, RpcSecurityProperties.ServiceRule> policy = rules("user", "ai");
        policy.put(StreamingProbeService.class.getName(), rule("user", "ai"));
        harness = new TlsDubboHarness(STRICT, policy);
        ApplicationModel user = harness.withIdentity("user", harness.identity("user"));
        ServiceConfig<StreamingProbeService> streamingService =
                harness.export(user, StreamingProbeService.class, new EchoStreamingProvider(), null);
        StreamingProbeService streaming = harness.reference(harness.withIdentity("ai", harness.identity("ai")),
                StreamingProbeService.class, TlsDubboHarness.address(streamingService)).get();
        CollectingObserver responses = new CollectingObserver();
        ExpectationRecordingStreamFactory.start();

        StreamObserver<String> requests = streaming.chat(responses);
        requests.onNext("a");
        requests.onNext("b");
        requests.onCompleted();

        assertThat(responses.completed.get(3, SECONDS)).containsExactly("chat:a", "chat:b");
        assertThat(ExpectationRecordingStreamFactory.stop()).containsExactly(Optional.of(exact("user")));
        assertThat(decisions("consumer", StreamingProbeService.class.getName(), "allowed", "allowed")).isEqualTo(1.0);
        assertThat(decisions("provider", StreamingProbeService.class.getName(), "allowed", "allowed")).isEqualTo(1.0);
    }

    /**
     * Triple 在建引用时就连上提供方（TripleProtocol#refer），所以这里核对的是“不建流、不发请求”：建流工厂一次都没被调用，
     * 提供方没收到请求，拒绝在消费方计了一次。
     */
    @Test
    void unlistedInterfaceIsRejectedBeforeAnyStreamInStrict() {
        harness = new TlsDubboHarness(STRICT, Map.of());
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService probe = harness.refer(harness.withIdentity("ai", harness.identity("ai")), service);
        ExpectationRecordingStreamFactory.start();

        assertThatThrownBy(() -> probe.read("k")).isInstanceOfSatisfying(RpcException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));

        assertThat(ExpectationRecordingStreamFactory.stop()).as("没有建流").isEmpty();
        assertThat(provider.invocations.get()).isZero();
        assertThat(decisions("consumer", "rejected", "interface_not_in_policy")).isEqualTo(1.0);
        assertThat(decisions("provider", "rejected", "interface_not_in_policy")).as("请求没到提供方").isZero();
    }

    @Test
    void unlistedInterfaceCallsAnyAuthenticatedServerInPermissive() {
        harness = new TlsDubboHarness(PERMISSIVE, Map.of());
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        RetryProbeService probe = harness.refer(harness.withIdentity("ai", harness.identity("ai")), service);
        ExpectationRecordingStreamFactory.start();

        assertThat(probe.read("k")).isEqualTo("read:k");

        assertThat(ExpectationRecordingStreamFactory.stop()).containsExactly(Optional.of(new AnyInTrustDomain("github-dev")));
        assertThat(decisions("consumer", "would_reject", "interface_not_in_policy")).isEqualTo(1.0);
        assertThat(decisions("consumer", "allowed", "allowed")).isEqualTo(1.0);
    }

    @Test
    void plaintextProviderFailsForAPermissiveConsumer() {
        harness = new TlsDubboHarness(PERMISSIVE, rules("user", "ai"));
        IdentityRecordingProvider provider = new IdentityRecordingProvider();
        ServiceConfig<RetryProbeService> service = harness.export(harness.plaintext("user"), provider);

        assertThatThrownBy(() -> harness.refer(harness.withIdentity("ai", harness.identity("ai")), service).read("k"))
                .isInstanceOf(RpcException.class);

        assertThat(provider.invocations.get()).isZero();
        // 明文的 Dubbo 端口认不出 TLS 就关连接、不回任何字节：这是连接未就绪，不是 TLS 层报错，不记身份判定
        assertThat(decisions("consumer", "rejected", "handshake_failed")).isZero();
    }

    private double decisions(String side, String result, String reason) {
        Counter counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", side, "service", TlsDubboHarness.SERVICE, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double decisions(String side, String service, String result, String reason) {
        Counter counter = registry.find("fleet.rpc.identity.decisions")
                .tags("side", side, "service", service, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double count(String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private static ServerExpectation exact(String service) {
        return new Exact(SpiffeId.forService("github-dev", service));
    }

    /** 流式调用的提供方：服务端流回一条再结束；双向流每收一条回一条，对方结束时结束。 */
    private static final class EchoStreamingProvider implements StreamingProbeService {

        @Override
        public void watch(String key, StreamObserver<String> responses) {
            responses.onNext("watch:" + key);
            responses.onCompleted();
        }

        @Override
        public StreamObserver<String> chat(StreamObserver<String> responses) {
            return new StreamObserver<>() {
                @Override
                public void onNext(String data) {
                    responses.onNext("chat:" + data);
                }

                @Override
                public void onError(Throwable throwable) {
                    responses.onError(throwable);
                }

                @Override
                public void onCompleted() {
                    responses.onCompleted();
                }
            };
        }
    }

    /** 收集服务端流的响应，结束时完成。 */
    private static final class CollectingObserver implements StreamObserver<String> {

        private final List<String> received = new CopyOnWriteArrayList<>();

        private final CompletableFuture<List<String>> completed = new CompletableFuture<>();

        @Override
        public void onNext(String data) {
            received.add(data);
        }

        @Override
        public void onError(Throwable throwable) {
            completed.completeExceptionally(throwable);
        }

        @Override
        public void onCompleted() {
            completed.complete(List.copyOf(received));
        }
    }
}
