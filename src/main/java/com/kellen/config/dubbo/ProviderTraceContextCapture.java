package com.kellen.config.dubbo;

import io.opentelemetry.context.Context;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;

/**
 * Dubbo 提供方过滤器：在服务端 span 里记下当前的链路上下文，留给 {@link ProviderExceptionFilter} 记日志时恢复。
 *
 * <p>服务群的服务端 span 由 OTel Java agent 的 Dubbo 过滤器开。服务群锁定的 2.33.1 里它是
 * {@code @Activate(group = "provider", order = -1)}，在出口整形（{@code -200_000}）里面：只在调用里层时把 span 设为当前上下文，里层一返回
 * 就关掉作用域、结束 span。整形在那之后才记日志，而 agent 在记日志的那一刻取当前上下文写 trace_id、span_id，取到的已不是这个 span。
 * Dubbo 自带的链路观测过滤器在 Micrometer 1.17.3 上不生效（它要的 {@code NoopObservationRegistry} 不存在），服务端 span 只有 agent 这一个。</p>
 *
 * <p>顺序 {@code 0}，原 {@code ExceptionFilter} 的位置：在 agent 的过滤器里面，在 utils 的事务令牌（{@code 100}）等里层过滤器外面。
 * 把当前的 {@link Context} 存进这次调用的属性（只在本进程，不随调用发出），整形记日志时临时设为当前上下文、记完恢复，做法同
 * {@code TraceContextTaskDecorator} 跨线程带上下文。span 结束后它的 trace_id、span_id 照样有效。没挂 agent 时存的是空上下文，日志照旧。
 * 升级 agent 时核对它的服务端过滤器顺序仍小于 {@code 0}。</p>
 *
 * @author 孙凯伦
 */
@Activate(group = CommonConstants.PROVIDER, order = 0)
public class ProviderTraceContextCapture implements Filter {

    /** 存上下文用的调用属性名。 */
    static final String ATTRIBUTE = ProviderTraceContextCapture.class.getName();

    /**
     * 由 Dubbo 扩展加载器创建，每个模块一个实例。
     */
    public ProviderTraceContextCapture() {
    }

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        invocation.put(ATTRIBUTE, Context.current());
        return invoker.invoke(invocation);
    }

    /**
     * @param invocation 这次调用
     * @return 记下的上下文；调用没走到本过滤器（异常在 span 外抛出）时为 {@code null}
     */
    static Context captured(Invocation invocation) {
        return invocation.get(ATTRIBUTE) instanceof Context context ? context : null;
    }
}
