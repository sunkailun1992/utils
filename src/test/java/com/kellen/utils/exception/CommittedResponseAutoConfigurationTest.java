package com.kellen.utils.exception;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** 什么时候装上响应写到一半失败的收尾；装上以后的效果由 {@link CommittedResponseHttpTest} 验证。 */
class CommittedResponseAutoConfigurationTest {

    private static final AutoConfigurations CONFIGURATION = AutoConfigurations.of(CommittedResponseAutoConfiguration.class);

    @Test
    void aServiceCanBringItsOwn() {
        var own = new CommittedResponseExceptionResolver();
        new WebApplicationContextRunner().withConfiguration(CONFIGURATION)
                .withBean("own", CommittedResponseExceptionResolver.class, () -> own)
                .run(context -> assertThat(context).getBean(CommittedResponseExceptionResolver.class).isSameAs(own));
    }

    @Test
    void nonServletApplicationsAreLeftAlone() {
        new ApplicationContextRunner().withConfiguration(CONFIGURATION)
                .run(context -> assertThat(context).doesNotHaveBean(CommittedResponseExceptionResolver.class));
    }
}
