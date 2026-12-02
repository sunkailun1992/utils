package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcCallerContext;
import org.apache.dubbo.rpc.RpcContext;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 提供方：每次调用记下 {@link RpcCallerContext} 里的调用方身份（按 key），以及远端地址。
 */
final class IdentityRecordingProvider implements RetryProbeService {

    final Map<String, Optional<SpiffeId>> callers = new ConcurrentHashMap<>();

    final AtomicInteger invocations = new AtomicInteger();

    final AtomicReference<InetSocketAddress> lastRemote = new AtomicReference<>();

    @Override
    public String read(String key) {
        invocations.incrementAndGet();
        callers.put(key, RpcCallerContext.current());
        lastRemote.set(RpcContext.getServiceContext().getRemoteAddress());
        return "read:" + key;
    }

    @Override
    public String write(String key) {
        return read(key);
    }

    @Override
    public CompletableFuture<String> readAsync(String key) {
        return CompletableFuture.completedFuture(read(key));
    }
}
