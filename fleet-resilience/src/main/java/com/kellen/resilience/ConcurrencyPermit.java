package com.kellen.resilience;

/**
 * 一个并发名额：调用（或请求）结束时关掉，名额归还。
 *
 * <p>重复关只归还一次，可以放心写在 finally 与完成回调两处。</p>
 */
public interface ConcurrencyPermit extends AutoCloseable {

    /** 不占名额的空名额：{@code off} 档用它。 */
    ConcurrencyPermit NONE = () -> {
    };

    /**
     * 归还名额；第二次起不做任何事。
     */
    @Override
    void close();
}
