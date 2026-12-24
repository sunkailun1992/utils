package com.kellen.security.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.EXPIRED;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.KEY_MISMATCH;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.MISSING;

/**
 * 在服务进程内续期的身份来源（设计第一期第 2 节）。
 *
 * <ul>
 *   <li>启动：读文件并校验，读出的信任包先按指纹核对（装进内存的就是这一份，不符就启动失败）；证书缺失、已过期或私钥与证书
 *       不是一对（换证书中途崩溃）时用 AppRole 取证，取不到就启动失败。</li>
 *   <li>续期：寿命过 2/3（加抖动）时，本机生成新密钥，凭当前证书登录换新证书；证书已过期则改用 AppRole。
 *       新证书先校验再原子写盘，然后通知订阅方。</li>
 *   <li>失败每分钟重试并告警；剩余不足 1/3 仍失败记 ERROR。</li>
 *   <li>每分钟按墙上时钟检查一次是否到期续期：单调时钟在 Mac 休眠时不走，只排一个延迟任务，醒来后可能证书已过期而任务未到点。</li>
 * </ul>
 */
public class RenewingWorkloadIdentitySource implements WorkloadIdentitySource, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RenewingWorkloadIdentitySource.class);

    private static final Duration TICK = Duration.ofMinutes(1);

    private final IdentityFileStore store;

    private final SpiffeId expected;

    private final CertificateAuthorityClient authority;

    private final WorkloadIdentityValidator validator;

    private final Clock clock;

    private final ScheduledExecutorService scheduler;

    private final RandomGenerator random;

    private final IdentityMetrics metrics;

    private final String bundleSha256;

    private final AtomicReference<WorkloadIdentity> current = new AtomicReference<>();

    private final List<Consumer<WorkloadIdentity>> listeners = new CopyOnWriteArrayList<>();

    private final DynamicX509KeyManager keyManager = new DynamicX509KeyManager(this::current);

    private final DynamicX509TrustManager trustManager = new DynamicX509TrustManager(this::current);

    private volatile Instant nextAttempt;

    private volatile ScheduledFuture<?> ticking;

    private volatile boolean closed;

    /**
     * 组装身份来源，{@link #start()} 之后才可用。
     *
     * @param store     身份文件
     * @param expected  本服务的身份
     * @param authority 签发方客户端
     * @param validator 校验器
     * @param clock     墙上时钟
     * @param scheduler 调度器，每分钟一拍
     * @param random    抖动的随机源
     * @param metrics   指标
     * @param bundleSha256 信任包根证书的 SHA-256 指纹（{@code fleet.security.identity.bundle.sha256}）：{@link #start()} 从磁盘读出、
     *                     要装进内存的信任包先按它核对；没给按不符处理
     */
    public RenewingWorkloadIdentitySource(IdentityFileStore store, SpiffeId expected, CertificateAuthorityClient authority,
                                          WorkloadIdentityValidator validator, Clock clock,
                                          ScheduledExecutorService scheduler, RandomGenerator random,
                                          IdentityMetrics metrics, String bundleSha256) {
        this.store = store;
        this.expected = expected;
        this.authority = authority;
        this.validator = validator;
        this.clock = clock;
        this.scheduler = scheduler;
        this.random = random;
        this.metrics = metrics;
        this.bundleSha256 = bundleSha256;
    }

    /**
     * 读文件、必要时用 AppRole 取证，然后开始每分钟一拍的检查。读出的信任包先按指纹核对：装进内存的是这一次读到的，
     * 不是调用方此前核对过的那一次——信任包放在私有目录之外时，两次读取之间文件可能被换。
     *
     * @throws InvalidWorkloadIdentityException 身份不可用（含信任包与指纹不符），启动应失败
     */
    public void start() {
        WorkloadIdentity identity;
        try {
            identity = store.load(expected);
            // 先核对指纹再拿它当信任锚：链校验只要求能接到包里任意一张根，多出来的根照过。指纹不符不在下面三种改去取证的原因里，
            // 直接启动失败。
            validator.validateBundle(identity.trustBundle(), bundleSha256);
            validator.validate(identity, expected, clock.instant());
        } catch (InvalidWorkloadIdentityException e) {
            if (e.reason() != MISSING && e.reason() != EXPIRED && e.reason() != KEY_MISMATCH) {
                throw e;
            }
            identity = bootstrapAtStart(e.reason());
        }
        accept(identity);
        ticking = scheduler.scheduleWithFixedDelay(this::tick, TICK.toMillis(), TICK.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public WorkloadIdentity current() {
        WorkloadIdentity identity = current.get();
        if (identity == null) {
            throw new IllegalStateException("身份来源还没启动");
        }
        return identity;
    }

    @Override
    public AutoCloseable subscribe(Consumer<WorkloadIdentity> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    @Override
    public X509ExtendedKeyManager keyManager() {
        return keyManager;
    }

    @Override
    public X509ExtendedTrustManager trustManager() {
        return trustManager;
    }

    @Override
    public void close() {
        closed = true;
        ScheduledFuture<?> future = ticking;
        if (future != null) {
            future.cancel(false);
        }
    }

    private WorkloadIdentity bootstrapAtStart(InvalidWorkloadIdentityException.Reason reason) {
        try {
            WorkloadIdentity identity = obtain(true, null);
            log.info("服务身份 {} 已用 {} 取得证书（启动时{}），到期 {}", expected, bootstrapName(), describe(reason), identity.notAfter());
            return identity;
        } catch (RuntimeException e) {
            throw new InvalidWorkloadIdentityException(reason,
                    "服务身份 " + expected + " 启动时" + describe(reason) + "，用 " + bootstrapName() + " 取证失败：" + e.getMessage(), e);
        }
    }

    /** 不凭证书取证时用的是哪种登录，写日志用：签发方客户端说是 kubernetes 就是 Pod 的服务账号令牌，否则是 AppRole。 */
    private String bootstrapName() {
        return "kubernetes".equals(authority.bootstrapMethod()) ? "Kubernetes 服务账号令牌" : "AppRole";
    }

    private static String describe(InvalidWorkloadIdentityException.Reason reason) {
        return switch (reason) {
            case MISSING -> "没有证书";
            case EXPIRED -> "证书已过期";
            case KEY_MISMATCH -> "私钥与证书不是一对（上次换证书可能在两次改名之间中断）";
            default -> reason.name();
        };
    }

    private void tick() {
        if (closed || clock.instant().isBefore(nextAttempt)) {
            return;
        }
        WorkloadIdentity old = current();
        boolean expired = !clock.instant().isBefore(old.notAfter());
        try {
            WorkloadIdentity renewed = obtain(expired, old);
            log.info("服务身份 {} 已续期（{}），新证书到期 {}", expected, expired ? "证书已过期，用 " + bootstrapName() : "证书认证",
                    renewed.notAfter());
            notifyListeners(renewed);
        } catch (Throwable e) {
            // 周期任务只要抛出任何 Throwable 就不再执行，所以除虚拟机错误外都在这里接住，照常排下一次。虚拟机错误照旧抛出，
            // 抛出前记 ERROR：续期随之永久停止，否则要等证书过期、调用失败才暴露。
            if (e instanceof VirtualMachineError fatal) {
                log.error("服务身份 {} 续期时遇到虚拟机错误，续期已停止，证书到期（{}）前须重启服务：{}", expected, old.notAfter(),
                        fatal.toString());
                throw fatal;
            }
            nextAttempt = clock.instant().plus(RenewalSchedule.RETRY_INTERVAL);
            Duration remaining = Duration.between(clock.instant(), old.notAfter());
            if (e instanceof LinkageError) {
                log.error("服务身份 {} 续期失败（依赖或接口版本不兼容），1 分钟后重试：{}", expected, e.toString());
            } else if (remaining.compareTo(old.lifetime().dividedBy(3)) < 0) {
                log.error("服务身份 {} 续期失败，证书剩余 {}，不足寿命的 1/3：{}", expected, remaining, e.getMessage());
            } else {
                log.warn("服务身份 {} 续期失败，1 分钟后重试：{}", expected, e.getMessage());
            }
        }
    }

    /** 本机生成新密钥换证，校验后原子写盘并设为当前身份；失败时当前身份不变。 */
    private WorkloadIdentity obtain(boolean withoutCertificate, WorkloadIdentity old) {
        String method = withoutCertificate ? authority.bootstrapMethod() : "cert";
        try {
            KeyPair next = CertificateSigningRequests.newKeyPair();
            WorkloadIdentity issued = withoutCertificate ? authority.bootstrap(next) : authority.renew(old, next);
            validator.validate(issued, expected, clock.instant());
            store.store(issued);
            accept(issued);
            metrics.renewal(method, true);
            return issued;
        } catch (Throwable e) {
            rethrowIfFatal(e);
            metrics.renewal(method, false);
            throw e;
        }
    }

    private void accept(WorkloadIdentity identity) {
        current.set(identity);
        metrics.certificate(identity.notAfter());
        nextAttempt = RenewalSchedule.nextRenewal(identity.notBefore(), identity.notAfter(), random);
    }

    private static void rethrowIfFatal(Throwable e) {
        if (e instanceof VirtualMachineError fatal) {
            throw fatal;
        }
    }

    private void notifyListeners(WorkloadIdentity identity) {
        for (Consumer<WorkloadIdentity> listener : listeners) {
            try {
                listener.accept(identity);
            } catch (Throwable e) {
                rethrowIfFatal(e);
                if (e instanceof LinkageError) {
                    log.error("证书更换的订阅方处理失败（依赖或接口版本不兼容）：{}", e.toString(), e);
                } else {
                    log.warn("证书更换的订阅方处理失败：{}", e.getMessage(), e);
                }
            }
        }
    }
}
