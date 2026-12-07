package com.kellen.security.txn;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/**
 * 用户上下文模式在启动时不能采纳：把原因翻成“原因与做法”，原因里写明三个模式。
 */
class UserContextModeFailureAnalyzer extends AbstractFailureAnalyzer<UserContextModeException> {

    UserContextModeFailureAnalyzer() {
    }

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, UserContextModeException cause) {
        return new FailureAnalysis("用户上下文模式不能采纳：" + cause.getMessage(), cause.action(), cause);
    }
}
