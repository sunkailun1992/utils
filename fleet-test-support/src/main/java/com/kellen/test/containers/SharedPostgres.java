package com.kellen.test.containers;

import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * 每个 JVM 一份的 PostgreSQL：库名 {@value #DATABASE}（满足 {@link PostgresqlSchemaFixture} 的库名守卫），
 * 用户 {@value #USERNAME}，口令每次随机。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试。Spring 上下文测试用 {@code @DynamicPropertySource}
 * 接这里的连接信息，不用 {@code @Container}：它会在测试类结束时停掉共用容器。</p>
 */
public final class SharedPostgres {

    /** 共用库的库名。 */
    public static final String DATABASE = "fleet_pg_test_container";

    /** 共用库的用户名。 */
    public static final String USERNAME = "fleet_test";

    /** 另建库的库名直接拼进 SQL：只收小写字母、数字与下划线，字母或下划线开头，最长 63（PostgreSQL 标识符上限）。 */
    private static final Pattern DATABASE_NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    private static PostgreSQLContainer container;
    private static PostgresConnection connection;
    private static RuntimeException startFailure;

    private SharedPostgres() {
    }

    /**
     * 取共用的 PostgreSQL，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized PostgresConnection shared() {
        if (startFailure != null) {
            throw new IllegalStateException("共用 PostgreSQL 在本 JVM 里已经启动失败过，原因见 cause", startFailure);
        }
        if (connection == null) {
            try {
                connection = start();
            } catch (RuntimeException e) {
                startFailure = e;
                throw e;
            }
        }
        return connection;
    }

    /**
     * 在共用容器里另建一个库，例如 Seata 的业务库。库名不合规时在启动容器之前就拒绝。
     *
     * @param name 库名：小写字母或下划线开头，只含小写字母、数字与下划线，不超过 63 个字符
     * @return 新库的 JDBC 地址，用户名与口令同 {@link #shared()}
     */
    public static synchronized String createDatabase(String name) {
        if (name == null || !DATABASE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("库名须为小写字母或下划线开头、只含小写字母数字与下划线，且不超过 63 个字符");
        }
        PostgresConnection postgres = shared();
        Properties properties = new Properties();
        properties.setProperty("user", postgres.username());
        properties.setProperty("password", postgres.password());
        try (Connection admin = DriverManager.getConnection(postgres.jdbcUrl(), properties);
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException("在共用 PostgreSQL 里建库 " + name + " 失败", e);
        }
        return jdbcUrl(name);
    }

    /**
     * 容器日志，供测试核对里面没有凭据；还没启动就先启动。
     *
     * @return 容器日志
     */
    public static synchronized String logs() {
        shared();
        return container.getLogs();
    }

    private static PostgresConnection start() {
        String password = TestSecrets.password();
        PostgreSQLContainer postgres = new PostgreSQLContainer(
                TestImages.POSTGRESQL.imageName().asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(USERNAME)
                .withPassword(password);
        try {
            postgres.start();
        } catch (RuntimeException e) {
            postgres.stop();
            throw e;
        }
        container = postgres;
        return new PostgresConnection(postgres.getJdbcUrl(), USERNAME, password);
    }

    /** 与 {@link PostgreSQLContainer#getJdbcUrl()} 同样的写法，只换库名。 */
    private static String jdbcUrl(String database) {
        return "jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + database;
    }

    /**
     * 共用库的连接信息。
     *
     * @param jdbcUrl  宿主上可达的 JDBC 地址
     * @param username 用户名
     * @param password 口令，{@link #toString()} 里隐去
     */
    public record PostgresConnection(String jdbcUrl, String username, String password) {

        @Override
        public String toString() {
            return "PostgresConnection[jdbcUrl=" + jdbcUrl + ", username=" + username + ", password=<hidden>]";
        }
    }
}
