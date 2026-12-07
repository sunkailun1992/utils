package com.kellen.security.txn;

import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 用户上下文模式（键 {@value #KEY}，设计第三期“用户上下文模式”）：off、permissive、strict 都能实时互切（取舍 11）。
 *
 * <p>不是 off 时，同一次配置快照里 RPC 与 HTTP 的实际模式都必须是 strict：每次刷新都从同一份 {@link Environment} 读三个模式，
 * RPC 与 HTTP 的实际模式各自按 {@link SecurityMode#effective}（启动时模式取 {@link SecurityStartupModes#of}，没记过按 off 算）合成。
 * 不满足时这次不采纳、保持原值（比退回 off 更严）并记 ERROR；启动时不满足就启动失败，由 {@link UserContextModeFailureAnalyzer}
 * 写明三个模式。刷新方式同 {@code RpcSecurityPolicySource}：读一份不可变的值，校验通过才整份替换。</p>
 */
public final class UserContextModes {

    /** 用户上下文模式的键。 */
    public static final String KEY = "fleet.security.user-context.mode";

    /** 服务间调用模式的键。 */
    static final String RPC_KEY = "fleet.security.rpc.mode";

    /** 内部 HTTP 模式的键。 */
    static final String HTTP_KEY = "fleet.security.http.mode";

    /** 服务间调用的链路名（{@code FleetRpcSecurityEnvironmentPostProcessor} 记启动模式用的名字）。 */
    private static final String RPC_LINK = "rpc";

    private static final Logger log = LoggerFactory.getLogger(UserContextModes.class);

    private final AtomicReference<SecurityMode> current;

    /**
     * 读启动时的配置。
     *
     * @param environment 环境
     * @throws UserContextModeException 有模式认不出，或用户上下文模式不是 off 而 RPC、HTTP 的实际模式不都是 strict
     */
    public UserContextModes(Environment environment) {
        Snapshot snapshot = Snapshot.read(environment);
        if (!snapshot.acceptable()) {
            throw UserContextModeException.transportNotStrict(snapshot.userContext(), snapshot.rpc(), snapshot.http());
        }
        this.current = new AtomicReference<>(snapshot.userContext());
    }

    /**
     * 当前采纳的用户上下文模式。
     *
     * @return 当前的用户上下文模式
     */
    public SecurityMode current() {
        return current.get();
    }

    /**
     * 配置刷新后重读三个模式。
     *
     * @param environment 环境（同一份快照）
     * @return 是否采纳；不采纳时保持原值并记 ERROR（不带配置值）
     */
    public boolean refresh(Environment environment) {
        Snapshot snapshot;
        try {
            snapshot = Snapshot.read(environment);
        } catch (UserContextModeException e) {
            log.error("安全模式的推送里 {} 的值认不出，用户上下文模式不变", e.key());
            return false;
        }
        if (!snapshot.acceptable()) {
            log.error("用户上下文模式不是 off 时，同一次配置里 RPC 与 HTTP 的实际模式都必须是 strict（{} 不是）；这次推送不采纳，用户上下文模式不变",
                    String.join("、", snapshot.notStrict()));
            return false;
        }
        SecurityMode previous = current.getAndSet(snapshot.userContext());
        if (previous != snapshot.userContext()) {
            log.info("用户上下文模式已切换：{} → {}", previous, snapshot.userContext());
        }
        return true;
    }

    /**
     * 同一份环境里的三个模式。
     *
     * @param userContext 用户上下文模式
     * @param rpc         RPC 的实际模式
     * @param http        HTTP 的实际模式
     */
    record Snapshot(SecurityMode userContext, SecurityMode rpc, SecurityMode http) {

        static Snapshot read(Environment environment) {
            SecurityMode userContext = parse(environment, KEY);
            SecurityMode rpc = SecurityMode.effective(SecurityStartupModes.of(RPC_LINK).orElse(SecurityMode.OFF),
                    parse(environment, RPC_KEY));
            SecurityMode http = SecurityMode.effective(SecurityStartupModes.of(HttpAccessPolicy.LINK).orElse(SecurityMode.OFF),
                    parse(environment, HTTP_KEY));
            return new Snapshot(userContext, rpc, http);
        }

        boolean acceptable() {
            return userContext == SecurityMode.OFF || rpc == SecurityMode.STRICT && http == SecurityMode.STRICT;
        }

        List<String> notStrict() {
            List<String> links = new ArrayList<>();
            if (rpc != SecurityMode.STRICT) {
                links.add("RPC");
            }
            if (http != SecurityMode.STRICT) {
                links.add("HTTP");
            }
            return links;
        }

        private static SecurityMode parse(Environment environment, String key) {
            try {
                return SecurityMode.parse(environment.getProperty(key));
            } catch (IllegalArgumentException e) {
                throw UserContextModeException.unreadable(key);
            }
        }
    }
}
