package com.kellen.test.containers;

import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.Resource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

/**
 * 真库测试的基类：连 {@link SharedPostgres} 的共用库，每个测试独占一个随机 schema，结束时只删自己的 schema。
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
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 删本测试的 schema 并关闭连接。
     *
     * @throws Exception 删除或关闭失败
     */
    @AfterEach
    protected void removeOnlyOwnSchema() throws Exception {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 在一个事务里执行一段 SQL 文本。
     *
     * @param resource SQL 文本
     * @throws SQLException 执行失败
     */
    protected void script(Resource resource) throws SQLException {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 在本测试的 schema 上执行 {@code classpath:db/migration} 的 Flyway 迁移。
     *
     * @param target 迁到的版本；为 null 时迁到最新
     * @return Flyway 迁移结果
     */
    protected MigrateResult migrate(String target) {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 已成功应用的迁移版本。
     *
     * @return 版本，按执行顺序
     * @throws SQLException 查询失败
     */
    protected List<String> appliedVersions() throws SQLException {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 本测试 schema 里某张表的全部列名。
     *
     * @param table 表名
     * @return 列名，按列序
     * @throws SQLException 查询失败
     */
    protected Set<String> columns(String table) throws SQLException {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 执行查询，取每行第一列。
     *
     * @param sql 查询
     * @return 第一列的值
     * @throws SQLException 查询失败
     */
    protected List<String> strings(String sql) throws SQLException {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 执行一条语句。
     *
     * @param sql 语句
     * @throws SQLException 执行失败
     */
    protected void execute(String sql) throws SQLException {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 执行查询，取第一行第一列的数值。
     *
     * @param sql 查询
     * @return 数值
     * @throws SQLException 查询失败
     */
    protected long number(String sql) throws SQLException {
        throw new UnsupportedOperationException("尚未实现");
    }
}
