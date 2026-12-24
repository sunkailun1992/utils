package com.kellen.security.identity;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.kellen.security.identity.CertificateAuthorityException.Reason.NO_BOOTSTRAP_CREDENTIAL;
import static com.kellen.security.identity.CertificateAuthorityException.Reason.UNREACHABLE;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.BUNDLE_FINGERPRINT_MISMATCH;
import static com.kellen.security.identity.InvalidWorkloadIdentityException.Reason.EXPIRED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 身份来源的续期（设计第一期第 2 节）：寿命过 2/3 加抖动时凭当前证书续期、每次换新密钥；失败每分钟重试并告警；
 * 证书缺失或已过期时用 AppRole 取证；每分钟按墙上时钟检查一次，Mac 休眠醒来也能及时续上。
 */
class RenewingWorkloadIdentitySourceTest {

    private static final Instant T0 = Instant.parse("2026-12-02T00:00:00Z");

    private static final Duration DAY = Duration.ofHours(24);

    private final TestPki pki = TestPki.create("github-dev");

    private final MutableClock clock = new MutableClock(T0);

    private final ManualScheduler scheduler = new ManualScheduler();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private final Logger logger = (Logger) LoggerFactory.getLogger(RenewingWorkloadIdentitySource.class);

    private final FakeAuthority authority = new FakeAuthority();

    @TempDir
    Path root;

    private IdentityFileStore store;

    @BeforeEach
    void setUp() {
        store = new IdentityFileStore(root, "github-dev", "user");
        pki.writeBundle(store.bundleFile());
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    @Test
    void renewsAtTheScheduledTimeWithANewKeyAndTheSameSans() throws Exception {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source();
        source.start();
        WorkloadIdentity old = source.current();

        runUntil(T0.plus(Duration.ofHours(16)).minus(Duration.ofMinutes(1)));
        assertThat(authority.calls).isEmpty();
        runUntil(T0.plus(Duration.ofHours(16)));

        assertThat(authority.calls).containsExactly("renew");
        assertThat(source.current().privateKey()).isNotEqualTo(old.privateKey());
        assertThat(source.current().id()).isEqualTo(old.id());
        assertThat(List.copyOf(source.current().leaf().getSubjectAlternativeNames()))
                .containsExactlyInAnyOrderElementsOf(old.leaf().getSubjectAlternativeNames());
        assertThat(store.load(id("user")).leaf().getSerialNumber()).isEqualTo(source.current().leaf().getSerialNumber());
        assertThat(scheduler.periodsMillis()).containsExactly(60_000L);
        assertThat(counter("cert", "success")).isEqualTo(1);
    }

    @Test
    void failedRenewalRetriesEveryMinuteAndWarnsEachTime() {
        storeValid(T0);
        // 抖动取一半（36 分钟），重试时剩余寿命仍多于 1/3，记的是 WARN
        RenewingWorkloadIdentitySource source = source(RenewalScheduleTest.fixed(0.5));
        source.start();
        authority.failuresLeft = 2;

        runUntil(T0.plus(Duration.ofHours(16)));

        Instant planned = T0.plus(Duration.ofHours(16)).minus(Duration.ofMinutes(36));
        assertThat(authority.callTimes).containsExactly(planned, planned.plus(Duration.ofMinutes(1)),
                planned.plus(Duration.ofMinutes(2)));
        assertThat(events(Level.WARN)).hasSize(2);
        assertThat(events(Level.ERROR)).isEmpty();
        assertThat(counter("cert", "failure")).isEqualTo(2);
        assertThat(counter("cert", "success")).isEqualTo(1);
    }

    /** 依赖版本偏差常在第一次续期时才暴露（NoSuchMethodError 等）：记 ERROR、计一次失败、1 分钟后重试，续期线程不能停。 */
    @Test
    void linkageErrorDuringRenewalIsRetriedInsteadOfStoppingRenewal() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source(RenewalScheduleTest.fixed(0.5));
        source.start();
        authority.linkageErrorsLeft = 1;

        runUntil(T0.plus(Duration.ofHours(16)));

        Instant planned = T0.plus(Duration.ofHours(16)).minus(Duration.ofMinutes(36));
        assertThat(authority.callTimes).containsExactly(planned, planned.plus(Duration.ofMinutes(1)));
        assertThat(counter("cert", "failure")).isEqualTo(1);
        assertThat(counter("cert", "success")).isEqualTo(1);
        assertThat(events(Level.ERROR)).hasSize(1);
    }

    /** 补审：续期遇到虚拟机错误照旧抛出（不吞），但抛出前记 ERROR——周期任务随之永久取消，否则要等证书过期才暴露。 */
    @Test
    void virtualMachineErrorDuringRenewalIsLoggedBeforeRenewalStops() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source(RenewalScheduleTest.fixed(0.5));
        source.start();
        authority.fatalErrorsLeft = 1;

        assertThatThrownBy(() -> runUntil(T0.plus(Duration.ofHours(16)))).isInstanceOf(OutOfMemoryError.class);

        assertThat(events(Level.ERROR)).anySatisfy(event -> assertThat(event.getFormattedMessage()).contains("续期已停止"));
    }

    @Test
    void subscriberLinkageErrorDoesNotStopTheOthers() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source();
        source.start();
        source.subscribe(identity -> {
            throw new NoClassDefFoundError("probe");
        });
        AtomicInteger notified = new AtomicInteger();
        source.subscribe(identity -> notified.incrementAndGet());

        runUntil(T0.plus(Duration.ofHours(16)));

        assertThat(notified).hasValue(1);
        assertThat(events(Level.ERROR)).hasSize(1);
    }

    @Test
    void errorWhenLessThanAThirdRemainsAndStillFailing() {
        storeValid(T0);
        source().start();
        authority.failuresLeft = Integer.MAX_VALUE;

        runUntil(T0.plus(Duration.ofHours(16)).plus(Duration.ofMinutes(1)));

        assertThat(events(Level.WARN)).hasSize(1);
        assertThat(events(Level.ERROR)).hasSize(1);
    }

    @Test
    void subscribersAreNotifiedAfterTheFilesAreReplaced() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source();
        source.start();
        AtomicReference<BigInteger> seenOnDisk = new AtomicReference<>();
        source.subscribe(identity -> seenOnDisk.set(store.load(id("user")).leaf().getSerialNumber()));

        runUntil(T0.plus(Duration.ofHours(16)));

        assertThat(seenOnDisk.get()).isEqualTo(source.current().leaf().getSerialNumber());
    }

    @Test
    void missingAtStartBootstrapsWithAppRole() {
        RenewingWorkloadIdentitySource source = source();
        source.start();

        assertThat(authority.calls).containsExactly("bootstrap");
        assertThat(Files.exists(store.certificateFile())).isTrue();
        assertThat(store.load(id("user")).leaf().getSerialNumber()).isEqualTo(source.current().leaf().getSerialNumber());
        assertThat(counter("approle", "success")).isEqualTo(1);
    }

    /** 首次取证走哪种登录由签发方客户端说了算：Kubernetes 里是服务账号令牌，指标的 method 标签与日志都照实写。 */
    @Test
    void missingAtStartBootstrapsWithTheAuthoritysOwnMethod() {
        authority.bootstrapMethod = "kubernetes";
        RenewingWorkloadIdentitySource source = source();
        source.start();

        assertThat(authority.calls).containsExactly("bootstrap");
        assertThat(counter("kubernetes", "success")).isEqualTo(1);
        assertThat(counter("approle", "success")).isZero();
        assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("Kubernetes 服务账号令牌") && !line.contains("AppRole"));
    }

    /** 换证书先换私钥后换证书：两次改名之间崩溃会留下新私钥配旧证书。启动时与缺失、过期一样用 AppRole 重新取一对。 */
    @Test
    void keyLeftWithoutItsCertificateByACrashAtStartBootstrapsWithAppRole() throws Exception {
        storeValid(T0.minus(Duration.ofHours(1)));
        TestPki.IssuedIdentity interrupted = pki.issue("user", T0.minus(Duration.ofMinutes(1)), T0.plus(DAY));
        Files.write(store.privateKeyFile(),
                new WorkloadIdentity(id("user"), interrupted.chain(), interrupted.privateKey(), List.of(pki.root())).privateKeyPem());
        RenewingWorkloadIdentitySource source = source();

        source.start();

        assertThat(authority.calls).containsExactly("bootstrap");
        assertThat(store.load(id("user")).leaf().getSerialNumber()).isEqualTo(source.current().leaf().getSerialNumber());
    }

    @Test
    void expiredAtStartBootstrapsWithAppRole() {
        storeValid(T0.minus(Duration.ofHours(25)));
        RenewingWorkloadIdentitySource source = source();
        source.start();

        assertThat(authority.calls).containsExactly("bootstrap");
        assertThat(source.current().notAfter()).isAfter(T0);
    }

    @Test
    void expiredAtStartWithoutBootstrapCredentialFailsWithReason() {
        storeValid(T0.minus(Duration.ofHours(25)));
        authority.noCredential = true;

        assertThatThrownBy(() -> source().start()).isInstanceOf(InvalidWorkloadIdentityException.class)
                .satisfies(e -> {
                    assertThat(((InvalidWorkloadIdentityException) e).reason()).isEqualTo(EXPIRED);
                    assertThat(e.getCause()).isInstanceOf(CertificateAuthorityException.class);
                    assertThat(((CertificateAuthorityException) e.getCause()).reason()).isEqualTo(NO_BOOTSTRAP_CREDENTIAL);
                });
    }

    /**
     * 信任包放在私有目录之外（{@code fleet.security.identity.bundle.file}）时没有 0700 目录挡着：自动配置核对过指纹之后、
     * {@code start()} 读身份文件之前，文件被换成“原来的根加另一张根”，链校验照过（只要求能接到包里任意一张根）。
     * {@code start()} 对自己读出来、要装进内存的这一份再按指纹核对：启动失败，原因是指纹不符，不去取证，也没有可用的身份。
     */
    @Test
    void bundleSwappedAfterTheStartupCheckFailsAtStartWithTheFingerprintReason(@TempDir Path mounted) throws Exception {
        Path bundle = mounted.resolve("bundle.pem");
        pki.writeBundle(bundle);
        store = new IdentityFileStore(root, "github-dev", "user", bundle);
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source();
        // 自动配置的那一次核对：这时读到的还是原来的根
        new WorkloadIdentityValidator().validateBundle(store.loadBundle(), rootSha256());
        Files.write(bundle, Pem.encodeCertificates(List.of(pki.root(), pki.otherRoot().root())));

        assertThatThrownBy(source::start).isInstanceOf(InvalidWorkloadIdentityException.class)
                .satisfies(e -> assertThat(((InvalidWorkloadIdentityException) e).reason()).isEqualTo(BUNDLE_FINGERPRINT_MISMATCH));

        assertThat(authority.calls).isEmpty();
        assertThatThrownBy(source::current).isInstanceOf(IllegalStateException.class);
    }

    /** 没给指纹不等于不核对：按不符处理、启动失败，漏了接线的调用方不会把磁盘上的信任包原样装进内存。 */
    @Test
    void startWithoutAFingerprintFailsInsteadOfSkippingTheCheck() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = new RenewingWorkloadIdentitySource(store, id("user"), authority,
                new WorkloadIdentityValidator(), clock, scheduler, RenewalScheduleTest.fixed(0.0),
                new IdentityMetrics(registry, clock), null);

        assertThatThrownBy(source::start).isInstanceOf(InvalidWorkloadIdentityException.class)
                .satisfies(e -> assertThat(((InvalidWorkloadIdentityException) e).reason()).isEqualTo(BUNDLE_FINGERPRINT_MISMATCH));

        assertThat(authority.calls).isEmpty();
    }

    @Test
    void expiredWhileAsleepFallsBackToAppRole() {
        storeValid(T0);
        source().start();

        clock.set(T0.plus(Duration.ofHours(25)));
        scheduler.tick();

        assertThat(authority.calls).containsExactly("bootstrap");
        assertThat(counter("approle", "success")).isEqualTo(1);
    }

    @Test
    void certificateWithTheWrongIdentityIsDiscarded() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source();
        source.start();
        BigInteger before = source.current().leaf().getSerialNumber();
        authority.issueFor = "rag";

        runUntil(T0.plus(Duration.ofHours(16)));

        assertThat(source.current().leaf().getSerialNumber()).isEqualTo(before);
        assertThat(events(Level.WARN)).hasSize(1);
        authority.issueFor = "user";
        runUntil(T0.plus(Duration.ofHours(16)).plus(Duration.ofMinutes(1)));
        assertThat(authority.calls).containsExactly("renew", "renew");
        assertThat(source.current().leaf().getSerialNumber()).isNotEqualTo(before);
    }

    @Test
    void remainingLifetimeIsComputedFromTheClockAtScrape() {
        storeValid(T0);
        source().start();
        assertThat(registry.get("fleet.identity.certificate.remaining").gauge().value()).isEqualTo(DAY.toSeconds());

        clock.advance(Duration.ofHours(1));

        assertThat(registry.get("fleet.identity.certificate.remaining").gauge().value())
                .isEqualTo(DAY.minus(Duration.ofHours(1)).toSeconds());
    }

    @Test
    void closeStopsRenewal() {
        storeValid(T0);
        RenewingWorkloadIdentitySource source = source();
        source.start();
        source.close();

        runUntil(T0.plus(Duration.ofHours(17)));

        assertThat(authority.calls).isEmpty();
    }

    private RenewingWorkloadIdentitySource source() {
        return source(RenewalScheduleTest.fixed(0.0));
    }

    private RenewingWorkloadIdentitySource source(java.util.random.RandomGenerator random) {
        return new RenewingWorkloadIdentitySource(store, id("user"), authority, new WorkloadIdentityValidator(), clock,
                scheduler, random, new IdentityMetrics(registry, clock), rootSha256());
    }

    /** 根证书 DER 的 SHA-256，即配置项 {@code fleet.security.identity.bundle.sha256} 的值。 */
    private String rootSha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pki.root().getEncoded()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void storeValid(Instant notBefore) {
        TestPki.IssuedIdentity issued = pki.issue("user", notBefore, notBefore.plus(DAY));
        store.store(new WorkloadIdentity(id("user"), issued.chain(), issued.privateKey(), List.of(pki.root())));
    }

    /** 每分钟一拍，直到 {@code target}。 */
    private void runUntil(Instant target) {
        while (clock.instant().isBefore(target)) {
            clock.advance(Duration.ofMinutes(1));
            scheduler.tick();
        }
    }

    private List<ILoggingEvent> events(Level level) {
        return logs.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    private double counter(String method, String result) {
        var counter = registry.find("fleet.identity.renewals").tags("method", method, "result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static SpiffeId id(String service) {
        return SpiffeId.forService("github-dev", service);
    }

    /** 假签发方：用 TestPki 按身份来源给的新密钥出证，可设失败次数、签错身份、没有 AppRole 凭据。 */
    private final class FakeAuthority implements CertificateAuthorityClient {

        private final List<String> calls = new ArrayList<>();

        private final List<Instant> callTimes = new ArrayList<>();

        private int failuresLeft;

        private int linkageErrorsLeft;

        private int fatalErrorsLeft;

        private boolean noCredential;

        private String issueFor = "user";

        private String bootstrapMethod = "approle";

        @Override
        public String bootstrapMethod() {
            return bootstrapMethod;
        }

        @Override
        public WorkloadIdentity renew(WorkloadIdentity current, KeyPair next) {
            return issue("renew", next);
        }

        @Override
        public WorkloadIdentity bootstrap(KeyPair next) {
            if (noCredential) {
                calls.add("bootstrap");
                throw new CertificateAuthorityException(NO_BOOTSTRAP_CREDENTIAL, "私有目录里没有 AppRole 凭据");
            }
            return issue("bootstrap", next);
        }

        private WorkloadIdentity issue(String kind, KeyPair next) {
            calls.add(kind);
            callTimes.add(clock.instant());
            if (linkageErrorsLeft > 0) {
                linkageErrorsLeft--;
                throw new NoSuchMethodError("依赖版本偏差");
            }
            if (fatalErrorsLeft > 0) {
                fatalErrorsLeft--;
                throw new OutOfMemoryError("probe");
            }
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new CertificateAuthorityException(UNREACHABLE, "OpenBao 不可达");
            }
            TestPki.IssuedIdentity issued = pki.issue(issueFor, next, clock.instant(), clock.instant().plus(DAY));
            return new WorkloadIdentity(id("user"), issued.chain(), next.getPrivate(), List.of(pki.root()));
        }
    }
}
