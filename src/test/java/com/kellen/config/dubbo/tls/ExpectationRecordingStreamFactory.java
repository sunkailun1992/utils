package com.kellen.config.dubbo.tls;

import com.kellen.security.rpc.ServerExpectation;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

/**
 * 测试用建流工厂（守护测试，计划全局约束 3）：排在 {@link ServerIdentityClientStreamFactory} 之前，记下建流时线程上的期望，
 * 返回 {@code null} 交给后面的工厂。只在 {@link #start()} 与 {@link #stop()} 之间记录，其余时候什么也不做。
 */
@Activate(order = -300)
public class ExpectationRecordingStreamFactory implements ClientStreamFactory {

    private static final List<Optional<ServerExpectation>> SEEN = new CopyOnWriteArrayList<>();

    private static volatile boolean recording;

    static void start() {
        SEEN.clear();
        recording = true;
    }

    /**
     * @return 开始记录以来每次建流时线程上的期望，按建流先后
     */
    static List<Optional<ServerExpectation>> stop() {
        recording = false;
        return List.copyOf(SEEN);
    }

    @Override
    public ClientStream createClientStream(AbstractConnectionClient client, FrameworkModel frameworkModel, Executor executor,
                                           TripleClientCall clientCall, TripleWriteQueue writeQueue) {
        if (recording) {
            SEEN.add(ServerExpectationHolder.get());
        }
        return null;
    }
}
