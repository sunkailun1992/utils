package com.kellen.test.containers;

import org.testcontainers.utility.DockerImageName;

/**
 * 容器测试用到的中间件镜像，每个都固定到版本与多架构清单摘要（linux/amd64 与 linux/arm64 都有）。
 *
 * <p>版本与 NAS 上运行的一致（Toxiproxy 只在测试里用，NAS 上没有），摘要用 {@code crane digest} 取得：前七个于 2026-12-15，
 * Redis 与 Toxiproxy 于 2026-12-16 补入，OpenBao 于 2026-12-28 换到 2.7.4。升级时版本与摘要一起改，
 * 并在同一提交里重新核对多架构。
 * 镜像地址经 {@link FleetImageNameSubstitutor} 可改到内网镜像仓库，摘要不变。</p>
 */
public enum TestImages {

    /** PostgreSQL 18，小版本与 NAS 相同。 */
    POSTGRESQL("postgres", "18.7", "sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328"),
    /** RocketMQ 5.5（NameServer、Broker、Proxy 同一镜像）。 */
    ROCKETMQ("apache/rocketmq", "5.5.0", "sha256:7e8f6c9dbd9df742ed26ba69c00d4ad69e2f86a56f3ca7782ff8144dd0798132"),
    /** Nacos 3.3（单机、内置 Derby）。 */
    NACOS("nacos/nacos-server", "v3.3.0", "sha256:bf18e41d09efd4e72edc46b010d42dca49f776421413cb2637be1fff0d6ef90f"),
    /**
     * Seata Server 2.7.0：Docker Hub 上没有 2.7.0 标签（最高 2.6.0），这是 NAS 上同版本镜像的摘要，
     * 镜像标签记的是 apache/incubator-seata 2.7.0 的构建；按摘要仍可从 Docker Hub 拉取。
     */
    SEATA("apache/seata-server", "2.7.0", "sha256:d71dd804c7438ee4dfdb984d923c110879a8375a951eeeac4d134de069648b2e"),
    /** Keycloak 26.8.2（NAS 上是同版本的预构建镜像）。 */
    KEYCLOAK("quay.io/keycloak/keycloak", "26.8.2", "sha256:8671e6d0c04be1cbad611282a4f01180c548af08a2b028686b00245e90c24406"),
    /** OpenBao 2.7.4。 */
    OPENBAO("openbao/openbao", "2.7.4", "sha256:6e7c059d654591ae0bc342e9d86d7f8e8c63ecc3353d1b7ea9087da302969908"),
    /** RustFS 1.0.7（S3 兼容对象存储，替换 MinIO）。 */
    RUSTFS("rustfs/rustfs", "1.0.7", "sha256:69bd3c4d8d79b74723bfd68c9fbd9085155d4d4b44a5a136d87502f3075cc68c"),
    /** Redis 7.4.7。 */
    REDIS("redis", "7.4.7", "sha256:976ab0f0939b78c06d802bcd3bea44c5142ea9a756a57b861e08819817f768c8"),
    /** Toxiproxy 2.13.0：只在测试里挡在中间件前面造卡住、断开，NAS 上没有。 */
    TOXIPROXY("ghcr.io/shopify/toxiproxy", "2.13.0",
            "sha256:5d3dae09bc185dcc5ff6cf43abf6062a4a720aff0c4306a471e773acdcd107aa");

    private final String repository;
    private final String version;
    private final String digest;

    TestImages(String repository, String version, String digest) {
        this.repository = repository;
        this.version = version;
        this.digest = digest;
    }

    /**
     * 给人看的完整引用：{@code 仓库名:版本@sha256:摘要}。
     *
     * @return 镜像引用
     */
    public String reference() {
        return repository + ":" + version + "@" + digest;
    }

    /**
     * 给 Testcontainers 用的镜像名：{@code 仓库名@sha256:摘要}。
     *
     * <p>不带版本标签：Testcontainers 把“仓库名:版本@摘要”整段当仓库名，模块容器按仓库名核对兼容时会失败。
     * 拉取按摘要，版本见 {@link #reference()}。</p>
     *
     * @return 固定到摘要的镜像名
     */
    public DockerImageName imageName() {
        return DockerImageName.parse(repository + "@" + digest);
    }
}
