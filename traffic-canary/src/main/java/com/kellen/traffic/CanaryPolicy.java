package com.kellen.traffic;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * 灰度的唯一判断处：谁走灰度、下一跳去哪、递来的凭据认不认。网关、内部 HTTP、Dubbo 与消息都问它，规则只有一份。
 *
 * <p>请求在入口核对一次凭据，之后信任 {@link CanaryContext} 到请求结束；每往下一跳都给目标服务现签一张新凭据，
 * 所以多轮对话这样的长请求不会因为凭据到期在半路被拒。</p>
 */
public final class CanaryPolicy {

    /** 凭据的有效期：上限 60 秒，留 15 秒给两台机器的时钟偏差。 */
    static final Duration GRANT_LIFETIME = Duration.ofSeconds(45);

    private final Clock clock;

    private volatile CanaryRules rules;

    /**
     * 按系统时钟构造。
     *
     * @param rules 初始规则
     */
    public CanaryPolicy(CanaryRules rules) {
        this(rules, Clock.systemUTC());
    }

    /**
     * 按给定时钟构造。
     *
     * @param rules 初始规则
     * @param clock 签发与核对凭据用的时钟
     */
    public CanaryPolicy(CanaryRules rules, Clock clock) {
        this.rules = Objects.requireNonNull(rules, "rules");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 当前生效的规则。
     *
     * @return 不可变快照
     */
    public CanaryRules rules() {
        return rules;
    }

    /**
     * 换上新规则，之后的判断都按它。
     *
     * @param next 新规则
     */
    public void apply(CanaryRules next) {
        this.rules = Objects.requireNonNull(next, "next");
    }

    /**
     * 这个登录用户走不走灰度：名单里的走；其余按用户编号固定分到 0–99，小于比例的走。一个服务都没有灰度实例时谁也不走。
     *
     * @param loginName 登录名，没登录为 null
     * @param subject   用户编号（令牌的 {@code sub}），没登录为 null
     * @return 走灰度为 true
     */
    public boolean selects(String loginName, String subject) {
        CanaryRules current = rules;
        if (!current.enabled() || current.services().isEmpty()) {
            return false;
        }
        if (loginName != null && current.users().contains(CanaryRules.normalizeLogin(loginName))) {
            return true;
        }
        return subject != null && !subject.isBlank() && bucket(subject) < current.percent();
    }

    /**
     * 当前线程上的请求调用这个服务时的去向。
     *
     * @param service 目标服务名
     * @return 去向
     */
    public CanaryRoute route(String service) {
        return route(service, CanaryContext.get());
    }

    /**
     * 带着给定灰度上下文调用这个服务时的去向。
     *
     * @param service 目标服务名
     * @param canary  灰度上下文；普通请求为 null
     * @return 去向；灰度请求总带一张签给目标服务的凭据，目标没有灰度实例时去正常实例
     */
    public CanaryRoute route(String service, CanaryContext.Snapshot canary) {
        CanaryRules current = rules;
        if (canary == null || current.signingKey().isEmpty() || current.tag().isEmpty()) {
            return CanaryRoute.normal(service);
        }
        String token = CanaryGrant.issue(service, current.tag(), clock.instant().plus(GRANT_LIFETIME), current.signingKey());
        return new CanaryRoute(service, current.hasCanary(service) ? current.tag() : null, token);
    }

    /**
     * 核对递来的凭据：签名对、没过期、签给本服务、标签是当前标签。
     *
     * @param token 凭据
     * @return 核对通过的灰度上下文；不通过为 null
     */
    public CanaryContext.Snapshot verify(String token) {
        CanaryRules current = rules;
        CanaryGrant grant = CanaryGrant.verify(token, current.signingKey(), clock.instant());
        return grant != null && grant.service().equals(current.service()) && grant.tag().equals(current.tag())
                ? new CanaryContext.Snapshot(grant.tag()) : null;
    }

    /**
     * 本实例自己发起的活（取公钥、后台任务）用的灰度上下文。
     *
     * @return 灰度实例返回自己的标签；正常实例返回 null
     */
    public CanaryContext.Snapshot ownLane() {
        CanaryRules current = rules;
        return current.instance() ? new CanaryContext.Snapshot(current.tag()) : null;
    }

    /** 同一个编号永远落在同一格，比例调大时原来在灰度的人还在灰度。 */
    private static int bucket(String subject) {
        CRC32 crc = new CRC32();
        crc.update(subject.getBytes(StandardCharsets.UTF_8));
        return (int) (crc.getValue() % 100);
    }
}
