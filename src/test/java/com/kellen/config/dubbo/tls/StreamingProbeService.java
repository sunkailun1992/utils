package com.kellen.config.dubbo.tls;

import org.apache.dubbo.common.stream.StreamObserver;

/**
 * 服务端流调用的测试接口：Triple 把最后一个参数是 {@link StreamObserver}、返回 {@code void} 的方法当作服务端流。
 */
public interface StreamingProbeService {

    /**
     * @param key       请求
     * @param responses 响应流
     */
    void watch(String key, StreamObserver<String> responses);
}
