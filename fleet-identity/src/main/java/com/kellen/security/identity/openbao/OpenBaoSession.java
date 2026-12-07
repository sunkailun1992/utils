package com.kellen.security.identity.openbao;

import com.kellen.security.identity.WorkloadIdentity;
import com.kellen.security.identity.WorkloadIdentitySource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.vault.authentication.ClientCertificateAuthentication;
import org.springframework.vault.authentication.ClientCertificateAuthenticationOptions;
import org.springframework.vault.authentication.LifecycleAwareSessionManager;
import org.springframework.vault.authentication.event.AfterLoginEvent;
import org.springframework.vault.authentication.event.AfterLoginTokenRenewedEvent;
import org.springframework.vault.authentication.event.AuthenticationEvent;
import org.springframework.vault.client.VaultClients;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.web.client.RestOperations;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 连 OpenBao 的长期会话（设计第三期，计划取舍 4）。只在本包内用：Spring Vault 的类型不进公开签名。
 *
 * <ul>
 *   <li>以证书认证登录指定角色。令牌由 Spring Vault 的 {@link LifecycleAwareSessionManager} 管：到期前续期，续不上就丢掉、
 *       下一次用到时重新登录。构造时先登录一次；失败只记 WARN，第一次用到时再登录（OpenBao 不是启动的硬依赖，
 *       与身份续期一致；Transit 不可用时调用方回 503）。</li>
 *   <li>证书更换后，用新身份重建连 OpenBao 的客户端与会话管理器并登录；登录成功才替换，然后吊销旧令牌、关闭旧客户端。
 *       不在原客户端里换密钥管理器：连接池里的旧连接握手时出示的仍是旧证书。</li>
 *   <li>新证书登录失败时保留原会话、记 WARN，下一次换证或原令牌下一次续期（或重新登录）成功时再试，旧证书到期前总能换过去。</li>
 *   <li>重新登录排在调度器上执行，不占用身份续期线程。</li>
 * </ul>
 */
final class OpenBaoSession implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OpenBaoSession.class);

    private final OpenBaoSettings settings;

    private final String role;

    private final TaskScheduler scheduler;

    /** 串行化“换会话”与关闭。 */
    private final Object lock = new Object();

    /** 等着换上的新身份：换证后登录还没成功时不为空。 */
    private final AtomicReference<WorkloadIdentity> pending = new AtomicReference<>();

    private final AutoCloseable subscription;

    private volatile Connection current;

    private volatile boolean closed;

    /**
     * 用当前证书登录，并订阅换证事件。
     *
     * @param settings  连接参数（地址、证书认证挂载点、服务器身份、超时）
     * @param source    身份来源
     * @param role      证书认证的角色名，例如 {@code user-tts}
     * @param scheduler 令牌续期与重新登录用的调度器
     */
    OpenBaoSession(OpenBaoSettings settings, WorkloadIdentitySource source, String role, TaskScheduler scheduler) {
        this.settings = settings;
        this.role = role;
        this.scheduler = scheduler;
        this.current = connect(source.current());
        try {
            current.sessions().getSessionToken();
        } catch (RuntimeException e) {
            log.warn("以证书认证登录 OpenBao（角色 {}）失败，第一次用到 Transit 时再登录：{}", role, e.getMessage());
        }
        this.subscription = source.subscribe(this::rotated);
    }

    /**
     * 当前会话的操作入口：总是返回当前那一份，换证成功后是新的一份。
     *
     * @return 带当前令牌的 Vault 操作
     */
    VaultOperations operations() {
        return current.template();
    }

    @Override
    public void close() {
        Connection last;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            pending.set(null);
            last = current;
        }
        try {
            subscription.close();
        } catch (Exception e) {
            log.debug("取消换证订阅失败：{}", e.getMessage());
        }
        last.close();
    }

    private void rotated(WorkloadIdentity next) {
        if (closed) {
            return;
        }
        pending.set(next);
        scheduleSwitch();
    }

    /** 原令牌续期或重新登录成功时，如果还有等着换上的新证书，就再试一次。 */
    private void onAuthenticationEvent(Connection connection, AuthenticationEvent event) {
        if ((event instanceof AfterLoginTokenRenewedEvent || event instanceof AfterLoginEvent)
                && connection == current && pending.get() != null && !closed) {
            scheduleSwitch();
        }
    }

    private void scheduleSwitch() {
        try {
            scheduler.schedule(this::switchToPending, Instant.now());
        } catch (RuntimeException e) {
            // 关闭过程中调度器已停：不再换
            log.debug("调度器已停，不再用新证书重新登录 OpenBao：{}", e.getMessage());
        }
    }

    private void switchToPending() {
        synchronized (lock) {
            WorkloadIdentity next = pending.get();
            if (closed || next == null) {
                return;
            }
            Connection candidate = connect(next);
            try {
                candidate.sessions().getSessionToken();
            } catch (RuntimeException e) {
                candidate.discard();
                log.warn("证书已更换，用新证书登录 OpenBao（角色 {}）失败，继续用原来的会话，下一次换证或令牌续期时再试：{}",
                        role, e.getMessage());
                return;
            }
            Connection previous = current;
            current = candidate;
            pending.compareAndSet(next, null);
            previous.close();
            log.info("证书已更换，已用新证书重新登录 OpenBao（角色 {}）", role);
        }
    }

    private Connection connect(WorkloadIdentity identity) {
        HttpComponentsClientHttpRequestFactory factory = OpenBaoTlsClients.forCertificateLogin(settings, identity);
        VaultEndpoint endpoint = VaultEndpoint.from(settings.uri());
        RestOperations rest = VaultClients.createRestTemplate(endpoint, factory);
        ClientCertificateAuthentication login = new ClientCertificateAuthentication(ClientCertificateAuthenticationOptions.builder()
                .path(settings.certAuthMount()).role(role).build(), rest);
        LifecycleAwareSessionManager sessions = new LifecycleAwareSessionManager(login, scheduler, rest);
        Connection connection = new Connection(factory, sessions, new VaultTemplate(endpoint, factory, sessions));
        sessions.addAuthenticationListener(event -> onAuthenticationEvent(connection, event));
        return connection;
    }

    /**
     * 一份连接：绑定一张证书的 HTTP 客户端、会话管理器与操作模板。
     */
    private record Connection(HttpComponentsClientHttpRequestFactory factory, LifecycleAwareSessionManager sessions,
                              VaultTemplate template) {

        /** 吊销令牌（revoke-self），再关客户端。 */
        void close() {
            try {
                sessions.destroy();
            } catch (RuntimeException e) {
                log.debug("吊销 OpenBao 令牌失败，令牌将自行过期：{}", e.getMessage());
            }
            discard();
        }

        /** 登录失败、没有令牌可吊销时，只关客户端。 */
        void discard() {
            try {
                factory.destroy();
            } catch (Exception e) {
                log.debug("关闭连 OpenBao 的 HTTP 客户端失败：{}", e.getMessage());
            }
        }
    }
}
