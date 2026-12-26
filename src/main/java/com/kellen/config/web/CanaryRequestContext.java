package com.kellen.config.web;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.TrafficGovernanceProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * HTTP 请求的灰度凭据核对与流量治理上下文。
 *
 * <p>{@link ReqInterceptor}（认证之后，负责拒绝）与 {@link CanaryGrantBindingFilter}（认证之前，只写入）共用这一套规则，
 * 避免两份实现各自演变。</p>
 *
 * @author 孙凯伦
 */
final class CanaryRequestContext {

    /** 请求属性：入口核对的结果。异步派发还是同一个请求，那时凭据多半已经过期，不再核对一次。 */
    private static final String CHECK_ATTRIBUTE = CanaryRequestContext.class.getName() + ".CHECK";

    private CanaryRequestContext() {
    }

    /**
     * 灰度凭据的核对结果。
     *
     * @param accepted 请求能否继续：没带凭据时正常实例收、灰度实例不收；带了凭据时只有有效才能继续
     * @param snapshot 有效凭据的灰度上下文；没带或无效时为 null
     */
    record Check(boolean accepted, CanaryContext.Snapshot snapshot) {
    }

    /**
     * 核对请求带的灰度凭据：恰好一个凭据头，签名、有效期、服务名与标签都对得上。每个请求只核对一次，之后取第一次的结果。
     *
     * @param request 当前 HTTP 请求
     * @param policy  灰度规则
     * @return 核对结果
     */
    static Check check(HttpServletRequest request, CanaryPolicy policy) {
        if (request.getAttribute(CHECK_ATTRIBUTE) instanceof Check known) {
            return known;
        }
        Check check = verify(request, policy);
        request.setAttribute(CHECK_ATTRIBUTE, check);
        return check;
    }

    private static Check verify(HttpServletRequest request, CanaryPolicy policy) {
        var tokens = Collections.list(request.getHeaders(CanaryGrant.HEADER));
        if (tokens.isEmpty()) {
            return new Check(!policy.rules().instance(), null);
        }
        CanaryContext.Snapshot canary = tokens.size() == 1 ? policy.verify(tokens.get(0)) : null;
        return new Check(canary != null, canary);
    }

    /**
     * 按请求头生成流量治理上下文：发布版本、泳道按允许的字符模式清洗，灰度标签取自当前 {@link CanaryContext}，
     * 权重按配置决定是否接收。
     *
     * @param request    当前 HTTP 请求
     * @param properties 流量治理配置
     * @return 流量治理上下文快照；未开启流量治理时为 null
     */
    static TrafficGovernanceContext.Snapshot trafficSnapshot(HttpServletRequest request, TrafficGovernanceProperties properties) {
        if (properties == null || !properties.isEnabled()) {
            return null; // 未开启流量治理时不读取治理请求头。
        }
        TrafficGovernanceProperties.Request config = properties.getRequest();
        String releaseVersion = sanitize(firstNotBlank(request.getHeader(config.getReleaseVersionHeader()), config.getDefaultReleaseVersion()), config);
        String lane = sanitize(firstNotBlank(request.getHeader(config.getLaneHeader()), config.getDefaultLane()), config);
        var canary = CanaryContext.get();
        String canaryTag = canary == null ? null : canary.tag();
        Integer canaryWeight = null;
        if (config.isAllowClientWeightHeader()) {
            canaryWeight = parseWeight(request.getHeader(config.getCanaryWeightHeader()));
        }
        return new TrafficGovernanceContext.Snapshot(releaseVersion, lane, canaryTag, canaryWeight);
    }

    /**
     * 过滤治理字段，避免异常值进入后续 RPC。
     *
     * @param value  原始值
     * @param config 请求侧治理配置
     * @return 合法值，非法时返回 null
     */
    private static String sanitize(String value, TrafficGovernanceProperties.Request config) {
        String normalized = StringUtils.trimToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            return Pattern.matches(config.getAllowedValuePattern(), normalized) ? normalized : null;
        } catch (PatternSyntaxException ex) {
            return null; // 配置错误时保守丢弃治理字段，不把未校验值透传到 RPC。
        }
    }

    /**
     * 解析受控权重。
     *
     * @param raw 原始权重
     * @return 0 到 100 之间的权重，非法时返回 null
     */
    private static Integer parseWeight(String raw) {
        String normalized = StringUtils.trimToNull(raw);
        if (normalized == null || !StringUtils.isNumeric(normalized)) {
            return null;
        }
        int weight = Integer.parseInt(normalized);
        return weight >= 0 && weight <= 100 ? weight : null;
    }

    /**
     * 返回第一个非空字符串。
     *
     * @param first  第一个候选值
     * @param second 第二个候选值
     * @return 第一个非空字符串
     */
    private static String firstNotBlank(String first, String second) {
        return StringUtils.isNotBlank(first) ? first : second;
    }
}
