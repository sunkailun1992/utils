package com.kellen.security.txn;

/**
 * 向令牌服务（user）申请事务令牌。
 */
@FunctionalInterface
public interface TxnTokenServiceClient {

    /**
     * 申请一张事务令牌。
     *
     * @param request 申请参数
     * @return 事务令牌原文
     * @throws TxnTokenDeniedException      令牌服务明确拒绝（400、401）
     * @throws TxnTokenUnavailableException 暂不可用：其余状态、网络错误、应答不是事务令牌，或本服务按策略表不申请
     */
    String request(TxnTokenRequest request);
}
