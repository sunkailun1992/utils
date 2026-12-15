package com.kellen.storage;

import com.kellen.test.containers.SharedRustFs;
import com.kellen.test.containers.SharedRustFs.RustFsConnection;
import com.kellen.test.containers.TestSecrets;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageProperties;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.FileStorageServiceBuilder;
import org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorage;
import org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorageClientFactory;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * utils 存储适配层在真实的 S3 兼容存储（RustFS）上的往返：上传、查存在、签名地址读回、拒绝未签名与改过签名的请求、删除。
 * 平台按调用方的接法装配：现成的 S3 客户端与预签名器（路径式访问）包进 X File Storage 的 AWS SDK v2 平台。
 */
@Testcontainers(disabledWithoutDocker = true)
class S3CompatibleStorageIT {

    private static final String PLATFORM = "s3-compatible-it";
    private static final String SIGNATURE_PARAM = "X-Amz-Signature=";
    private static final long VIEW_SECONDS = 300;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void storageRoundTripOnRustFs() throws Exception {
        RustFsConnection rustfs = SharedRustFs.shared();
        String bucket = TestSecrets.name("it-");
        String objectKey = "github/" + TestSecrets.name("owner-") + "/note.txt";
        byte[] content = TestSecrets.name("content-").getBytes(StandardCharsets.UTF_8);
        try (S3Client client = s3Client(rustfs); S3Presigner presigner = presigner(rustfs)) {
            FileStorageService files = fileStorage(rustfs, bucket, client, presigner);
            // 写入之前先确认平台指向本次新建的随机桶，不会碰到别的桶。
            assertThat(((AmazonS3V2FileStorage) files.getFileStorage(PLATFORM)).getBucketName()).isEqualTo(bucket);
            client.createBucket(request -> request.bucket(bucket));
            PrivateObjectStorageService storage = new PrivateObjectStorageService(files);

            storage.putObject(objectKey, "text/plain", content.length, new ByteArrayInputStream(content));
            storage.verifyObjectExists(objectKey);

            URI signed = storage.signedViewUri(objectKey, VIEW_SECONDS);
            HttpResponse<byte[]> response = get(signed.toString());
            assertThat(response.statusCode()).as("签名地址").isEqualTo(200);
            assertThat(response.body()).isEqualTo(content);
            assertThat(get(rustfs.endpoint() + "/" + bucket + "/" + objectKey).statusCode()).as("不带签名").isEqualTo(403);
            assertThat(get(tamper(signed.toString())).statusCode()).as("改过签名").isEqualTo(403);

            int slash = objectKey.lastIndexOf('/');
            assertThat(files.delete(new FileInfo().setPlatform(PLATFORM).setBasePath("")
                    .setPath(objectKey.substring(0, slash + 1)).setFilename(objectKey.substring(slash + 1)))).isTrue();
            assertThatThrownBy(() -> storage.verifyObjectExists(objectKey))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("文件尚未上传成功");
        }
    }

    private static S3Client s3Client(RustFsConnection rustfs) {
        return S3Client.builder()
                .endpointOverride(URI.create(rustfs.endpoint()))
                .region(Region.of(rustfs.region()))
                .credentialsProvider(credentials(rustfs))
                .forcePathStyle(true)
                .httpClientBuilder(Apache5HttpClient.builder())
                .build();
    }

    private static S3Presigner presigner(RustFsConnection rustfs) {
        return S3Presigner.builder()
                .endpointOverride(URI.create(rustfs.endpoint()))
                .region(Region.of(rustfs.region()))
                .credentialsProvider(credentials(rustfs))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static StaticCredentialsProvider credentials(RustFsConnection rustfs) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(rustfs.accessKey(), rustfs.secretKey()));
    }

    private static FileStorageService fileStorage(RustFsConnection rustfs, String bucket, S3Client client,
            S3Presigner presigner) {
        FileStorageProperties.AmazonS3V2Config config = new FileStorageProperties.AmazonS3V2Config();
        config.setPlatform(PLATFORM);
        config.setAccessKey(rustfs.accessKey()).setSecretKey(rustfs.secretKey()).setRegion(rustfs.region())
                .setEndPoint(rustfs.endpoint()).setBucketName(bucket).setBasePath("");

        AmazonS3V2FileStorageClientFactory.AmazonS3V2Client wrapped =
                new AmazonS3V2FileStorageClientFactory.AmazonS3V2Client(rustfs.accessKey(), rustfs.secretKey(),
                        rustfs.region(), rustfs.endpoint());
        wrapped.setClient(client);
        wrapped.setPresigner(presigner);
        AmazonS3V2FileStorageClientFactory factory = new AmazonS3V2FileStorageClientFactory(config);
        factory.setClient(wrapped);

        FileStorageProperties properties = new FileStorageProperties().setDefaultPlatform(PLATFORM);
        return FileStorageServiceBuilder.create(properties).useDefault()
                .addFileStorage(new AmazonS3V2FileStorage(config, factory))
                .build();
    }

    /** 把 {@code X-Amz-Signature} 的最后一位换成别的十六进制字符，其余不动。 */
    private static String tamper(String signed) {
        assertThat(signed).contains(SIGNATURE_PARAM);
        int start = signed.indexOf(SIGNATURE_PARAM) + SIGNATURE_PARAM.length();
        int end = signed.indexOf('&', start);
        if (end < 0) {
            end = signed.length();
        }
        char last = signed.charAt(end - 1);
        return signed.substring(0, end - 1) + (last == '0' ? '1' : '0') + signed.substring(end);
    }

    private static HttpResponse<byte[]> get(String url) throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }
}
