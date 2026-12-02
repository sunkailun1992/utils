package com.kellen.config.dubbo.tls;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.CertProvider;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 测试用证书提供器：被登记的消费方走 TLS、只带信任包、不出示客户端证书（计划 Review Focus 3）。排在 FleetCertProvider 之前。
 */
@Activate(order = -2000)
public class TrustOnlyCertProvider implements CertProvider {

    private static final Map<ApplicationModel, byte[]> TRUST = new ConcurrentHashMap<>();

    static void register(ApplicationModel model, byte[] trustBundlePem) {
        TRUST.put(model, trustBundlePem);
    }

    static void clear() {
        TRUST.clear();
    }

    @Override
    public boolean isSupport(URL address) {
        return TRUST.containsKey(address.getOrDefaultApplicationModel());
    }

    @Override
    public ProviderCert getProviderConnectionConfig(URL localAddress) {
        return null;
    }

    @Override
    public Cert getConsumerConnectionConfig(URL remoteAddress) {
        return new Cert(null, null, TRUST.get(remoteAddress.getOrDefaultApplicationModel()));
    }
}
