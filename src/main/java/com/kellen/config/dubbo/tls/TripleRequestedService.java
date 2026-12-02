package com.kellen.config.dubbo.tls;

import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Optional;

/**
 * 读一次 Triple 调用自带的接口名（{@code TripleClientCall} 的 {@code requestMetadata.service}）。
 *
 * <p>Dubbo 自己建的引用不带过滤器链（3.3.7 的 {@code MetadataUtils#referProxy} 取协议时不要包装），消费方期望过滤器不执行，
 * 调用线程上就没有期望；建流工厂这时按这里读到的接口名求期望。3.3.7 的 {@code TripleClientCall#start} 先给
 * {@code requestMetadata} 赋值、再调建流工厂，所以建流时能读到。Dubbo 没有公开的取法，属过渡做法：字段不在或读不到就返回空，
 * 由调用方按“没有期望”拒绝（失败即关闭）。</p>
 *
 * <p>删除条件：同 {@link ServerIdentityClientStreamFactory}，Dubbo 提供核对服务端证书身份的扩展点。</p>
 */
final class TripleRequestedService {

    private static final Logger log = LoggerFactory.getLogger(TripleRequestedService.class);

    private static final Field REQUEST_METADATA = lookup();

    private TripleRequestedService() {
    }

    /**
     * @param call 正在建流的 Triple 调用，可以为 {@code null}
     * @return 这次调用的接口名；读不到为空
     */
    static Optional<String> of(TripleClientCall call) {
        if (call == null || REQUEST_METADATA == null) {
            return Optional.empty();
        }
        try {
            return REQUEST_METADATA.get(call) instanceof RequestMetadata metadata
                    && metadata.service != null && !metadata.service.isBlank()
                    ? Optional.of(metadata.service) : Optional.empty();
        } catch (IllegalAccessException e) {
            return Optional.empty();
        }
    }

    private static Field lookup() {
        try {
            Field field = TripleClientCall.class.getDeclaredField("requestMetadata");
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException | RuntimeException e) {
            log.warn("读不到 Triple 调用的接口名（Dubbo 版本变了？），不经过过滤器链的调用建流时都会按“没有期望”拒绝", e);
            return null;
        }
    }
}
