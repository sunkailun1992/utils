package com.kellen.config.datasource;

import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.spring.boot4.autoconfigure.DruidDataSourceAutoConfigure;
import com.baomidou.dynamic.datasource.DynamicRoutingDataSource;
import com.baomidou.dynamic.datasource.ds.ItemDataSource;
import com.baomidou.dynamic.datasource.spring.boot.autoconfigure.DynamicDataSourceAutoConfiguration;
import com.kellen.test.containers.SharedPostgres;
import org.apache.seata.rm.datasource.SeataDataSourceProxy;
import org.apache.seata.spring.boot.autoconfigure.SeataDataSourceAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 与服务相同的数据源配置（seata: true、AT）连真库时，由 dynamic-datasource 给 master、gray 两个池包 Seata AT 代理；
 * 不连库的配置检查在 {@code NativeDynamicDataSourceTest}。
 *
 * <p>连 CI 里起的共用 PostgreSQL 容器（{@link SharedPostgres}，库名同样以 {@code fleet_pg_test_} 开头），
 * 在随机独立 schema 里执行，结束后删除该 schema；本机没有 Docker 时整类跳过。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class NativeDynamicDataSourceSeataIT {

    /**
     * 像服务一样经 SpringApplication 启动：Seata 读配置依赖它在启动时注入的环境，ApplicationContextRunner 不执行这一步。
     */
    @Test
    void seataModeWrapsMasterAndGrayInSeataProxy() throws Exception {
        String base = SharedPostgres.shared().jdbcUrl();
        String schema = "native_ds_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = connection(base)) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
            connection.setSchema(schema);
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/test/undo_log.sql"));
        }
        try {
            String url = base + (base.contains("?") ? "&" : "?") + "currentSchema=" + schema;
            Map<String, Object> properties = ServiceDataSourceBlock.asMap(ServiceDataSourceBlock.PROPERTIES,
                    ServiceDataSourceBlock.nacosKeys(url, SharedPostgres.shared().username(),
                            SharedPostgres.shared().password()));
            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(NativeDataSourceApplication.class)
                    .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                    .properties(properties).run()) {
                assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
                assertThat(context.getBean(DataSource.class)).isInstanceOf(DynamicRoutingDataSource.class);
                Map<String, DataSource> pools = context.getBean(DynamicRoutingDataSource.class).getDataSources();
                assertThat(pools).containsOnlyKeys("master", "gray").allSatisfy((name, dataSource) ->
                        assertThat(((ItemDataSource) dataSource).getDataSource()).isInstanceOf(SeataDataSourceProxy.class));
                assertThat(realPool(pools.get("master")).getMaxActive()).isEqualTo(4);
                assertThat(realPool(pools.get("gray")).getMaxActive()).isEqualTo(2);
                assertThat(new JdbcTemplate(context.getBean(DataSource.class)).queryForObject("SELECT 1", Integer.class))
                        .isEqualTo(1);
            }
        } finally {
            try (Connection connection = connection(base)) {
                connection.createStatement().execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    /** 只导入数据源相关的自动配置，其余按服务启动流程（环境后处理器、上下文初始化器）执行。 */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DynamicDataSourceAutoConfiguration.class, DruidDataSourceAutoConfigure.class,
            SeataDataSourceAutoConfiguration.class})
    static class NativeDataSourceApplication { }

    private static DruidDataSource realPool(DataSource dataSource) {
        assertThat(dataSource).isInstanceOf(ItemDataSource.class);
        DataSource real = ((ItemDataSource) dataSource).getRealDataSource();
        assertThat(real).isInstanceOf(DruidDataSource.class);
        return (DruidDataSource) real;
    }

    private static Connection connection(String url) throws Exception {
        SharedPostgres.PostgresConnection postgres = SharedPostgres.shared();
        Properties properties = new Properties();
        properties.setProperty("user", postgres.username());
        properties.setProperty("password", postgres.password());
        // 只防卡死，不卡快慢：CI 机器忙时语句也要能跑完。
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "60");
        Connection connection = DriverManager.getConnection(url, properties);
        if (!connection.getCatalog().startsWith("fleet_pg_test_")) {
            connection.close();
            throw new IllegalStateException("dedicated fleet_pg_test_ database required");
        }
        return connection;
    }
}
