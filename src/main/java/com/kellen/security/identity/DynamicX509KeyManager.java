package com.kellen.security.identity;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 每次握手取当前证书的密钥管理器。别名里带证书序列号：同一次握手先选别名、再按别名取证书链与私钥，
 * 中途换证书也不会拿到新私钥配旧证书链。
 */
public class DynamicX509KeyManager extends X509ExtendedKeyManager {

    private static final String PREFIX = "fleet-identity-";

    private final Supplier<WorkloadIdentity> current;

    private final Map<String, WorkloadIdentity> recent = new ConcurrentHashMap<>();

    /**
     * 指定当前身份的来源。
     *
     * @param current 当前身份
     */
    public DynamicX509KeyManager(Supplier<WorkloadIdentity> current) {
        this.current = current;
    }

    @Override
    public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
        return keyTypes == null ? null : Arrays.stream(keyTypes).map(this::aliasFor).filter(a -> a != null).findFirst().orElse(null);
    }

    @Override
    public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers, SSLEngine engine) {
        return chooseClientAlias(keyTypes, issuers, null);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        return aliasFor(keyType);
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        return aliasFor(keyType);
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
        return aliases(keyType);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
        return aliases(keyType);
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
        WorkloadIdentity identity = recent.get(alias);
        return identity == null ? null : identity.chain().toArray(X509Certificate[]::new);
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        WorkloadIdentity identity = recent.get(alias);
        return identity == null ? null : identity.privateKey();
    }

    private String[] aliases(String keyType) {
        String alias = aliasFor(keyType);
        return alias == null ? null : new String[]{alias};
    }

    private String aliasFor(String keyType) {
        WorkloadIdentity identity = current.get();
        if (identity == null || keyType == null || !keyType.equalsIgnoreCase(identity.privateKey().getAlgorithm())) {
            return null;
        }
        String alias = PREFIX + identity.leaf().getSerialNumber().toString(16);
        recent.put(alias, identity);
        recent.keySet().removeIf(key -> !key.equals(alias) && recent.size() > 2);
        return alias;
    }
}
