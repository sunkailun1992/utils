package com.kellen.security.identity.openbao;

/**
 * OpenBao Transit 里签名钥的两项操作（设计第三期）：按指定版本做 ES256 签名、读各版本公钥。私钥不出库。
 * 生产实现是 {@link OpenBaoTransit}；测试用 test-fixtures 里的 {@code FakeTransit}。
 */
public interface TransitOperations {

    /**
     * 用指定钥的指定版本对 JWS 签名输入签名（ES256）。
     *
     * @param key          钥名
     * @param version      版本，显式给出、从 1 起，不用“最新版”
     * @param signingInput JWS 签名输入，即 ASCII 的 {@code header.payload}
     * @return 64 字节的 R‖S，Base64URL 编码后就是 JWS 第三段
     * @throws TransitUnavailableException OpenBao 不可用，或返回的版本、长度不对
     */
    byte[] signJws(String key, int version, byte[] signingInput);

    /**
     * 读钥的各版本公钥与创建时间。
     *
     * @param key 钥名
     * @return 各版本
     * @throws TransitUnavailableException OpenBao 不可用，或返回无法解析
     */
    TransitKey readKey(String key);
}
