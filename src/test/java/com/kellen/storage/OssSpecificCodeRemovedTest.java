package com.kellen.storage;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 上传下载统一走 X File Storage：阿里云 OSS 专用的静态配置与直传工具已删除，三家 SDK 只作统一存储的驱动。
 * MinIO 客户端与 X File Storage 的 Spring 装配也已删除，S3 兼容存储走 AWS SDK v2，平台由调用方自己装配。
 */
class OssSpecificCodeRemovedTest {

    @Test
    void ossOnlyClassesAreGone() {
        for (String name : List.of("com.kellen.aliyun.Oss", "com.kellen.aliyun.AliyunKey",
                "com.kellen.aliyun.oss.token.OssTokenProperties", "com.kellen.aliyun.oss.token.OssTokenUtils",
                "com.kellen.aliyun.oss.token.OssUploadPolicy")) {
            assertThatThrownBy(() -> Class.forName(name)).as(name).isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void vendorSdksStayAsUnifiedStorageDrivers() {
        for (String name : List.of("org.dromara.x.file.storage.core.platform.AliyunOssFileStorage",
                "org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorage",
                "org.dromara.x.file.storage.core.platform.TencentCosFileStorage",
                "com.aliyun.oss.OSS", "software.amazon.awssdk.services.s3.S3Client", "com.qcloud.cos.COSClient")) {
            assertThatCode(() -> Class.forName(name)).as(name).doesNotThrowAnyException();
        }
    }

    @Test
    void minioIsNotOnTheClasspath() {
        assertThatThrownBy(() -> Class.forName("io.minio.MinioClient")).isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void springAssemblyIsGone() {
        assertThatThrownBy(() -> Class.forName("com.kellen.storage.ObjectStorageConfig"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void adapterIsNotASpringBean() {
        assertThat(PrivateObjectStorageService.class.getAnnotations())
                .extracting(annotation -> annotation.annotationType().getName())
                .doesNotContain("org.springframework.stereotype.Service");
    }
}
