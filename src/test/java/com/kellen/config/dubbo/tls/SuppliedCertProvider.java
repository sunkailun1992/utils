package com.kellen.config.dubbo.tls;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.CertProvider;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 测试用证书提供器：登记过的消费方用测试给的证书，排在 FleetCertProvider 之前。用来造“不出示客户端证书”的调用方（计划 Review Focus 3），
 * 以及只走 Dubbo 公开接口的消费方。
 */
@Activate(order = -2000)
public class SuppliedCertProvider implements CertProvider {

    private static final Map<ApplicationModel, Supplier<Cert>> CONSUMERS = new ConcurrentHashMap<>();

    static void register(ApplicationModel consumer, Supplier<Cert> cert) {
        CONSUMERS.put(consumer, cert);
    }

    static void clear() {
        CONSUMERS.clear();
    }

    @Override
    public boolean isSupport(URL address) {
        return CONSUMERS.containsKey(address.getOrDefaultApplicationModel());
    }

    @Override
    public ProviderCert getProviderConnectionConfig(URL localAddress) {
        return null;
    }

    @Override
    public Cert getConsumerConnectionConfig(URL remoteAddress) {
        return CONSUMERS.get(remoteAddress.getOrDefaultApplicationModel()).get();
    }
}
