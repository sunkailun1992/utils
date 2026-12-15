package com.kellen.test.containers;

import com.kellen.test.containers.SharedRustFs.RustFsConnection;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageProperties;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.FileStorageServiceBuilder;
import org.dromara.x.file.storage.core.constant.Constant;
import org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorage;
import org.dromara.x.file.storage.core.platform.AmazonS3V2FileStorageClientFactory;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 共用 RustFS 的探针：x-file-storage 的 AWS SDK v2 平台能上传、查存在、按预签名地址读回、删除；
 * 匿名与改过签名的请求被拒；SDK 默认的上传校验和被接受；容器日志里没有凭据。
 */
@Testcontainers(disabledWithoutDocker = true)
class SharedRustFsIT {

    private static final String PLATFORM = "rustfs-it";
    private static final String SIGNATURE_PARAM = "X-Amz-Signature=";
    private static final Duration PRESIGN_TTL = Duration.ofMinutes(5);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void fileStorageRoundTripWithPresignedGet() throws Exception {
        RustFsConnection rustfs = SharedRustFs.shared();
        String bucket = TestSecrets.name("it-");
        byte[] content = TestSecrets.name("content-").getBytes(StandardCharsets.UTF_8);
        try (S3Client client = s3Client(rustfs, rustfs.secretKey()); S3Presigner presigner = presigner(rustfs)) {
            client.createBucket(request -> request.bucket(bucket));
            FileStorageService files = fileStorage(rustfs, bucket, client, presigner);

            FileInfo info = files.of(content).setPath("probe/").setSaveFilename("object.txt")
                    .setContentType("text/plain").upload();
            assertThat(info).isNotNull();
            assertThat(files.exists(info)).isTrue();

            String url = files.generatePresignedUrl(PLATFORM).setPath(info.getPath()).setFilename(info.getFilename())
                    .setMethod(Constant.GeneratePresignedUrl.Method.GET)
                    .setExpiration(new Date(System.currentTimeMillis() + PRESIGN_TTL.toMillis()))
                    .generatePresignedUrl().getUrl();
            HttpResponse<byte[]> response = get(url);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(content);

            assertThat(files.delete(info)).isTrue();
            assertThat(files.exists(info)).isFalse();
        }
    }

    @Test
    void anonymousAndTamperedRequestsAreDenied() throws Exception {
        RustFsConnection rustfs = SharedRustFs.shared();
        String bucket = TestSecrets.name("it-");
        try (S3Client client = s3Client(rustfs, rustfs.secretKey()); S3Presigner presigner = presigner(rustfs)) {
            client.createBucket(request -> request.bucket(bucket));
            client.putObject(request -> request.bucket(bucket).key("private.txt"), RequestBody.fromString("private"));
            String presigned = presignGet(presigner, bucket, "private.txt");

            assertThat(get(rustfs.endpoint() + "/" + bucket + "/private.txt").statusCode()).as("匿名读").isEqualTo(403);
            assertThat(get(presigned).statusCode()).as("原样的预签名地址").isEqualTo(200);
            assertThat(get(tamper(presigned)).statusCode()).as("改过签名的预签名地址").isEqualTo(403);
        }
    }

    @Test
    void sdkDefaultChecksumUploadIsAccepted() {
        RustFsConnection rustfs = SharedRustFs.shared();
        String bucket = TestSecrets.name("it-");
        try (S3Client client = s3Client(rustfs, rustfs.secretKey())) {
            client.createBucket(request -> request.bucket(bucket));

            // 不改 requestChecksumCalculation：SDK 默认给每次上传算 CRC32，放在分块编码的尾部发出。
            PutObjectResponse response = client.putObject(request -> request.bucket(bucket).key("checksum.txt"),
                    RequestBody.fromString("checksum"));

            assertThat(response.eTag()).isNotBlank();
            assertThat(client.getObjectAsBytes(request -> request.bucket(bucket).key("checksum.txt")).asUtf8String())
                    .isEqualTo("checksum");
        }
    }

    @Test
    void containerLogsCarryNoSecret() throws Exception {
        RustFsConnection rustfs = SharedRustFs.shared();
        String bucket = TestSecrets.name("it-");
        // 先走一遍签名成功、签名被改与密钥错误的请求，让鉴权相关的日志都出现过，再核对。
        try (S3Client client = s3Client(rustfs, rustfs.secretKey()); S3Presigner presigner = presigner(rustfs);
                S3Client wrong = s3Client(rustfs, TestSecrets.password())) {
            client.createBucket(request -> request.bucket(bucket));
            client.putObject(request -> request.bucket(bucket).key("logs.txt"), RequestBody.fromString("logs"));
            get(tamper(presignGet(presigner, bucket, "logs.txt")));
            catchThrowable(wrong::listBuckets);
        }

        TestSecrets.assertAbsent(SharedRustFs.logs());
    }

    private static S3Client s3Client(RustFsConnection rustfs, String secretKey) {
        return S3Client.builder()
                .endpointOverride(URI.create(rustfs.endpoint()))
                .region(Region.of(rustfs.region()))
                .credentialsProvider(credentials(rustfs.accessKey(), secretKey))
                .forcePathStyle(true)
                .httpClientBuilder(Apache5HttpClient.builder())
                .build();
    }

    private static S3Presigner presigner(RustFsConnection rustfs) {
        return S3Presigner.builder()
                .endpointOverride(URI.create(rustfs.endpoint()))
                .region(Region.of(rustfs.region()))
                .credentialsProvider(credentials(rustfs.accessKey(), rustfs.secretKey()))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static StaticCredentialsProvider credentials(String accessKey, String secretKey) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey));
    }

    /** 与 utils 存储服务的接法一致：现成的 S3 客户端与预签名器包进 x-file-storage 的 AWS SDK v2 平台。 */
    private static FileStorageService fileStorage(RustFsConnection rustfs, String bucket, S3Client client,
            S3Presigner presigner) {
        FileStorageProperties.AmazonS3V2Config config = new FileStorageProperties.AmazonS3V2Config();
        config.setPlatform(PLATFORM);
        config.setAccessKey(rustfs.accessKey()).setSecretKey(rustfs.secretKey()).setRegion(rustfs.region())
                .setEndPoint(rustfs.endpoint()).setBucketName(bucket)
                .setDomain(rustfs.endpoint() + "/" + bucket + "/").setBasePath("it/");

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

    private static String presignGet(S3Presigner presigner, String bucket, String key) {
        String url = presigner.presignGetObject(request -> request.signatureDuration(PRESIGN_TTL)
                .getObjectRequest(get -> get.bucket(bucket).key(key))).url().toString();
        assertThat(url).contains(SIGNATURE_PARAM);
        return url;
    }

    /** 把 {@code X-Amz-Signature} 的最后一位换成别的十六进制字符，其余不动。 */
    private static String tamper(String presigned) {
        int start = presigned.indexOf(SIGNATURE_PARAM) + SIGNATURE_PARAM.length();
        int end = presigned.indexOf('&', start);
        if (end < 0) {
            end = presigned.length();
        }
        char last = presigned.charAt(end - 1);
        return presigned.substring(0, end - 1) + (last == '0' ? '1' : '0') + presigned.substring(end);
    }

    private static HttpResponse<byte[]> get(String url) throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }
}
