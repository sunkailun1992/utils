package com.kellen.config.dubbo.tls;

import org.apache.dubbo.common.stream.StreamObserver;

/**
 * 流式调用的测试接口：Triple 把最后一个参数是 {@link StreamObserver}、返回 {@code void} 的方法当作服务端流；唯一参数与返回值都是
 * {@link StreamObserver} 的方法当作双向流。反射定义的接口没有客户端流（{@code ReflectionMethodDescriptor} 只认一元、服务端流与
 * 双向流），客户端流只出现在 IDL 生成的存根里，调用端与双向流走同一段代码（{@code TripleInvoker#invokeBiOrClientStream}）。
 */
public interface StreamingProbeService {

    /**
     * @param key       请求
     * @param responses 响应流
     */
    void watch(String key, StreamObserver<String> responses);

    /**
     * @param responses 响应流
     * @return 请求流
     */
    StreamObserver<String> chat(StreamObserver<String> responses);
}
