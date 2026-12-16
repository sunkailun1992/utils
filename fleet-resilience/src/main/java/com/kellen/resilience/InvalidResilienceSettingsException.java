package com.kellen.resilience;

/**
 * {@code fleet.resilience} 下有值不合法：认不出、超出范围或彼此矛盾。
 *
 * <p>消息只写键名，不写收到的值，也不带转换时的原始异常（它的消息里有原值）：配置可能被误填成凭据，日志里不能出现。</p>
 */
public final class InvalidResilienceSettingsException extends RuntimeException {

    /** 不合法的键名。 */
    private final String key;

    /**
     * @param key 不合法的键名，例如 {@code fleet.resilience.breaker.window-size}
     */
    InvalidResilienceSettingsException(String key) {
        super("熔断与并发上限的配置不合法：" + key);
        this.key = key;
    }

    /**
     * 不合法的键名。
     *
     * @return 键名，例如 {@code fleet.resilience.breaker.window-size}
     */
    public String key() {
        return key;
    }
}
