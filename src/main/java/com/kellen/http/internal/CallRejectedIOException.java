package com.kellen.http.internal;

import com.kellen.resilience.CallRejectedException;

import java.io.IOException;
import java.util.Objects;

/**
 * 内部 HTTP 调用被自己这边拒绝：熔断打开，或者对这个目标的并发已满。请求没有发出去，不计入熔断，调用方也不该重试。
 *
 * <p>按 I/O 失败抛出：{@code RestClient} 把它包成 {@code ResourceAccessException}，{@link FleetInternalHttp#webClient} 包成
 * {@code WebClientRequestException}，调用处现有按 I/O 失败降级的分支照样接得住。原因是 {@link CallRejectedException}，带拒绝的原因、
 * 目标、泳道和建议多久以后再试。</p>
 */
public final class CallRejectedIOException extends IOException {

    /**
     * 把一次拒绝当成 I/O 失败抛出。
     *
     * @param cause 拒绝
     */
    public CallRejectedIOException(CallRejectedException cause) {
        super(Objects.requireNonNull(cause, "cause").getMessage(), cause);
    }
}
