package com.kellen.config.dubbo.tls;

import com.kellen.config.dubbo.RetryProbeService;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.rpc.RpcSecurityMode;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.net.InetSocketAddress;

/**
 * 给 patch 子包的守护测试用的入口：支架本身是包内可见的。
 */
public final class TlsDubboHarnessAccess {

    private TlsDubboHarnessAccess() {
    }

    /**
     * @param mode    模式
     * @param callers 允许的调用方
     * @return 支架
     */
    public static Handle create(RpcSecurityMode mode, String... callers) {
        return new Handle(new TlsDubboHarness(mode, TlsDubboHarness.rules("user", callers)));
    }

    /**
     * 支架的薄包装。
     */
    public static final class Handle implements AutoCloseable {

        private final TlsDubboHarness harness;

        private final IdentityRecordingProvider provider = new IdentityRecordingProvider();

        private Handle(TlsDubboHarness harness) {
            this.harness = harness;
        }

        public FakeIdentitySource identity(String service) {
            return harness.identity(service);
        }

        public ApplicationModel withIdentity(String name, FakeIdentitySource identity) {
            return harness.withIdentity(name, identity);
        }

        public ApplicationModel plaintext(String name) {
            return harness.plaintext(name);
        }

        public ServiceConfig<RetryProbeService> exportUser() {
            return harness.export(harness.withIdentity("user", harness.identity("user")), provider);
        }

        public void call(ApplicationModel consumer, ServiceConfig<RetryProbeService> service) {
            harness.refer(consumer, service).read("probe");
        }

        public InetSocketAddress lastRemote() {
            return provider.lastRemote.get();
        }

        @Override
        public void close() {
            harness.close();
        }
    }
}
