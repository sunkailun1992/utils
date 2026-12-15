package com.kellen.test.containers;

import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;

import java.util.function.UnaryOperator;

/**
 * 镜像地址改写：环境变量 {@code FLEET_TEST_REGISTRY_PREFIX} 不为空时，所有容器镜像（含 Ryuk）改从这个镜像仓库拉，
 * 用于与公网隔离的本地化部署（内网镜像仓库预先同步 {@link TestImages} 里的摘要）。
 *
 * <p>改写为 {@code <前缀>/<去掉原仓库主机的仓库名>}，版本标签或摘要原样保留；变量为空时原样返回。
 * 由类路径上的 {@code testcontainers.properties}（{@code image.substitutor}）注册给 Testcontainers。</p>
 */
public class FleetImageNameSubstitutor extends ImageNameSubstitutor {

    static final String PREFIX_VARIABLE = "FLEET_TEST_REGISTRY_PREFIX";

    private final UnaryOperator<String> environment;

    /**
     * Testcontainers 按类名反射创建时用的构造函数：读进程环境变量。
     */
    public FleetImageNameSubstitutor() {
        this(System::getenv);
    }

    FleetImageNameSubstitutor(UnaryOperator<String> environment) {
        this.environment = environment;
    }

    @Override
    public DockerImageName apply(DockerImageName original) {
        String prefix = environment.apply(PREFIX_VARIABLE);
        if (prefix == null || prefix.isBlank()) {
            return original;
        }
        String registry = prefix.strip().replaceAll("/+$", "");
        String version = original.getVersionPart();
        String separator = version.startsWith("sha256:") ? "@" : ":";
        return DockerImageName.parse(registry + "/" + original.getRepository() + separator + version);
    }

    @Override
    protected String getDescription() {
        return "fleet registry prefix (" + PREFIX_VARIABLE + ")";
    }
}
