package com.kellen.security.identity;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * utils 的运行时类路径上 BouncyCastle 只能有 jdk18on 一套（2026-12-04 各服务证书续期全部失败的回归测试）。
 *
 * <p>腾讯 COS SDK（cos_api 5.6.x）还依赖已停更的 {@code bcprov-jdk15on} 1.70（BouncyCastle 1.71 起改名 jdk18on）。它与
 * {@code bcprov/bcutil-jdk18on} 同包同类、坐标不同，Gradle 不当冲突处理；IDEA 与 Spring Boot 胖包里它排在 bcutil 前面时，
 * 旧的 {@code MiscObjectIdentifiers} 遮住新版，bcpkix 1.85 的 {@code JcaContentSignerBuilder} 初始化失败，续期生成 CSR 一直报
 * {@code NoClassDefFoundError}，证书到期后服务间 mTLS 全部断开。</p>
 */
class BouncyCastleClasspathTest {

    @Test
    void runtimeClasspathCarriesNoLegacyJdk15onBouncyCastle() {
        List<String> legacy = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(entry -> new File(entry).getName())
                .filter(name -> name.matches("bc[a-z0-9]*-jdk1[45]on-.*\\.jar"))
                .toList();
        assertThat(legacy).isEmpty();
    }

    @Test
    void renewalCertificateSigningRequestIsBuiltOnTheRuntimeClasspath() {
        byte[] pem = CertificateSigningRequests.pem(CertificateSigningRequests.newKeyPair(),
                SpiffeId.forService("github-dev", "ai"), "ai.github-dev.internal", "ai");
        assertThat(new String(pem, StandardCharsets.US_ASCII)).startsWith("-----BEGIN CERTIFICATE REQUEST-----");
    }
}
