package com.kellen.security.txn;

import com.kellen.security.txn.test.TestTxnTokens;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.Base64URL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.Closeable;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * 事务令牌验证（设计第三期第 4 节；计划任务 3）：按固定顺序逐项核对，每种不通过给出原因码；不认识的 {@code kid} 重取一次公钥集合，
 * 重取有频率上限（OIDC Core 第 10.1.1 节）。
 */
class TxnTokenVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-07T08:00:00Z");

    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static final TestTxnTokens TOKENS = new TestTxnTokens(CLOCK);

    private static final TxnTokenVerifier VERIFIER = new TxnTokenVerifier(TOKENS.jwkSource(), "github-dev", CLOCK);

    @Test
    void acceptsAWellFormedToken() {
        String compact = TOKENS.mint(c -> {
        });

        VerifiedTxnToken v = VERIFIER.verify(compact);

        assertThat(v.userId()).isEqualTo("u1");
        assertThat(v.tenantId()).isEqualTo("t1");
        assertThat(v.idpSubject()).isEqualTo("kc-1");
        assertThat(v.scopes()).containsExactly("fleet.rpc");
        assertThat(v.requestingWorkload().serviceName()).isEqualTo("ai");
        assertThat(v.expiresAt()).isEqualTo(NOW.plusSeconds(300));
        assertThat(v.txn()).isNotBlank();
        assertThat(v.compact()).isEqualTo(compact);
    }

    @Test
    void acceptsTheMediaTypeFormOfTyp() {
        String compact = TOKENS.mint(h -> h.type(new JOSEObjectType("application/txntoken+jwt")), c -> {
        });

        assertThat(VERIFIER.verify(compact).userId()).isEqualTo("u1");
    }

    @Test
    void scopeIsASpaceDelimitedList() {
        assertThat(VERIFIER.verify(TOKENS.mint(c -> c.claim("scope", "fleet.context fleet.rpc"))).scopes())
                .containsExactlyInAnyOrder("fleet.context", "fleet.rpc");
    }

    @ParameterizedTest(name = "{2} → {1}")
    @MethodSource
    void rejectsWithReason(String compact, String reason, String description) {
        assertThatThrownBy(() -> VERIFIER.verify(compact)).isInstanceOf(TxnTokenRejectedException.class)
                .extracting("reason").isEqualTo(reason);
    }

    static Stream<Arguments> rejectsWithReason() {
        String valid = TOKENS.mint(c -> {
        });
        return Stream.of(
                arguments("abc.def", "malformed", "两段"),
                arguments("not-a-token", "malformed", "一段"),
                arguments("a.b.c.d.e", "malformed", "五段（JWE 的样子）"),
                arguments(header(valid, "{\"alg\":\"ES256\",\"typ\":\"txntoken+jwt\",\"kid\":\"fleet-txn-token.v1\"}", "bm90IGpzb24"),
                        "malformed", "载荷不是 JSON"),
                arguments(TOKENS.mint(h -> h.type(JOSEObjectType.JWT), c -> {
                }), "bad_type", "typ=JWT"),
                arguments(TOKENS.mint(h -> h.type(new JOSEObjectType("fleet-ctx+jwt")), c -> {
                }), "bad_type", "typ=fleet-ctx+jwt"),
                arguments(TOKENS.mint(h -> h.type(null), c -> {
                }), "bad_type", "没有 typ"),
                arguments(header(valid, "{\"alg\":\"HS256\",\"typ\":\"txntoken+jwt\",\"kid\":\"fleet-txn-token.v1\"}", null),
                        "bad_algorithm", "alg=HS256"),
                arguments(unsigned(valid), "bad_algorithm", "alg=none"),
                arguments(header(valid, "{\"alg\":\"ES384\",\"typ\":\"txntoken+jwt\",\"kid\":\"fleet-txn-token.v1\"}", null),
                        "bad_algorithm", "alg=ES384"),
                arguments(TOKENS.mint(h -> h.keyID("fleet-txn-token.v9"), c -> {
                }), "unknown_key", "不认识的 kid"),
                arguments(TOKENS.mint(h -> h.keyID(null), c -> {
                }), "unknown_key", "没有 kid"),
                arguments(new TestTxnTokens(CLOCK).mint(c -> {
                }), "bad_signature", "另一把钥签、kid 不变"),
                arguments(TOKENS.mint(c -> c.issuer("spiffe://github-dev/ai")), "wrong_issuer", "iss=ai"),
                arguments(TOKENS.mint(c -> c.audience("other-td")), "wrong_audience", "aud=other-td"),
                arguments(TOKENS.mint(c -> c.issueTime(Date.from(NOW.minusSeconds(361))).expirationTime(Date.from(NOW.minusSeconds(61)))),
                        "expired", "exp=now-61s"),
                arguments(TOKENS.mint(c -> c.issueTime(Date.from(NOW.plusSeconds(61))).expirationTime(Date.from(NOW.plusSeconds(361)))),
                        "issued_in_future", "iat=now+61s"),
                arguments(TOKENS.mint(c -> c.expirationTime(null)), "missing_claim", "缺 exp"),
                arguments(TOKENS.mint(c -> c.issueTime(null)), "missing_claim", "缺 iat"),
                arguments(TOKENS.mint(c -> c.claim("txn", null)), "missing_claim", "缺 txn"),
                arguments(TOKENS.mint(c -> c.subject(null)), "missing_claim", "缺 sub"),
                arguments(TOKENS.mint(c -> c.claim("scope", null)), "missing_claim", "缺 scope"),
                arguments(TOKENS.mint(c -> c.claim("req_wl", null)), "missing_claim", "缺 req_wl"),
                arguments(TOKENS.mint(c -> c.claim("tctx", Map.of("idp_sub", "kc-1"))), "missing_claim", "缺 tctx.tenant_id"),
                arguments(TOKENS.mint(c -> c.claim("tctx", null)), "missing_claim", "缺 tctx"),
                arguments(TOKENS.mint(c -> c.claim("req_wl", "ai")), "malformed", "req_wl 不是 SPIFFE ID"));
    }

    @Test
    void expiryAllowsSixtySecondsOfSkew() {
        assertThat(VERIFIER.verify(TOKENS.mint(c -> c.issueTime(Date.from(NOW.minusSeconds(359)))
                .expirationTime(Date.from(NOW.minusSeconds(59))))).userId()).isEqualTo("u1");
        assertThat(VERIFIER.verify(TOKENS.mint(c -> c.issueTime(Date.from(NOW.plusSeconds(59)))
                .expirationTime(Date.from(NOW.plusSeconds(359))))).userId()).isEqualTo("u1");
    }

    @Test
    void anUnknownKidTriggersOneRefetch() throws IOException {
        TestTxnTokens tokens = new TestTxnTokens(CLOCK);
        CountingSource remote = new CountingSource(tokens);
        JWKSource<SecurityContext> keys = TxnJwkSources.cached(remote);
        try {
            TxnTokenVerifier verifier = new TxnTokenVerifier(keys, "github-dev", CLOCK);
            verifier.verify(tokens.mint(c -> {
            }));
            assertThat(remote.fetches()).isEqualTo(1);

            tokens.rotate();
            assertThat(verifier.verify(tokens.mint(c -> {
            })).userId()).as("用 v2 签的令牌：重取一次后认得").isEqualTo("u1");
            assertThat(remote.fetches()).isEqualTo(2);

            verifier.verify(tokens.mint(c -> {
            }));
            assertThat(remote.fetches()).as("同一 kid 再验不再取").isEqualTo(2);
        } finally {
            ((Closeable) keys).close();
        }
    }

    @Test
    void unknownKidRefetchesAreRateLimited() throws IOException {
        TestTxnTokens tokens = new TestTxnTokens(CLOCK);
        CountingSource remote = new CountingSource(tokens);
        JWKSource<SecurityContext> keys = TxnJwkSources.cached(remote);
        try {
            TxnTokenVerifier verifier = new TxnTokenVerifier(keys, "github-dev", CLOCK);
            verifier.verify(tokens.mint(c -> {
            }));

            assertThatThrownBy(() -> verifier.verify(tokens.mint(h -> h.keyID("fleet-txn-token.v7"), c -> {
            }))).extracting("reason").isEqualTo("unknown_key");
            assertThat(remote.fetches()).isEqualTo(2);

            assertThatThrownBy(() -> verifier.verify(tokens.mint(h -> h.keyID("fleet-txn-token.v8"), c -> {
            }))).as("30 秒内第二个不认识的 kid 不再取").extracting("reason").isEqualTo("unknown_key");
            assertThat(remote.fetches()).isEqualTo(2);
        } finally {
            ((Closeable) keys).close();
        }
    }

    /** 取公钥集合本身失败（user 不可用）是技术故障，不是签名不对，也不是不认识的钥。 */
    @Test
    void aKeySourceFailureIsReportedAsKeysUnavailable() {
        JWKSource<SecurityContext> broken = (selector, context) -> {
            throw new KeySourceException("connection refused");
        };

        assertThatThrownBy(() -> new TxnTokenVerifier(broken, "github-dev", CLOCK).verify(TOKENS.mint(c -> {
        }))).isInstanceOf(TxnTokenRejectedException.class).extracting("reason").isEqualTo("keys_unavailable");
    }

    /**
     * 公钥集合一直取不到（user 不可用）：限频层 30 秒内只放两次真的去取，其余请求也要报 {@code keys_unavailable}，不能当成不认识的钥
     * （终审 Important 5：否则 strict 下回 403 而不是 503，{@code unknown_key} 也会误报）。
     */
    @Test
    void aKeySourceThatKeepsFailingStaysKeysUnavailableUnderTheRateLimit() throws IOException {
        AtomicInteger fetches = new AtomicInteger();
        JWKSource<SecurityContext> keys = TxnJwkSources.cached(new JWKSetSource<>() {
            @Override
            public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator refreshEvaluator, long currentTime, SecurityContext context)
                    throws KeySourceException {
                fetches.incrementAndGet();
                throw new JWKSetUnavailableException("connection refused");
            }

            @Override
            public void close() {
            }
        });
        try {
            TxnTokenVerifier verifier = new TxnTokenVerifier(keys, "github-dev", CLOCK);
            for (int attempt = 1; attempt <= 4; attempt++) {
                assertThatThrownBy(() -> verifier.verify(TOKENS.mint(c -> {
                }))).as("第 %d 次", attempt).extracting("reason").isEqualTo("keys_unavailable");
            }
            assertThat(fetches).as("限频照旧：30 秒内只真的取两次").hasValue(2);
        } finally {
            ((Closeable) keys).close();
        }
    }

    @Test
    void toStringNeverContainsTheToken() {
        String compact = TOKENS.mint(c -> {
        });
        VerifiedTxnToken v = VERIFIER.verify(compact);

        assertThat(v.toString()).contains(v.txn());
        for (String part : compact.split("\\.")) {
            assertThat(v.toString()).doesNotContain(part);
        }
        String rejected = TOKENS.mint(c -> c.audience("other-td"));
        assertThatThrownBy(() -> VERIFIER.verify(rejected)).satisfies(e -> {
            for (String part : rejected.split("\\.")) {
                assertThat(e.getMessage()).doesNotContain(part);
            }
        });
    }

    /** 换掉头部（签名段可选地清空），载荷与签名照旧。 */
    private static String header(String compact, String headerJson, String payload) {
        String[] parts = compact.split("\\.");
        return Base64URL.encode(headerJson) + "." + (payload == null ? parts[1] : payload) + "." + parts[2];
    }

    private static String unsigned(String compact) {
        return Base64URL.encode("{\"alg\":\"none\",\"typ\":\"txntoken+jwt\"}") + "." + compact.split("\\.")[1] + ".";
    }

    /** 测试替身：模拟 user 的公钥集合接口，记下被取了几次。 */
    private static final class CountingSource implements JWKSetSource<SecurityContext> {

        private final TestTxnTokens tokens;

        private final AtomicInteger fetches = new AtomicInteger();

        CountingSource(TestTxnTokens tokens) {
            this.tokens = tokens;
        }

        @Override
        public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator refreshEvaluator, long currentTime, SecurityContext context)
                throws KeySourceException {
            fetches.incrementAndGet();
            return new JWKSet(tokens.jwkSource().get(new JWKSelector(new JWKMatcher.Builder().build()), null));
        }

        @Override
        public void close() {
        }

        int fetches() {
            return fetches.get();
        }
    }
}
