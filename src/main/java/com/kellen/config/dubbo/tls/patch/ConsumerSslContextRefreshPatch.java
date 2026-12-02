package com.kellen.config.dubbo.tls.patch;

import io.micrometer.core.instrument.Metrics;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionManager;
import org.apache.dubbo.remoting.api.connection.MultiplexProtocolConnectionManager;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * 过渡补丁 3：消费端换证书。Dubbo 3.3.7 的消费端只在建连接客户端时读一次证书：{@code NettyConnectionClient#initBootstrap}
 * 用当时的证书建好 SslContext，之后断线重连也出示旧证书，旧证书过期后重连会被提供方拒绝。换证书后对每条连接：
 * <ol>
 *   <li>反射调 {@code initBootstrap} 重建 SslContext（重新向 CertProvider 取证书）；</li>
 *   <li>在这条连接的事件循环里（与 Dubbo 的断线处理不交错）给它打上 Dubbo 收到 GOAWAY 时用的标记
 *   {@value #GO_AWAY_ATTRIBUTE}（关闭时 Dubbo 不再排 1 秒后的重连），再调公开的 {@code AbstractConnectionClient#onGoaway}
 *   摘下并优雅关闭它：HTTP/2 优雅关闭，进行中的请求照常完成，摘下后新请求不再落到它上面；</li>
 *   <li>旧连接关完，立即在单独的线程上调公开的 {@code AbstractClient#reconnect()} 连上新连接，新连接用新证书。</li>
 * </ol>
 * 没有可用连接的这一小段里，同步调用由统一重试按“未发出”等到重连与目录复查（异步调用不等，可能失败）。
 *
 * <p>新连接必须等旧连接关完再连：Dubbo 3.3.7 每条连接关闭时都会把客户端的当前连接引用清空、不论是哪一条，旧连接关完之前就换上
 * 的新连接会被清掉；被换下的活连接不打标记，关闭时还会再排一次重连，新连接又把上一条关掉，每秒换一条、停不下来（简报原写的
 * {@code initBootstrap} 加公开 {@code reconnect()} 即如此，用例 callsDuringConsumerRotationDoNotFail 与
 * rotationReplacesTheConnectionOnceWithoutAReconnectChain 实测）。</p>
 *
 * <p>删除条件：上游支持消费端证书热换。守护测试 ConsumerSslContextRefreshPatchGuardTest 钉住所依赖的内部结构。</p>
 */
public final class ConsumerSslContextRefreshPatch {

    static final String METRIC = "fleet.rpc.identity.consumer.refreshes";

    /** Dubbo 的 NettyConnectionHandler 用来标记“已收到 GOAWAY、关闭时不排重连”的连接属性名。 */
    static final String GO_AWAY_ATTRIBUTE = "dubbo_channel_goaway";

    private static final AttributeKey<Boolean> GO_AWAY = AttributeKey.valueOf(GO_AWAY_ATTRIBUTE);

    /** 重连会阻塞到连上或超时，不能放在事件循环里做；各连接各自重连，互不等待。 */
    private static final Executor RECONNECTS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "fleet-identity-consumer-reconnect");
        thread.setDaemon(true);
        return thread;
    });

    private static final Logger log = LoggerFactory.getLogger(ConsumerSslContextRefreshPatch.class);

    private ConsumerSslContextRefreshPatch() {
    }

    /**
     * 刷新这些框架里的全部消费端连接。
     *
     * @param frameworks 框架，通常是 {@link FrameworkModel#getAllInstances()}；已销毁的跳过
     * @return 刷新成功的连接数（SslContext 已重建，当前连接已摘下或本来就没有连接）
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
     * 逐条刷新；一条失败记 WARN、计一次失败，不中断其余。
     *
     * @param clients 连接客户端
     * @return 刷新成功的条数
     */
    static int refresh(List<AbstractConnectionClient> clients) {
        int refreshed = 0;
        for (AbstractConnectionClient client : clients) {
            try {
                initBootstrap(client.getClass()).invoke(client);
                if (client.getChannel(true) instanceof Channel current) {
                    current.eventLoop().execute(() -> detach(client, current));
                }
                count("success");
                refreshed++;
            } catch (Exception failure) {
                count("failure");
                log.warn("消费端换证书：连接 {} 重建 SslContext 失败，这条连接仍出示旧证书", client.getConnectAddress(), failure);
            }
        }
        return refreshed;
    }

    /**
     * 在旧连接的事件循环里执行。连接已断开时 Dubbo 已排好重连（会用新证书），不再插手。
     */
    private static void detach(AbstractConnectionClient client, Channel current) {
        if (!current.isActive()) {
            return;
        }
        current.attr(GO_AWAY).set(Boolean.TRUE);
        client.onGoaway(current);
        current.closeFuture().addListener(closed -> RECONNECTS.execute(() -> reconnect(client)));
    }

    private static void reconnect(AbstractConnectionClient client) {
        try {
            client.reconnect();
        } catch (RemotingException | RuntimeException failure) {
            // 连接尝试失败时 Dubbo 的连接监听会自己排下一次重连
            count("reconnect_failure");
            log.warn("消费端换证书：连接 {} 立即重连失败，由 Dubbo 按断线重连继续", client.getConnectAddress(), failure);
        }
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
