package com.kellen.test.containers;

/**
 * 每个 JVM 一份的 Seata TC（事务协调器），用 file 模式：配置、注册与事务会话都在容器里，不连 Nacos，也不要数据库。
 *
 * <p>第一次调用 {@link #shared()} 时启动，之后各测试类共用；不开 reuse，进程结束由 Ryuk 清理。
 * 启动失败会记住，后面的调用直接报同一个原因，不再重试。客户端把 {@link SeataConnection#grouplist()}
 * 填进 {@code service.default.grouplist}。</p>
 */
public final class SharedSeata {

    private SharedSeata() {
    }

    /**
     * 取共用的 Seata TC，还没启动就先启动。
     *
     * @return 连接信息
     */
    public static synchronized SeataConnection shared() {
        throw new UnsupportedOperationException("SharedSeata 尚未实现");
    }

    /**
     * 共用 Seata TC 的连接信息。
     *
     * @param grouplist TC 的 {@code 主机:端口}，端口是映射到宿主机的 8091
     */
    public record SeataConnection(String grouplist) {
    }
}
