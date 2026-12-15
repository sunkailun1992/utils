package com.kellen.test.containers;

import com.kellen.test.containers.SharedPostgres.PostgresConnection;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 共用 PostgreSQL 的探针：每个测试独占自己的 schema，删除只删自己的；同一容器里另建的库能连上；容器日志里没有口令。
 */
@Testcontainers(disabledWithoutDocker = true)
class SharedPostgresIT extends PostgresqlSchemaFixture {

    @Test
    void eachTestGetsItsOwnSchema() throws Exception {
        assertThat(strings("SELECT current_database()")).containsExactly(SharedPostgres.DATABASE);
        execute("CREATE TABLE probe (id int)");
        execute("INSERT INTO probe VALUES (1)");

        // 第二个夹具实例代表另一个测试：同名表建在它自己的 schema 里，互不冲突。
        PostgresqlSchemaFixture other = new PostgresqlSchemaFixture() {
        };
        other.createIsolatedSchema();
        try {
            assertThat(other.schema).isNotEqualTo(schema);
            other.execute("CREATE TABLE probe (id int)");
            assertThat(other.number("SELECT count(*) FROM probe")).isZero();
        } finally {
            other.removeOnlyOwnSchema();
        }

        assertThat(number("SELECT count(*) FROM probe")).as("另一个测试删的只是它自己的 schema").isEqualTo(1);
        assertThat(strings("SELECT schema_name FROM information_schema.schemata WHERE schema_name = '"
                + other.schema + "'")).isEmpty();
    }

    @Test
    void createdDatabaseIsReachable() throws Exception {
        String name = "fleet_pg_test_" + TestSecrets.name("db");
        String url = SharedPostgres.createDatabase(name);
        PostgresConnection postgres = SharedPostgres.shared();

        try (Connection created = connect(url, postgres.username(), postgres.password());
             var result = created.createStatement().executeQuery("SELECT current_database()")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo(name);
        }
    }

    @Test
    void containerLogsCarryNoSecret() {
        PostgresConnection postgres = SharedPostgres.shared();
        // 先走一遍口令错误的登录，让鉴权失败的日志出现过，再核对。
        assertThatThrownBy(() -> connect(postgres.jdbcUrl(), postgres.username(), TestSecrets.password()).close())
                .isInstanceOf(SQLException.class);

        TestSecrets.assertAbsent(SharedPostgres.logs());
    }

    private static Connection connect(String url, String username, String password) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "30");
        return DriverManager.getConnection(url, properties);
    }
}
