package com.kellen.config.dubbo.tls.patch;

import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Optional;

/**
 * 过渡补丁 4：读一次 Triple 调用自带的接口名（{@code TripleClientCall} 的 {@code requestMetadata.service}）。
 *
 * <p>Dubbo 取提供方元数据时自己建的引用不带过滤器链（3.3.8 的 {@code MetadataUtils#referMetadataService} 取协议时不要包装），消费方
 * 期望过滤器不执行，调用线程上就没有期望；建流工厂这时按这里读到的接口名认出 Dubbo 内部的元数据接口，按框架接口的规则求期望，其余
 * 调用一律按“没有期望”拒绝。3.3.8 的 {@code TripleClientCall#start} 先给 {@code requestMetadata} 赋值、再调建流工厂，所以建流时能读到。
 * Dubbo 没有公开的取法，属过渡做法：字段不在或读不到就返回空，由调用方按“没有期望”拒绝（失败即关闭）。不经过滤器链的这条路径由
 * {@code FilterlessInvokerTlsIntegrationTest} 照 Dubbo 的做法复现，所依赖的内部结构由 {@code TripleRequestedServicePatchGuardTest} 钉住。</p>
 *
 * <p>删除条件（其一即可）：Dubbo 取提供方元数据的引用改为带过滤器链；或 Dubbo 提供按接口核对服务端身份的扩展点（届时建流工厂一并删）。</p>
 */
public final class TripleRequestedServicePatch {

    private static final Logger log = LoggerFactory.getLogger(TripleRequestedServicePatch.class);

    private static final Field REQUEST_METADATA = lookup();

    private TripleRequestedServicePatch() {
    }

    /**
     * @param call 正在建流的 Triple 调用，可以为 {@code null}
     * @return 这次调用的接口名；读不到为空
     */
    public static Optional<String> of(TripleClientCall call) {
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

    /**
     * @return 是否找到了要读的字段（Dubbo 内部结构未变）
     */
    public static boolean supported() {
        return REQUEST_METADATA != null;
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
