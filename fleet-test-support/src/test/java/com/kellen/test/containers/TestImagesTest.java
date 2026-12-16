package com.kellen.test.containers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

class TestImagesTest {

    @ParameterizedTest
    @EnumSource(TestImages.class)
    void everyImageIsPinnedToVersionAndDigest(TestImages image) {
        assertThat(image.reference()).matches("^[a-z0-9./-]+:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}$");
    }

    @Test
    void versionsMatchSpec() {
        assertThat(version(TestImages.POSTGRESQL)).startsWith("18.");
        assertThat(version(TestImages.ROCKETMQ)).isEqualTo("5.5.0");
        assertThat(version(TestImages.NACOS)).isEqualTo("v3.3.0");
        // Docker Hub 没有 2.7.0 标签，按 NAS 上同版本镜像的多架构摘要固定（台账 Task 1 的取舍）。
        assertThat(version(TestImages.SEATA)).isEqualTo("2.7.0");
        assertThat(version(TestImages.KEYCLOAK)).isEqualTo("26.8.2");
        assertThat(version(TestImages.OPENBAO)).isEqualTo("2.7.3");
        assertThat(version(TestImages.RUSTFS)).isEqualTo("1.0.7");
        assertThat(version(TestImages.REDIS)).isEqualTo("7.4.7");
        assertThat(version(TestImages.TOXIPROXY)).isEqualTo("2.13.0");
    }

    @ParameterizedTest
    @EnumSource(TestImages.class)
    void imageNameKeepsDigest(TestImages image) {
        DockerImageName name = image.imageName();

        assertThat(name.asCanonicalNameString()).contains("@sha256:").endsWith(digest(image));
        // 模块容器（PostgreSQLContainer、KeycloakContainer）构造时按仓库名核对兼容；“仓库名:版本@摘要”会让仓库名带上版本而核对失败。
        name.assertValid();
        assertThat(name.isCompatibleWith(DockerImageName.parse(repository(image)))).isTrue();
    }

    private static String version(TestImages image) {
        String reference = image.reference();
        int at = reference.indexOf('@');
        return reference.substring(reference.lastIndexOf(':', at) + 1, at);
    }

    private static String repository(TestImages image) {
        String reference = image.reference();
        return reference.substring(0, reference.lastIndexOf(':', reference.indexOf('@')));
    }

    private static String digest(TestImages image) {
        return image.reference().substring(image.reference().indexOf('@') + 1);
    }
}
