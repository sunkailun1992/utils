package com.kellen.test.containers;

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

    private SharedPostgres() {
    }

    /**
     * 取共用的 PostgreSQL，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized PostgresConnection shared() {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 在共用容器里另建一个库，例如 Seata 的业务库。
     *
     * @param name 库名
     * @return 新库的 JDBC 地址，用户名与口令同 {@link #shared()}
     */
    public static synchronized String createDatabase(String name) {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 容器日志，供测试核对里面没有凭据；还没启动就先启动。
     *
     * @return 容器日志
     */
    public static synchronized String logs() {
        throw new UnsupportedOperationException("尚未实现");
    }

    /**
     * 共用库的连接信息。
     *
     * @param jdbcUrl  宿主上可达的 JDBC 地址
     * @param username 用户名
     * @param password 口令
     */
    public record PostgresConnection(String jdbcUrl, String username, String password) {
    }
}
