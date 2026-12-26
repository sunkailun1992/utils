package com.kellen.traffic;

/**
 * {@code traffic.governance.canary} 下有值不合法：认不出、超出范围，或者该写的没写。
 *
 * <p>消息只写键名，不写收到的值，也不带转换时的原始异常（它的消息里有原值）：这一组里有签名密钥和登录名，日志里不能出现。</p>
 */
public final class InvalidCanaryRulesException extends RuntimeException {

    /** 不合法的键名。 */
    private final String key;

    /**
     * @param key 不合法的键名，例如 {@code traffic.governance.canary.percent}
     */
    InvalidCanaryRulesException(String key) {
        super("灰度规则不合法：" + key);
        this.key = key;
    }

    /**
     * 不合法的键名。
     *
     * @return 键名，例如 {@code traffic.governance.canary.percent}
     */
    public String key() {
        return key;
    }
}
