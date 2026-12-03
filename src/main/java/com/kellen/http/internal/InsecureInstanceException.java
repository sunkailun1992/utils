package com.kellen.http.internal;

/**
 * TLS 模式下负载均衡选中的实例没有声明 TLS（重建的地址不是 https），请求没有发出（终审 C1）。
 * 不退回明文：注册中心的 secure 元数据只可能导致拒绝，不可能导致降级。
 */
public class InsecureInstanceException extends RuntimeException {

    /**
     * @param service 目标服务名
     */
    public InsecureInstanceException(String service) {
        super("内部 HTTP 走 TLS，但 " + service + " 选中的实例没有声明 TLS（注册中心没有 secure 元数据），不退回明文，请求没有发出");
    }
}
