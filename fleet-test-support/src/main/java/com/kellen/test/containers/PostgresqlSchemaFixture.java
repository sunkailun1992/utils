package com.kellen.test.containers;

import com.kellen.test.containers.SharedPostgres.PostgresConnection;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真库测试的基类：连 {@link SharedPostgres} 的共用库（PostgreSQL 18），每个测试独占一个随机 schema，
 * 结束时只删自己的 schema。各服务的真库测试继承它。
 */
public abstract class PostgresqlSchemaFixture {

    /** 本测试的连接，{@code search_path} 指向本测试的 schema。 */
    protected Connection connection;

    /** 本测试独占的 schema 名。 */
    protected String schema;

    /**
     * 构造夹具；子类按 JUnit 的方式创建。
     */
    protected PostgresqlSchemaFixture() {
    }

    /**
     * 连共用库，守卫库名与版本，建本测试的 schema。
     *
     * @throws Exception 连接或建 schema 失败
     */
    @BeforeEach
    protected void createIsolatedSchema() throws Exception {
        PostgresConnection postgres = SharedPostgres.shared();
        Properties properties = new Properties();
        properties.setProperty("user", postgres.username());
        properties.setProperty("password", postgres.password());
        // 只防卡死，不卡快慢：CI 机器忙时语句也要能跑完。
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "60");
        connection = DriverManager.getConnection(postgres.jdbcUrl(), properties);
        try (var statement = connection.createStatement();
             var result = statement.executeQuery(
                     "SELECT current_database(), current_setting('server_version_num')::int")) {
            result.next();
            // 先守卫库名，再执行任何 DDL；禁止把业务库当测试库。
            assertThat(result.getString(1)).startsWith("fleet_pg_test_");
            assertThat(result.getInt(2)).isGreaterThanOrEqualTo(180000);
        }
        schema = "fixture_" + UUID.randomUUID().toString().replace("-", "");
        execute("CREATE SCHEMA " + schema);
        execute("SET search_path TO " + schema + ", public");
    }

    /**
     * 删本测试的 schema 并关闭连接。
     *
     * @throws Exception 删除或关闭失败
     */
    @AfterEach
    protected void removeOnlyOwnSchema() throws Exception {
        if (connection != null) {
            try {
                if (schema != null) {
                    execute("DROP SCHEMA " + schema + " CASCADE");
                }
            } finally {
                connection.close();
            }
        }
    }

    /**
     * 在一个事务里执行一段 SQL 文本，例如从 V1 截出的种子段。
     *
     * @param resource SQL 文本
     * @throws SQLException 执行失败
     */
    protected void script(Resource resource) throws SQLException {
        // 一个事务执行整段，避免几百条语句逐条提交；所有语句仍实际执行。
        if (!connection.getAutoCommit()) {
            throw new IllegalStateException("fixture requires autocommit outside DDL");
        }
        connection.setAutoCommit(false);
        try {
            ScriptUtils.executeSqlScript(connection, resource);
            connection.commit();
        } catch (RuntimeException | SQLException failure) {
            connection.rollback();
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /**
     * 在本测试的 schema 上执行服务自己的 Flyway 迁移（{@code classpath:db/migration}）。
     *
     * @param target 迁到的版本；为 null 时迁到最新
     * @return Flyway 迁移结果
     */
    protected MigrateResult migrate(String target) {
        PostgresConnection postgres = SharedPostgres.shared();
        var configuration = Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration")
                .cleanDisabled(true);
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load().migrate();
    }

    /**
     * 已成功应用的迁移版本。
     *
     * @return 版本，按执行顺序
     * @throws SQLException 查询失败
     */
    protected List<String> appliedVersions() throws SQLException {
        return strings("SELECT version FROM " + schema
                + ".flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank");
    }

    /**
     * 本测试 schema 里某张表的全部列名。
     *
     * @param table 表名
     * @return 列名，按列序
     * @throws SQLException 查询失败
     */
    protected Set<String> columns(String table) throws SQLException {
        return new LinkedHashSet<>(strings("SELECT column_name FROM information_schema.columns WHERE table_schema = '"
                + schema + "' AND table_name = '" + table + "' ORDER BY ordinal_position"));
    }

    /**
     * 执行查询，取每行第一列。
     *
     * @param sql 查询
     * @return 第一列的值
     * @throws SQLException 查询失败
     */
    protected List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            while (result.next()) {
                values.add(result.getString(1));
            }
        }
        return values;
    }

    /**
     * 执行一条语句。
     *
     * @param sql 语句
     * @throws SQLException 执行失败
     */
    protected void execute(String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * 执行查询，取第一行第一列的数值。
     *
     * @param sql 查询
     * @return 数值
     * @throws SQLException 查询失败
     */
    protected long number(String sql) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }
}
