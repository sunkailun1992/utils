package com.kellen.http.internal;

import java.util.Optional;

/**
 * 一次内部 HTTP 调用的目标：服务发现里查的名字，以及要带给它的灰度授权头。
 *
 * @param discoveryName 服务发现里的名字：稳定为 {@code <服务>}，灰度为 {@code <服务>-canary-<标签>}
 * @param grantHeader   给目标服务重签的灰度授权（{@code X-Traffic-Canary-Grant}），稳定调用为空
 */
public record CanaryTarget(String discoveryName, Optional<String> grantHeader) {
}
