package com.kellen.security.identity;

import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.util.function.Consumer;

/**
 * 身份来源：给出当前服务身份，证书更换时通知订阅方。Dubbo 与 HTTP 的服务端、客户端都从这里取证书，以后换成 SPIRE 只换这一层。
 */
public interface WorkloadIdentitySource {

    /**
     * 当前身份。
     *
     * @return 当前身份
     */
    WorkloadIdentity current();

    /**
     * 订阅“证书已更换”。回调在文件替换之后执行。
     *
     * @param listener 回调，参数是新身份
     * @return 关闭即取消订阅
     */
    AutoCloseable subscribe(Consumer<WorkloadIdentity> listener);

    /**
     * 每次握手取当前证书的密钥管理器。
     *
     * @return 密钥管理器
     */
    X509ExtendedKeyManager keyManager();

    /**
     * 每次握手取当前信任包的信任管理器。
     *
     * @return 信任管理器
     */
    X509ExtendedTrustManager trustManager();
}
