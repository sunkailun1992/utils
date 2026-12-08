package com.kellen.security.txn;

import com.kellen.traffic.CanaryContext;
import com.nimbusds.jwt.SignedJWT;

import java.text.ParseException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一个外部请求的事务令牌（设计第三期“调用方：每个外部请求一张”；计划取舍 9）。
 *
 * <p>申请是懒的：创建会话不申请，第一次 {@link #token()} 才向令牌服务申请，之后本请求内都用这一张。“至多一次”用
 * {@code AtomicReference<CompletableFuture<String>>} 做 CAS：抢到的调用者在本线程申请并完成这个 future，其余调用者等同一个 future。
 * 不用 {@code synchronized} 包住网络调用：JDK 21 的虚拟线程在 {@code synchronized} 里阻塞会占住载体线程。申请失败也记住，本请求内
 * 不再重试，每个使用者都拿到同一个失败。申请途中同一线程又要令牌（重入）时直接按暂不可用失败，不等自己的结果。</p>
 *
 * <p>申请在 {@link TxnTokenRequest#canary()}（创建时记下的外部请求灰度快照）下进行，不看首次使用时线程上的灰度授权：异步的首次使用
 * 也按原请求选 user，原请求没有灰度授权时也不会串到线程上别的请求的灰度。</p>
 */
public final class TxnTokenSession {

    private static final TxnTokenSession UNAVAILABLE = new TxnTokenSession(null, null, null);

    /** {@code txn} 进日志前的样子：可打印的 ASCII、不含空白，至多 128 个字符（令牌没验签，值不可信）。 */
    private static final int MAX_TXN_LENGTH = 128;

    private final TxnTokenRequest request;

    private final TxnTokenServiceClient client;

    private final VerifiedTxnToken inbound;

    private final AtomicReference<CompletableFuture<String>> acquisition = new AtomicReference<>();

    /** 正在申请的线程；申请途中同一线程再要令牌（重入）时直接失败，不等自己的结果。 */
    private volatile Thread acquirer;

    private TxnTokenSession(TxnTokenRequest request, TxnTokenServiceClient client, VerifiedTxnToken inbound) {
        this.request = request;
        this.client = client;
        this.inbound = inbound;
    }

    /**
     * 外部请求的入口（申请方）建的会话：要用时才申请。
     *
     * @param request 申请参数（含外部请求的灰度快照）
     * @param client  令牌服务客户端
     * @return 会话
     */
    public static TxnTokenSession acquiring(TxnTokenRequest request, TxnTokenServiceClient client) {
        return new TxnTokenSession(Objects.requireNonNull(request, "request"), Objects.requireNonNull(client, "client"), null);
    }

    /**
     * 沿用入站的事务令牌（提供方再调下游时），不再申请。
     *
     * @param token 已验证的入站令牌
     * @return 会话
     */
    public static TxnTokenSession of(VerifiedTxnToken token) {
        return new TxnTokenSession(null, null, Objects.requireNonNull(token, "token"));
    }

    /**
     * 拿不到令牌的会话：给 {@code off} 模式与不是申请方的服务用。
     *
     * @return 会话，{@link #token()} 总是抛 {@link TxnTokenUnavailableException}
     */
    public static TxnTokenSession unavailable() {
        return UNAVAILABLE;
    }

    /**
     * 本请求的事务令牌：第一次调用时申请，之后返回同一张；并发的首次调用只申请一次，其余等它的结果；申请失败也记住。
     *
     * @return 事务令牌原文
     * @throws TxnTokenDeniedException      令牌服务明确拒绝
     * @throws TxnTokenUnavailableException 暂不可用，或这个会话拿不到令牌
     */
    public String token() {
        if (inbound != null) {
            return inbound.compact();
        }
        if (client == null) {
            throw new TxnTokenUnavailableException("这个会话不申请事务令牌（用户上下文模式 off，或本服务不是申请方）");
        }
        CompletableFuture<String> mine = new CompletableFuture<>();
        CompletableFuture<String> existing = acquisition.compareAndExchange(null, mine);
        if (existing != null) {
            if (!existing.isDone() && acquirer == Thread.currentThread()) {
                // 申请途中同一线程又要令牌：等自己的结果会永远等下去
                throw new TxnTokenUnavailableException("申请事务令牌途中同一线程又要令牌（重入），不等自己的结果");
            }
            return await(existing);
        }
        acquirer = Thread.currentThread();
        try {
            String token = CanaryContext.callWith(request.canary(), () -> client.request(request));
            if (token == null || token.isBlank()) {
                throw new TxnTokenUnavailableException("令牌服务客户端没有给出事务令牌");
            }
            mine.complete(token);
            return token;
        } catch (TxnTokenDeniedException | TxnTokenUnavailableException e) {
            mine.completeExceptionally(e);
            throw e;
        } catch (RuntimeException e) {
            TxnTokenUnavailableException failure = new TxnTokenUnavailableException("申请事务令牌失败", e);
            mine.completeExceptionally(failure);
            throw failure;
        } catch (Error e) {
            mine.completeExceptionally(new TxnTokenUnavailableException("申请事务令牌失败", e));
            throw e;
        } finally {
            acquirer = null;
        }
    }

    /**
     * 是否向令牌服务申请过（含正在申请、申请失败）。
     *
     * @return 沿用入站令牌的会话与拿不到令牌的会话总是 {@code false}
     */
    public boolean acquired() {
        return acquisition.get() != null;
    }

    /**
     * 沿用的入站令牌里的租户：请求没带租户头时，业务上下文按它取（终审 Important 6）。
     *
     * @return 沿用入站令牌的会话为令牌的租户（令牌没带时为空）；其他会话为空
     */
    public Optional<String> inboundTenant() {
        return inbound == null ? Optional.empty() : Optional.ofNullable(inbound.tenantId());
    }

    /**
     * 本请求的事务 ID，供日志用：只解析、不验签；还没申请、申请失败或解析不了时为空。
     *
     * @return 事务 ID
     */
    public Optional<String> txn() {
        if (inbound != null) {
            return Optional.ofNullable(inbound.txn());
        }
        CompletableFuture<String> future = acquisition.get();
        if (future == null || !future.isDone() || future.isCompletedExceptionally()) {
            return Optional.empty();
        }
        return txnOf(future.getNow(null));
    }

    /**
     * @return 只带事务 ID，不带令牌原文
     */
    @Override
    public String toString() {
        return "TxnTokenSession[txn=" + txn().orElse("-") + "]";
    }

    private static String await(CompletableFuture<String> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            // 只以这两种异常完成（见 token()）
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new TxnTokenUnavailableException("申请事务令牌失败", e.getCause());
        }
    }

    private static Optional<String> txnOf(String compact) {
        try {
            String txn = SignedJWT.parse(compact).getJWTClaimsSet().getStringClaim(TxnTokens.TXN);
            return Optional.ofNullable(txn).filter(TxnTokenSession::printable);
        } catch (ParseException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * {@code txn} 能不能写进日志：非空、至多 128 字符的可打印 ASCII（不含空白）。
     *
     * @param value 取值
     * @return 能写进日志
     */
    static boolean printable(String value) {
        return !value.isEmpty() && value.length() <= MAX_TXN_LENGTH && value.chars().allMatch(c -> c > 0x20 && c < 0x7f);
    }
}
