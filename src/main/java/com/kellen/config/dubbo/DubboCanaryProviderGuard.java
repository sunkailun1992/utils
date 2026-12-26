package com.kellen.config.dubbo;

import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;

/**
 * 发出请求之前核对所选实例的标签与 {@link DubboCanaryClusterFilter} 定下的去向一致：灰度请求只能落在同标签的灰度实例，
 * 去正常实例的（普通请求，或目标没有灰度实例的灰度请求）只能落在没有标签的实例。直连引用没有标签路由，动态路由规则也可能改写选择，
 * 所以每次尝试都再看一眼。
 */
@Activate(group = CommonConstants.CONSUMER, order = 0)
public class DubboCanaryProviderGuard implements Filter {

    /**
     * 不一致时的异常消息。
     */
    static final String MISMATCH = "Selected Dubbo provider does not match the canary route";

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        if (!(invocation.get(DubboCanaryClusterFilter.ROUTING_ATTEMPT)
                instanceof DubboCanaryClusterFilter.RoutingAttempt attempt)) {
            return invoker.invoke(invocation);
        }
        String selected = invoker.getUrl().getParameter(CommonConstants.TAG_KEY);
        boolean matches = attempt.tag == null ? StringUtils.isBlank(selected) : attempt.tag.equals(selected);
        if (!matches) {
            attempt.rejected = true;
            LocalRejection.mark(invocation);
            throw new RpcException(MISMATCH);
        }
        attempt.record("selected");
        return invoker.invoke(invocation);
    }
}
