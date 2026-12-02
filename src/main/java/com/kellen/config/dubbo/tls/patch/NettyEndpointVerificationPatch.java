package com.kellen.config.dubbo.tls.patch;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.util.ReferenceCountUtil;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * 过渡补丁 1：关掉 Netty 的默认主机名校验。
 *
 * <p>上游问题：apache/dubbo#16589。Netty 4.2 起客户端缺省按主机名校验服务器证书，Dubbo 3.3.7 的 Triple 消费端连的是实例地址、
 * 又不能为每个引用配期望的服务器名，开 TLS 就握手失败。修复 #16590 已合入 3.3 分支，未发版。
 *
 * <p>删除条件：升到含 #16590 的 Dubbo（预计 3.3.8）。
 *
 * <p>代价：整个 JVM 里 Netty 的缺省都不校验主机名，由消费方建流前的服务身份核对顶上；reactor-netty 与 JDK 的 HTTP 客户端
 * 仍然各自校验，守护测试钉住这一点。属性必须在任何 Netty {@code SslContext} 加载之前设置，设完立即自检。
 */
public final class NettyEndpointVerificationPatch {

    /**
     * Netty 读取的系统属性。
     */
    public static final String PROPERTY = "io.netty.handler.ssl.defaultEndpointVerificationAlgorithm";

    private static final String NONE = "NONE";

    private NettyEndpointVerificationPatch() {
    }

    /**
     * 属性没设置就设为 {@code NONE}；已设置成别的值就拒绝启动。
     *
     * @param system 系统属性
     * @throws IllegalStateException 属性已被设成别的值
     */
    public static void apply(Properties system) {
        String current = system.getProperty(PROPERTY);
        if (current == null) {
            system.setProperty(PROPERTY, NONE);
            return;
        }
        if (!NONE.equalsIgnoreCase(current)) {
            throw new IllegalStateException(PROPERTY + " 已被设为 " + current + "，与服务间调用的 TLS 补丁冲突");
        }
    }

    /**
     * 自检：Netty 客户端引擎的端点识别算法必须为空。
     *
     * @param probe 返回 Netty 客户端 {@code SSLEngine} 的端点识别算法
     * @throws IllegalStateException 不为空，说明 Netty SslContext 在补丁之前已加载
     */
    public static void selfCheck(Supplier<String> probe) {
        String algorithm = probe.get();
        if (algorithm != null && !algorithm.isEmpty()) {
            throw new IllegalStateException("Netty SslContext 在补丁之前已加载，默认主机名校验仍是 " + algorithm
                    + "；补丁 1 必须在任何 Netty SslContext 加载之前生效");
        }
    }

    /**
     * 新建一个 Netty 客户端引擎，读它的端点识别算法。
     *
     * @return 端点识别算法；补丁生效时为空
     */
    public static String probeNetty() {
        try {
            SslContext context = SslContextBuilder.forClient().build();
            SSLEngine engine = context.newEngine(ByteBufAllocator.DEFAULT);
            try {
                return engine.getSSLParameters().getEndpointIdentificationAlgorithm();
            } finally {
                ReferenceCountUtil.release(engine);
                ReferenceCountUtil.release(context);
            }
        } catch (SSLException e) {
            throw new IllegalStateException("无法建立 Netty 客户端 SslContext", e);
        }
    }
}
