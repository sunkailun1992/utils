package com.kellen.utils.exception;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import java.sql.SQLException;

/**
 * 响应已经开始输出以后才出错的，由这里收尾：断开连接，让调用方看得出没收全。
 *
 * <p>这时状态码与前一段内容已经发出去，写不了错误报文，也不能当成处理完了，所以排在 Spring 自己那一组处理器（顺序是 0）前面。
 * 交给它们的话响应会照常收尾：业务异常的，{@link ApiExceptionHandler} 还会在后面再接一份报文；结果转成 JSON 转到一半失败的，
 * Jackson 已经把括号补齐，调用方收到的是一份少了几项、却合法的 JSON。</p>
 *
 * <p>还没开始输出的不归这里管，照旧由 {@link ApiExceptionHandler} 回统一报文。由 {@link CommittedResponseAutoConfiguration}
 * 装到每个 servlet 服务，没有状态，各请求线程共用；服务要换一种收尾办法，自己声明一个本类型的 Bean 即可。</p>
 */
@Order(-1)
public class CommittedResponseExceptionResolver implements HandlerExceptionResolver {

    private static final Logger log = LoggerFactory.getLogger(CommittedResponseExceptionResolver.class);

    /**
     * 对方自己断开了的，没有要做的，只记 DEBUG；别的抛给容器，由它记成错误、断开连接。
     *
     * @return 响应还没开始输出时是 {@code null}，照旧交给后面的处理器；对方断开了的是空的，表示处理完了
     * @throws IllegalStateException 响应写到一半失败，原因里是原来的异常；牵涉 SQL 异常的不带它，只留状态码与出错的位置
     */
    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response, Object handler,
                                         Exception exception) {
        if (!response.isCommitted()) {
            return null;
        }
        if (clientLeft(exception)) {
            log.debug("响应没写完，对方已经断开: {}", exception.getMessage());
            return new ModelAndView();
        }
        if (request.getDispatcherType() == DispatcherType.INCLUDE && request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) != null) {
            return new ModelAndView(); // 容器已经记过这个错误，正往后面接错误页；接不上不用再报一次。
        }
        SQLException sql = inChain(exception, SQLException.class);
        if (sql != null) { // 报错原文可能带表名与数据值，包过一层的也不写日志。
            var failure = new IllegalStateException("响应写到一半失败, " + exception.getClass().getSimpleName()
                    + ", sqlState: [" + sql.getSQLState() + "], vendorCode: [" + sql.getErrorCode() + "]");
            failure.setStackTrace(exception.getStackTrace());
            throw failure;
        }
        throw new IllegalStateException("响应写到一半失败", exception);
    }

    /**
     * 只认写响应失败的：控制器方法里的，Spring 包成前一种；静态文件的，是 Tomcat 自己的后一种。
     * 不按报错的文字认：上游的连接断开，文字一样，对方却还在等。
     */
    private static boolean clientLeft(Exception exception) {
        return inChain(exception, AsyncRequestNotUsableException.class) != null || inChain(exception, ClientAbortException.class) != null;
    }

    private static <T extends Throwable> T inChain(Throwable exception, Class<T> type) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return type.cast(cause);
            }
        }
        return null;
    }
}
