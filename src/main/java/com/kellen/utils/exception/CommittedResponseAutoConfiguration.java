package com.kellen.utils.exception;

import org.apache.catalina.connector.ClientAbortException;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * 给每个用 Tomcat 的 servlet 服务装上 {@link CommittedResponseExceptionResolver}，服务不用写代码，也没有配置项。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({DispatcherServlet.class, ClientAbortException.class})
public class CommittedResponseAutoConfiguration {

    /**
     * @return 响应已经开始输出以后才出错时的收尾；服务自己声明了同类型的 Bean 就不装
     */
    @Bean
    @ConditionalOnMissingBean
    public CommittedResponseExceptionResolver fleetCommittedResponseExceptionResolver() {
        return new CommittedResponseExceptionResolver();
    }
}
