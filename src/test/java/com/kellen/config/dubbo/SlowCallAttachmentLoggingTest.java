package com.kellen.config.dubbo;

import com.kellen.security.txn.TxnTokens;
import com.kellen.traffic.CanaryGrant;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.profiler.ProfilerSwitch;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.filter.ProfilerServerFilter;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.proxy.InvocationUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 慢调用不把附件写进日志（任务 18 第 3 步的发现）：Dubbo 3.3.7 的简单采样默认开启，调用用时超过超时的 75% 时，消费端
 * {@code InvocationUtil} 与提供方 {@code ProfilerServerFilter} 把调用的全部附件原样写进 WARN，事务令牌与灰度授权也在里面。
 * Dubbo 启动时先建框架模型，从那以后的慢调用都不能把附件写进日志。
 */
@ExtendWith(OutputCaptureExtension.class)
class SlowCallAttachmentLoggingTest {

    private static final String SERVICE = "com.kellen.rpc.user.UserRpcService";

    /** 像真的一样分三段的事务令牌（这里只当原文用）。 */
    private static final String TOKEN = String.join(".", base64("{\"alg\":\"ES256\",\"typ\":\"txntoken+jwt\"}"),
            base64("{\"txn\":\"slow-call-attachment-logging\"}"), base64("signature-of-the-slow-call-token"));

    private static final String GRANT = "slow-call-grant." + base64("signature-of-the-slow-call-grant");

    private FrameworkModel framework;

    @BeforeEach
    void dubboStartsWithItsDefaults() {
        ProfilerSwitch.enableSimpleProfiler();
        framework = new FrameworkModel();
    }

    @AfterEach
    void restoreDubboDefaults() {
        framework.destroy();
        ProfilerSwitch.enableSimpleProfiler();
    }

    @Test
    void aSlowConsumerCallDoesNotLogItsAttachments(CapturedOutput output) throws Throwable {
        Object value = InvocationUtil.invoke(new SlowInvoker(), invocation());

        assertThat(value).isEqualTo("ok");
        assertThat(output.getAll()).doesNotContain(TOKEN).doesNotContain(GRANT);
    }

    @Test
    void aSlowProviderCallDoesNotLogItsAttachments(CapturedOutput output) {
        ProfilerServerFilter filter = new ProfilerServerFilter();
        RpcInvocation invocation = invocation();
        SlowInvoker invoker = new SlowInvoker();

        Result result = filter.invoke(invoker, invocation);
        filter.onResponse(result, invoker, invocation);

        assertThat(result.getValue()).isEqualTo("ok");
        assertThat(output.getAll()).doesNotContain(TOKEN).doesNotContain(GRANT);
    }

    /** 带令牌与授权、超时 1 ms 的调用：用时过 0.75 ms，Dubbo 的采样就会打 WARN。 */
    private static RpcInvocation invocation() {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("getUserById");
        invocation.setServiceName(SERVICE);
        invocation.setParameterTypes(new Class<?>[] {Long.class});
        invocation.setArguments(new Object[] {1L});
        invocation.setObjectAttachment(TxnTokens.ATTACHMENT, TOKEN);
        invocation.setObjectAttachment(CanaryGrant.ATTACHMENT, GRANT);
        invocation.setObjectAttachment(CommonConstants.TIMEOUT_KEY, 1);
        return invocation;
    }

    private static String base64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 至少用 5 ms 才返回 {@code ok} 的调用：一定超过 1 ms 超时的 75%。 */
    private static final class SlowInvoker implements Invoker<Object> {

        private final URL url = URL.valueOf("tri://localhost:50051/" + SERVICE);

        @Override
        public Class<Object> getInterface() {
            return Object.class;
        }

        @Override
        public Result invoke(Invocation invocation) throws RpcException {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RpcException(e);
            }
            return AsyncRpcResult.newDefaultAsyncResult("ok", invocation);
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void destroy() {
            // 没有要释放的东西
        }
    }
}
