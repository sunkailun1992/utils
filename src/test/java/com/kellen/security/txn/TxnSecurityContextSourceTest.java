package com.kellen.security.txn;

import com.kellen.security.SecurityUser;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.oauth2.StubUserContextRpcService;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 凭事务令牌取业务上下文（计划任务 6）：不是 off 时经缓存取 user 签的业务上下文，未命中才申请令牌、在绑定了会话的线程上调
 * {@code UserContextRpcService.current()}；令牌服务明确拒绝时按原因码给出状态、不退回；技术故障 permissive 退回 resolve 并记
 * {@code would_reject}（原因 {@code context_unavailable}），strict 按暂不可用（503）抛出、不记判定；off 照旧走 resolve。
 */
@ExtendWith(OutputCaptureExtension.class)
class TxnSecurityContextSourceTest {

    private static final String METRIC = "fleet.user.context.decisions";

    private static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    /** 外部请求的访问令牌（申请事务令牌时换出去的主体令牌）。 */
    private static final String ACCESS_TOKEN = "access-token-of-u1";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final MutableClock clock = new MutableClock(NOW);

    private final TestTxnTokens tokens = new TestTxnTokens(clock);

    private final SignedContextCodec codec = new SignedContextCodec(tokens.jwkSource(), TestTxnTokens.TRUST_DOMAIN, clock);

    private final StubUserContextRpcService userContext = new StubUserContextRpcService();

    private final RecordingSource resolve = new RecordingSource();

    /** 令牌服务客户端之后的申请都抛它；为空时签一张。 */
    private volatile RuntimeException acquisitionFailure;

    @BeforeEach
    void start() {
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record("rpc", SecurityMode.STRICT);
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void stop() {
        Metrics.globalRegistry.remove(registry);
        SecurityStartupModes.resetForTests();
        RpcContext.removeServiceContext();
    }

    @Test
    void cacheHitAcquiresNoToken() {
        userContext.answer(signed(user("u1", "t1")));
        TxnSecurityContextSource source = source("strict");
        source.load("u1", "t1", session());

        TxnTokenSession second = session();
        SecurityContextResult result = source.load("u1", "t1", second);

        assertThat(result.getUser().getUserId()).isEqualTo("u1");
        assertThat(second.acquired()).isFalse();
        assertThat(userContext.boundSessions()).hasSize(1);
    }

    @Test
    void cacheMissCallsCurrentWithTheSessionBound() {
        userContext.answer(signed(user("u1", "t1")));
        TxnTokenSession session = session();

        SecurityContextResult result = source("strict").load("u1", "t1", session);

        assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(result.getUser().getUserId()).isEqualTo("u1");
        assertThat(userContext.boundSessions()).containsExactly(Optional.of(session));
        assertThat(session.acquired()).isTrue();
        assertThat(TxnTokenBinding.current()).as("调用结束后恢复原来的绑定").isEmpty();
    }

    @Test
    void denialsMapToContextStatusesWithoutFallback() {
        Map<String, SecurityContextResult.Status> statuses = Map.of(
                "user_not_found", SecurityContextResult.Status.USER_NOT_FOUND,
                "user_disabled", SecurityContextResult.Status.DISABLED,
                "tenant_denied", SecurityContextResult.Status.TENANT_DENIED,
                "subject_mismatch", SecurityContextResult.Status.SUBJECT_MISMATCH);
        for (String mode : List.of("permissive", "strict")) {
            TxnSecurityContextSource source = source(mode);
            statuses.forEach((reason, status) -> {
                acquisitionFailure = new TxnTokenDeniedException("invalid_request", reason);
                assertThat(source.load("u1", "t1", session()).getStatus()).as(mode + " " + reason).isEqualTo(status);
            });
        }

        assertThat(resolve.calls()).isEmpty();
        assertThat(userContext.boundSessions()).isEmpty();
        assertThat(total()).isZero();
    }

    /**
     * 退回时记一次 would_reject 与一行 WARN：WARN 写起因的类名，不写令牌。
     */
    @Test
    void permissiveFallsBackToResolveOnTechnicalFailure(CapturedOutput output) {
        acquisitionFailure = new TxnTokenUnavailableException("令牌服务暂不可用");

        SecurityContextResult result = source("permissive").load("u1", "t1", session());

        assertThat(result.getUser().getUsername()).isEqualTo("resolved");
        assertThat(resolve.calls()).containsExactly("u1|t1");
        assertThat(count("http", "resource-server", "-", "would_reject", "context_unavailable")).isEqualTo(1.0);
        assertThat(output.getAll()).contains("原因 context_unavailable（TxnTokenUnavailableException）").doesNotContain(ACCESS_TOKEN);
    }

    /**
     * 缓存按请求的灰度分路：稳定一路的副本不给灰度请求用，灰度请求自己申请令牌去取。
     */
    @Test
    void canaryRequestsAreCachedApartFromStable() {
        userContext.answer(signed(user("u1", "t1")));
        TxnSecurityContextSource source = source("strict");
        source.load("u1", "t1", session());

        TxnTokenSession canarySession = session();
        CanaryContext.Snapshot canary = new CanaryContext.Snapshot(new CanaryGrant("probe", "gray", NOW.plusSeconds(30)), "synthetic-grant");
        CanaryContext.callWith(canary, () -> source.load("u1", "t1", canarySession));

        assertThat(canarySession.acquired()).isTrue();
        assertThat(userContext.boundSessions()).hasSize(2);
    }

    @Test
    void strictTechnicalFailureIsUnavailable() {
        acquisitionFailure = new TxnTokenUnavailableException("令牌服务暂不可用");

        assertThatThrownBy(() -> source("strict").load("u1", "t1", session()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class)
                .hasCauseInstanceOf(TxnTokenUnavailableException.class)
                .hasMessageNotContaining(ACCESS_TOKEN);
        assertThat(resolve.calls()).isEmpty();
        assertThat(total()).as("strict 由调用方记 rejected").isZero();
    }

    @Test
    void offUsesResolveAndNeverAcquires() {
        TxnTokenSession session = session();

        SecurityContextResult result = source("off").load("u1", "t1", session);

        assertThat(result.getUser().getUsername()).isEqualTo("resolved");
        assertThat(resolve.calls()).containsExactly("u1|t1");
        assertThat(session.acquired()).isFalse();
        assertThat(userContext.boundSessions()).isEmpty();
    }

    @Test
    void permissiveInsideAProviderCallRecordsTheRpcLink() {
        acquisitionFailure = new TxnTokenUnavailableException("令牌服务暂不可用");
        TxnSecurityContextSource source = source("permissive");
        RpcContext.getServiceContext().setUrl(URL.valueOf("tri://localhost:50051/com.kellen.rpc.ai.AiRpcService"));

        try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(SpiffeId.forService("github-dev", "gateway"))) {
            source.load("u1", "t1", session());
        }

        assertThat(count("rpc", "provider", "com.kellen.rpc.ai.AiRpcService", "would_reject", "context_unavailable")).isEqualTo(1.0);
    }

    /**
     * 拒绝的原因码对不上业务上下文的状态（这里是客户端不许申请），说明两边配置不一致，按技术故障处理。
     */
    @Test
    void aDenialWithoutAContextStatusIsATechnicalFailure() {
        acquisitionFailure = new TxnTokenDeniedException("invalid_client", "client_not_allowed");

        assertTechnicalFailure(userContext);
    }

    @Test
    void anRpcFailureIsATechnicalFailure() {
        userContext.failWith(new RpcException(RpcException.TIMEOUT_EXCEPTION, "调 user 超时"));

        assertTechnicalFailure(userContext);
    }

    /**
     * user 返回了别的用户的签名业务上下文：验不过，按技术故障处理。
     */
    @Test
    void aContextThatFailsVerificationIsATechnicalFailure() {
        userContext.answer(signed(user("u2", "t1")));

        assertTechnicalFailure(userContext);
    }

    @Test
    void withoutAUserContextServiceItIsATechnicalFailure() {
        TxnTokenSession session = session();

        assertThat(source("permissive", null).load("u1", "t1", session).getUser().getUsername()).isEqualTo("resolved");
        assertThat(session.acquired()).as("没有提供方就不申请").isFalse();
        assertThatThrownBy(() -> source("strict", null).load("u1", "t1", session()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
    }

    /** permissive 退回 resolve 并记一次 would_reject；strict 抛暂不可用。 */
    private void assertTechnicalFailure(UserContextRpcService service) {
        assertThat(source("permissive", service).load("u1", "t1", session()).getUser().getUsername()).isEqualTo("resolved");
        assertThat(count("http", "resource-server", "-", "would_reject", "context_unavailable")).isEqualTo(1.0);
        assertThatThrownBy(() -> source("strict", service).load("u1", "t1", session()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(resolve.calls()).containsExactly("u1|t1");
    }

    private TxnSecurityContextSource source(String mode) {
        return source(mode, userContext);
    }

    /** 本地缓存配得很长：结果只由输入决定，不因测试跑得慢而过期（签名的可用期按可拨动的时钟算）。 */
    private TxnSecurityContextSource source(String mode, UserContextRpcService service) {
        return new TxnSecurityContextSource(modes(mode), new SecurityUserCache(null, Duration.ofDays(1), codec), provider(service),
                resolve);
    }

    private TxnTokenSession session() {
        return TxnTokenSession.acquiring(new TxnTokenRequest(ACCESS_TOKEN, "t1", null, "https", null), request -> {
            RuntimeException failure = acquisitionFailure;
            if (failure != null) {
                throw failure;
            }
            return tokens.mint(claims -> {
            });
        });
    }

    private SignedSecurityContext signed(SecurityUser user) {
        return SignedSecurityContext.ok(codec.encode(user, clock.instant(), Duration.ofMinutes(5), "fleet-txn-token.v1", tokens.signer()));
    }

    private static SecurityUser user(String userId, String tenantId) {
        return SecurityUser.builder().userId(userId).username("name-" + userId).tenantId(tenantId).authorities(List.of("a:b"))
                .enabled(true).tenantIds(List.of(tenantId)).idpSubject("kc-" + userId).build();
    }

    private static UserContextModes modes(String mode) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("modes", Map.of("fleet.security.user-context.mode", mode,
                "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
        return new UserContextModes(environment);
    }

    private static ObjectProvider<UserContextRpcService> provider(UserContextRpcService service) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        if (service != null) {
            factory.registerSingleton("userContextRpcService", service);
        }
        return factory.getBeanProvider(UserContextRpcService.class);
    }

    /**
     * 全局注册表是组合注册表：加入本测试的注册表时会把前面测试登记过的计数器（计数为 0）带进来，所以按计数之和断言。
     */
    private double total() {
        return registry.find(METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double count(String link, String side, String service, String result, String reason) {
        Counter counter = registry.find(METRIC).tag("link", link).tag("side", side).tag("service", service).tag("result", result)
                .tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    /**
     * 记下调用的 resolve 替身：返回用户名为 {@code resolved} 的业务上下文。
     */
    private static final class RecordingSource implements SecurityContextSource {

        private final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public SecurityContextResult load(String userId, String requestedTenantId, TxnTokenSession session) {
            calls.add(userId + "|" + requestedTenantId);
            return SecurityContextResult.ok(SecurityUser.builder().userId(userId).username("resolved").tenantId(requestedTenantId)
                    .enabled(true).tenantIds(List.of()).build());
        }

        List<String> calls() {
            return List.copyOf(calls);
        }
    }
}
