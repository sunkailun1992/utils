package com.kellen.config.datasource;

import com.alibaba.druid.spring.boot4.autoconfigure.DruidDataSourceAutoConfigure;
import com.baomidou.dynamic.datasource.DynamicRoutingDataSource;
import com.baomidou.dynamic.datasource.ds.ItemDataSource;
import com.baomidou.dynamic.datasource.spring.boot.autoconfigure.DynamicDataSourceAutoConfiguration;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.kellen.config.flyway.EarlyFlywayMigrationAutoConfiguration;
import com.kellen.test.containers.SharedPostgres;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.seata.rm.datasource.SeataDataSourceProxy;
import org.apache.seata.spring.boot.autoconfigure.SeataDataSourceAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import javax.sql.DataSource;
import java.sql.DriverManager;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 新空库首次启动：表与 Seata 的 {@code undo_log} 只由服务自己的 Flyway 迁移创建，Seata 保持开启。
 *
 * <p>Spring Boot 建 Flyway 时会先取主数据源；dynamic-datasource 给池包 Seata AT 代理时会连库检查 {@code undo_log}，
 * 表不存在就启动失败。utils 在创建任何 Bean 之前先按 {@code spring.flyway.*} 执行一次迁移，Spring Boot 自己的迁移随后
 * 无事可做。</p>
 *
 * <p>连 CI 里起的共用 PostgreSQL 容器（{@link SharedPostgres}，库名同样以 {@code fleet_pg_test_} 开头），在随机独立 schema 里执行，结束后删除该 schema；本机没有 Docker 时整类跳过。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class FreshDatabaseStartupIT {

    @Test
    void emptyDatabaseStartsWithSeataOnAndFlywayCreatesTables() throws Exception {
        String base = SharedPostgres.shared().jdbcUrl();
        String schema = createSchema(base);
        try (ConfigurableApplicationContext context = start(base, schema)) {
            assertThat(context.getBean(FreshProbe.class).rowsAtStartup).isZero();
            Map<String, DataSource> pools = context.getBean(DynamicRoutingDataSource.class).getDataSources();
            assertThat(pools).allSatisfy((name, dataSource) ->
                    assertThat(((ItemDataSource) dataSource).getDataSource()).isInstanceOf(SeataDataSourceProxy.class));
            try (Connection connection = connection(base);
                 var rows = connection.createStatement().executeQuery(
                         "SELECT version FROM " + schema + ".flyway_schema_history WHERE success ORDER BY installed_rank")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("1");
            }
        } finally {
            dropSchema(base, schema);
        }
    }

    private static ConfigurableApplicationContext start(String base, String schema) {
        String url = base + (base.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        Map<String, Object> properties = ServiceDataSourceBlock.asMap(ServiceDataSourceBlock.PROPERTIES,
                ServiceDataSourceBlock.FLYWAY, ServiceDataSourceBlock.nacosKeys(url,
                        SharedPostgres.shared().username(), SharedPostgres.shared().password()));
        properties.put("spring.flyway.locations", "classpath:db/test/fresh");
        return new SpringApplicationBuilder(FreshApplication.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                .properties(properties).run();
    }

    private static String createSchema(String base) throws Exception {
        String schema = "fresh_db_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = connection(base)) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
        }
        return schema;
    }

    private static void dropSchema(String base, String schema) throws Exception {
        try (Connection connection = connection(base)) {
            connection.createStatement().execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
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

    @Mapper
    interface FreshProbeMapper {
        @Select("SELECT count(*) FROM fresh_probe")
        long countRows();
    }

    /** 初始化回调里查询迁移创建的表。 */
    static final class FreshProbe implements InitializingBean {
        private final FreshProbeMapper mapper;
        private long rowsAtStartup = -1;

        FreshProbe(FreshProbeMapper mapper) {
            this.mapper = mapper;
        }

        @Override
        public void afterPropertiesSet() {
            rowsAtStartup = mapper.countRows();
        }
    }

    /** 按服务启动流程，只导入数据源、Flyway（含 utils 的提前迁移）、MyBatis-Plus 与 Seata 数据源的自动配置。 */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DynamicDataSourceAutoConfiguration.class, DruidDataSourceAutoConfigure.class,
            FlywayAutoConfiguration.class, EarlyFlywayMigrationAutoConfiguration.class, MybatisPlusAutoConfiguration.class,
            SeataDataSourceAutoConfiguration.class})
    @MapperScan(basePackageClasses = FreshDatabaseStartupIT.class, annotationClass = Mapper.class)
    static class FreshApplication {
        @Bean
        FreshProbe freshProbe(FreshProbeMapper mapper) {
            return new FreshProbe(mapper);
        }
    }
}
