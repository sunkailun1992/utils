package com.kellen.storage;

import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageProperties;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorage;
import org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorageClientFactory;
import org.dromara.x.file.storage.core.platform.FileStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PrivateObjectStorageServiceTest {
    private final AmazonS3V2FileStorageClientFactory.AmazonS3V2Client client =
            mock(AmazonS3V2FileStorageClientFactory.AmazonS3V2Client.class);
    private final AmazonS3V2FileStorage platform = mock(AmazonS3V2FileStorage.class);
    private PrivateObjectStorageService storage;

    @BeforeEach
    void setUp() {
        when(platform.getPlatform()).thenReturn("private-s3");
        when(platform.getBasePath()).thenReturn("");
        when(platform.getBucketName()).thenReturn("private-files");
        when(platform.getClient()).thenReturn(client);
        storage = new PrivateObjectStorageService(service("private-s3", platform));
    }

    @Test
    void s3CompatibleUploadPolicyIsUnsupported() {
        // 真实的 S3 兼容平台，客户端指向没有服务监听的地址：判断在碰 SDK 之前做完，这个地址不会被访问。
        var config = new FileStorageProperties.AmazonS3V2Config();
        config.setPlatform("real-s3");
        config.setAccessKey("synthetic-access").setSecretKey("synthetic-secret").setRegion("us-east-1")
                .setEndPoint("http://127.0.0.1:9").setBucketName("private-files").setBasePath("");
        var real = new AmazonS3V2FileStorage(config, new AmazonS3V2FileStorageClientFactory(config));
        var s3 = new PrivateObjectStorageService(service("real-s3", real));

        assertThatThrownBy(() -> s3.createUploadPolicy("tenant-1/user-2", "image", "image/png", "logo.png",
                "github", 300, 300, 1024))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("不支持");
    }

    @Test
    void s3CompatiblePlatformIsConfigured() {
        assertThat(storage.configured()).isTrue();
    }

    @Test
    void existenceCheckUsesStoredPlatformAndExactObjectKey() {
        when(platform.exists(any())).thenReturn(true);
        storage.verifyObjectExists("private-s3", "github/user-1/file.png");
        var file = ArgumentCaptor.forClass(FileInfo.class);
        verify(platform).exists(file.capture());
        assertThat(file.getValue().getPath()).isEqualTo("github/user-1/");
        assertThat(file.getValue().getFilename()).isEqualTo("file.png");
        assertThat(file.getValue().getPlatform()).isEqualTo("private-s3");
    }

    @Test
    void unknownPlatformTraversalAndNonemptyBasePathFailBeforeSdkCalls() {
        assertThatThrownBy(() -> storage.verifyObjectExists("unknown", "github/file.png"))
                .isInstanceOf(IllegalStateException.class);
        for (String key : List.of("../file", "/file", "github/../file", "github\\file", "github//file", "file\n")) {
            assertThatThrownBy(() -> storage.verifyObjectExists(key)).isInstanceOf(IllegalArgumentException.class);
        }
        when(platform.getBasePath()).thenReturn("duplicated/");
        assertThatThrownBy(() -> storage.verifyObjectExists("github/file.png"))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(client);
    }

    private static FileStorageService service(String defaultPlatform, FileStorage platform) {
        var properties = new FileStorageProperties();
        properties.setDefaultPlatform(defaultPlatform);
        var files = new FileStorageService();
        files.setSelf(files);
        files.setProperties(properties);
        files.setFileStorageList(new CopyOnWriteArrayList<>(List.of(platform)));
        files.setAspectList(new CopyOnWriteArrayList<>());
        return files;
    }
}
