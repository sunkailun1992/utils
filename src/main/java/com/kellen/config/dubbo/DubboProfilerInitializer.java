package com.kellen.config.dubbo;

import org.apache.dubbo.common.profiler.ProfilerSwitch;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ScopeModelInitializer;

/**
 * 关掉 Dubbo 的简单采样（官方文档叫“请求耗时采样”，对应 QoS 命令 {@code disableSimpleProfiler}）。
 *
 * <p>Dubbo 3.3.7 默认开启简单采样：调用用时超过超时的 75%（{@code ProfilerSwitch#getWarnPercent}）时，消费端
 * {@code InvocationUtil}（日志器 {@code InvokerInvocationHandler}）与提供方 {@code ProfilerServerFilter} 把调用的全部附件原样写进
 * WARN。附件里有事务令牌与灰度授权，而设计要求事务令牌只放在本请求的内存里、不进日志（第三期验收第 10 条）。任务 18 第 3 步在
 * permissive 下实际查到一次：切换后第一次调用连同第一次申请令牌用时超过阈值，令牌整段进了 message 的日志。</p>
 *
 * <p>开关是 JVM 里的静态量，没有配置项；服务群的 {@code dubbo.application.qos-enable} 为 {@code false}，运行中也没有途径再打开。
 * Dubbo 建框架模型时调用本类（{@code FrameworkModel#initialize}），先于导出服务和第一次调用。关掉简单采样，详细采样也随之失效；
 * 调用、超时与重试照旧，只是不再打这条 WARN，慢调用改看链路追踪与指标。</p>
 */
public class DubboProfilerInitializer implements ScopeModelInitializer {

    @Override
    public void initializeFrameworkModel(FrameworkModel frameworkModel) {
        ProfilerSwitch.disableSimpleProfiler();
    }
}
