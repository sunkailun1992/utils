package com.kellen.config.dubbo.tls.patch;

import io.micrometer.core.instrument.Metrics;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionManager;
import org.apache.dubbo.remoting.api.connection.MultiplexProtocolConnectionManager;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 过渡补丁 3：消费端换证书后，新建的连接出示新证书。Dubbo 3.3.7 的消费端连接客户端只在建立时读一次证书：
 * {@code NettyConnectionClient#initBootstrap} 用当时的证书建好 SslContext，之后断线重连也一直出示它，旧证书过期后重连会被提供方
 * 拒绝。换证书后对每个连接客户端反射调 {@code initBootstrap}，重新向 CertProvider 取证书建 SslContext，此后新建的连接（包括
 * Dubbo 断线后的重连）出示新证书。
 *
 * <p>已建立的连接不动：保留握手时的 TLS 会话，进行中的请求与其余调用都不受影响。与上游 Dubbo 3.3 分支的做法一致（PR 16640：新连接
 * 用最新证书，已建立的连接保留原 TLS 会话）；gRPC Java 的 AdvancedTlsX509KeyManager 也是握手时取当前证书。证书有效期只在 TLS 握手时核对，提供方与消费方的逐次
 * 核对只看对端身份，旧证书过期后已建立的连接照常可用。</p>
 *
 * <p>{@code initBootstrap} 顺带换掉 {@code channelInitializedPromiseRef}，与 Dubbo 并发的断线重连会因此失败一次；刷新时保住原来的
 * 引用（见 {@code rebuild}），失败窗口缩到 {@code initBootstrap} 执行的几毫秒（第一句换字段、建完 SslContext 才返回），关不死。</p>
 *
 * <p>删除条件：升级到包含上游 PR 16640 的 Dubbo（预计 3.3.8，届时每条新连接按当时的证书取 SslContext）。守护测试
 * ConsumerSslContextRefreshPatchGuardTest 钉住所依赖的内部结构，上游修好后其中“不刷新时重连仍出示原证书”的用例会失败，提醒删除。</p>
 */
public final class ConsumerSslContextRefreshPatch {

    static final String METRIC = "fleet.rpc.identity.consumer.refreshes";

    private static final String PROMISE_FIELD = "channelInitializedPromiseRef";

    private static final Logger log = LoggerFactory.getLogger(ConsumerSslContextRefreshPatch.class);

    private ConsumerSslContextRefreshPatch() {
    }

    /**
     * 刷新这些框架里的全部消费端连接客户端。
     *
     * @param frameworks 框架，通常是 {@link FrameworkModel#getAllInstances()}；已销毁的跳过
     * @return SslContext 重建成功的连接客户端数
     */
    public static int refreshAll(Collection<FrameworkModel> frameworks) {
        int refreshed = 0;
        for (FrameworkModel framework : frameworks) {
            if (framework.isDestroyed()) {
                continue;
            }
            List<AbstractConnectionClient> clients = new ArrayList<>();
            framework.getExtensionLoader(ConnectionManager.class).getExtension(MultiplexProtocolConnectionManager.NAME)
                    .forEachConnection(clients::add);
            refreshed += refresh(clients);
        }
        return refreshed;
    }

    /**
     * 逐个重建 SslContext；一个失败记 WARN、计一次失败，不中断其余。
     *
     * @param clients 连接客户端
     * @return 重建成功的个数
     */
    static int refresh(List<AbstractConnectionClient> clients) {
        int refreshed = 0;
        for (AbstractConnectionClient client : clients) {
            try {
                rebuild(client);
                count("success");
                refreshed++;
            } catch (Exception failure) {
                count("failure");
                log.warn("消费端换证书：连接 {} 重建 SslContext 失败，之后的重连仍出示旧证书", client.getConnectAddress(), failure);
            }
        }
        return refreshed;
    }

    /**
     * 反射调 {@code initBootstrap} 重建 SslContext，并保住进行中的重连。
     *
     * <p>{@code initBootstrap} 会把 {@code channelInitializedPromiseRef} 换成新的空引用；Dubbo 断线重连不拿连接锁，{@code doConnect}
     * 先往这个字段里的引用放本次的承诺，最后在 {@code waitConnectionPreface} 按字段取出来等，刷新恰好落在两步之间，这次重连就会取到
     * 空值、空指针失败。所以调用前记下原来的引用，调用后放回；重建期间新开始的重连放进新引用的承诺，一并移回原引用。</p>
     */
    @SuppressWarnings("unchecked")
    private static void rebuild(AbstractConnectionClient client) throws ReflectiveOperationException {
        Field promiseField = field(client.getClass(), PROMISE_FIELD);
        Object original = promiseField == null ? null : promiseField.get(client);
        initBootstrap(client.getClass()).invoke(client);
        if (original instanceof AtomicReference<?> kept && promiseField.get(client) != kept) {
            if (promiseField.get(client) instanceof AtomicReference<?> fresh && fresh.get() != null) {
                ((AtomicReference<Object>) kept).compareAndSet(null, fresh.get());
            }
            promiseField.set(client, kept);
        }
    }

    private static Field field(Class<?> clientType, String name) {
        for (Class<?> type = clientType; type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException notHere) {
                // 往父类找
            }
        }
        // 守护测试钉住这个字段；没有它时照常重建，只是不再保护进行中的重连
        return null;
    }

    private static Method initBootstrap(Class<?> clientType) throws NoSuchMethodException {
        for (Class<?> type = clientType; type != null; type = type.getSuperclass()) {
            try {
                Method method = type.getDeclaredMethod("initBootstrap");
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException notHere) {
                // 往父类找
            }
        }
        throw new NoSuchMethodException(clientType.getName() + "#initBootstrap()");
    }

    private static void count(String result) {
        Metrics.globalRegistry.counter(METRIC, "result", result).increment();
    }
}
