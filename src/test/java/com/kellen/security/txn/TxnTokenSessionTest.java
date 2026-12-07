package com.kellen.security.txn;

import com.kellen.security.identity.SpiffeId;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * 请求级的事务令牌会话（设计第三期“调用方：每个外部请求一张”；计划取舍 9）：没用到就不申请；一个请求至多申请一次，并发的首次使用也只
 * 申请一次；申请失败也记住，本请求内不再重试；申请按会话创建时记下的灰度快照选 user；打印只带 {@code txn}。
 */
class TxnTokenSessionTest {

    private static final String CANARY_KEY = randomKey();

    private final TestTxnTokens tokens = new TestTxnTokens();

    private final CountingClient client = new CountingClient();

    @AfterEach
    void tearDown() {
        CanaryContext.clear();
    }

    @Test
    void notUsedMeansNotRequested() {
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), client);

        assertThat(client.calls()).isZero();
        assertThat(session.acquired()).isFalse();
        assertThat(session.txn()).isEmpty();
    }

    @Test
    void acquiresOnceAndReusesWithinTheRequest() {
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), client);

        String first = session.token();
        String second = session.token();

        assertThat(second).isSameAs(first);
        assertThat(client.calls()).isEqualTo(1);
        assertThat(session.acquired()).isTrue();
        assertThat(session.txn()).isPresent();
    }

    /** Review Focus 1：8 个线程同时首次使用，客户端每次耗时 200 毫秒，只申请一次、8 个结果相同。 */
    @Test
    void concurrentFirstUseAcquiresOnce() throws Exception {
        client.delay = Duration.ofMillis(200);
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), client);
        CountDownLatch start = new CountDownLatch(1);
        Set<String> results = new HashSet<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return session.token();
                }));
            }
            start.countDown();
            for (Future<String> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
        }

        assertThat(client.calls()).isEqualTo(1);
        assertThat(results).hasSize(1);
    }

    @Test
    void aFailedAcquisitionIsNotRetriedWithinTheRequest() {
        client.failure = new TxnTokenUnavailableException("user 暂不可用");
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), client);

        assertThatThrownBy(session::token).isInstanceOf(TxnTokenUnavailableException.class);
        assertThatThrownBy(session::token).isInstanceOf(TxnTokenUnavailableException.class);

        assertThat(client.calls()).isEqualTo(1);
        assertThat(session.acquired()).isTrue();
        assertThat(session.txn()).isEmpty();
    }

    /**
     * 申请途中同一线程又用这个会话（例如以后给内部 HTTP 调用加令牌的拦截器碰上了取令牌这次调用）：按暂不可用失败，不等自己的结果
     * 而卡死。
     */
    @Test
    void reentrantUseOnTheAcquiringThreadFailsInsteadOfWaitingOnItself() {
        AtomicReference<TxnTokenSession> holder = new AtomicReference<>();
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), ignored -> holder.get().token());
        holder.set(session);

        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThatThrownBy(session::token).isInstanceOf(TxnTokenUnavailableException.class));
        assertThatThrownBy(session::token).as("失败也记住").isInstanceOf(TxnTokenUnavailableException.class);
    }

    /** 令牌服务的明确拒绝原样交给每个使用者，状态（停用等）不丢。 */
    @Test
    void aDenialReachesEveryUserWithItsStatus() {
        client.failure = new TxnTokenDeniedException("invalid_request", "user_disabled");
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), client);

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(session::token).isInstanceOfSatisfying(TxnTokenDeniedException.class,
                    denied -> assertThat(denied.status()).contains(SecurityContextResult.Status.DISABLED));
        }
        assertThat(client.calls()).isEqualTo(1);
    }

    /** 客户端返回空值按“暂不可用”处理，不把空令牌放进附件。 */
    @Test
    void anEmptyTokenFromTheClientIsUnavailable() {
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), ignored -> " ");

        assertThatThrownBy(session::token).isInstanceOf(TxnTokenUnavailableException.class);
    }

    /** Review Focus 2：创建时绑着 user 的灰度授权；在没有灰度上下文的线程上首次使用，客户端看到的是创建时那份快照。 */
    @Test
    void acquisitionRunsUnderTheCanaryCapturedAtCreation() throws Exception {
        CanaryContext.Snapshot snapshot = canary("kellen-local");
        TxnTokenSession session = CanaryContext.callWith(snapshot,
                () -> TxnTokenSession.acquiring(request(CanaryContext.get()), client));

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            pool.submit(session::token).get(10, TimeUnit.SECONDS);
        }

        assertThat(client.canaries).containsExactly(snapshot);
        assertThat(client.requests.getFirst().canary()).isSameAs(snapshot);
    }

    /** 原请求没有灰度授权：在恰好绑着别的请求灰度授权的线程上首次使用，也按稳定实例申请，不串到别的请求的灰度。 */
    @Test
    void aRequestWithoutCanaryStaysStableOnACanaryThread() {
        TxnTokenSession session = TxnTokenSession.acquiring(request(null), client);

        CanaryContext.callWith(canary("other"), session::token);

        assertThat(client.canaries).containsExactly((CanaryContext.Snapshot) null);
        assertThat(CanaryContext.get()).isNull();
    }

    @Test
    void reusedInboundTokenNeverCallsTheService() {
        String compact = tokens.mint(claims -> {
        });
        VerifiedTxnToken verified = new VerifiedTxnToken("txn-inbound", "u1", "t1", "kc-1", Set.of(TxnTokens.SCOPE_RPC),
                SpiffeId.forService("github-dev", "ai"), Instant.now().plusSeconds(300), compact);

        TxnTokenSession session = TxnTokenSession.of(verified);

        assertThat(session.token()).isEqualTo(compact);
        assertThat(client.calls()).isZero();
        assertThat(session.acquired()).isFalse();
        assertThat(session.txn()).contains("txn-inbound");
    }

    @Test
    void anUnavailableSessionNeverHasAToken() {
        TxnTokenSession session = TxnTokenSession.unavailable();

        assertThatThrownBy(session::token).isInstanceOf(TxnTokenUnavailableException.class);
        assertThat(session.acquired()).isFalse();
        assertThat(session.txn()).isEmpty();
    }

    @Test
    void toStringCarriesOnlyTheTxn() {
        String subject = "eyJhbGciOiJSUzI1NiJ9.c3ViamVjdC1wYXlsb2Fk.c3ViamVjdC1zaWduYXR1cmU";
        TxnTokenSession session = TxnTokenSession.acquiring(new TxnTokenRequest(subject, "t1", "2001:db8::7", "https",
                canary("kellen-local")), client);

        String token = session.token();
        String text = session.toString();

        assertThat(text).contains(session.txn().orElseThrow());
        for (String segment : token.split("\\.")) {
            assertThat(text).doesNotContain(segment);
        }
        for (String segment : subject.split("\\.")) {
            assertThat(text).doesNotContain(segment);
        }
    }

    /** {@code txn} 没验签、值不可信：含换行等不可打印字符时不进日志。 */
    @Test
    void aTxnThatIsNotPrintableIsLeftOutOfLogs() {
        TxnTokenSession session = TxnTokenSession.acquiring(request(null),
                ignored -> tokens.mint(claims -> claims.claim(TxnTokens.TXN, "txn-1\nforged log line")));

        session.token();

        assertThat(session.txn()).isEmpty();
        assertThat(session.toString()).isEqualTo("TxnTokenSession[txn=-]");
    }

    /** 申请参数打印时不带访问令牌、灰度授权里的令牌与来源地址。 */
    @Test
    void requestToStringHidesTheTokensAndTheAddress() {
        CanaryContext.Snapshot snapshot = canary("kellen-local");
        TxnTokenRequest request = new TxnTokenRequest("subject-access-token", "t1", "2001:db8::7", "https", snapshot);

        assertThat(request.toString()).doesNotContain("subject-access-token").doesNotContain(snapshot.token())
                .doesNotContain("2001:db8::7").contains("t1").contains("kellen-local");
    }

    private static TxnTokenRequest request(CanaryContext.Snapshot canary) {
        return new TxnTokenRequest("subject-access-token", "t1", "2001:db8::7", "https", canary);
    }

    private static CanaryContext.Snapshot canary(String tag) {
        String token = CanaryGrant.issue("user", tag, Instant.now().plusSeconds(30), CANARY_KEY);
        return new CanaryContext.Snapshot(CanaryGrant.verify(token, CANARY_KEY, Instant.now()), token);
    }

    private static String randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 令牌服务替身：记下每次申请的参数与当时线程上的灰度快照，按需变慢或失败。 */
    private final class CountingClient implements TxnTokenServiceClient {

        private final AtomicInteger calls = new AtomicInteger();

        private final List<TxnTokenRequest> requests = new CopyOnWriteArrayList<>();

        private final List<CanaryContext.Snapshot> canaries = new CopyOnWriteArrayList<>();

        private volatile Duration delay = Duration.ZERO;

        private volatile RuntimeException failure;

        @Override
        public String request(TxnTokenRequest request) {
            calls.incrementAndGet();
            requests.add(request);
            canaries.add(CanaryContext.get());
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (failure != null) {
                throw failure;
            }
            return tokens.mint(claims -> {
            });
        }

        int calls() {
            return calls.get();
        }
    }
}
