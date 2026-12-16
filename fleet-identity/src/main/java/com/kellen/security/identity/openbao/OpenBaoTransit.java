package com.kellen.security.identity.openbao;

import com.kellen.security.identity.IdentityProperties;
import com.kellen.security.identity.WorkloadIdentitySource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.vault.client.VaultResponses;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;
import org.springframework.web.client.HttpStatusCodeException;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OpenBao Transit 的签名客户端（设计第三期，计划取舍 2）。
 *
 * <ul>
 *   <li>签名走通用写接口 {@code <挂载点>/sign/<钥名>}，请求带签名输入的标准 Base64、{@code hash_algorithm=sha2-256}、
 *       {@code marshaling_algorithm=jws} 与显式的 {@code key_version}。Spring Vault 的 {@code VaultTransitOperations#sign}
 *       没有后两项，返回值也丢掉 {@code key_version}，所以不用它。</li>
 *   <li>返回的 {@code vault:v<N>:<Base64URL 的 R‖S>} 去掉前缀就是 JWS 第三段，不做 DER 转码；{@code N} 与返回的
 *       {@code key_version} 都要等于请求的版本，解码后必须正好 64 字节，否则当作不可用。</li>
 *   <li>读钥走 {@code <挂载点>/keys/<钥名>}，取各版本的公钥（PEM）与创建时间。</li>
 *   <li>签名记 Timer {@code fleet.identity.transit.sign}，标签 {@code result} 取 {@code success} 或 {@code failure}。</li>
 * </ul>
 */
public final class OpenBaoTransit implements TransitOperations, AutoCloseable {

    /** 签名耗时与结果。 */
    public static final String SIGN_TIMER = "fleet.identity.transit.sign";

    private static final int ES256_SIGNATURE_BYTES = 64;

    private static final int P256_FIELD_BITS = 256;

    private static final Pattern SIGNATURE = Pattern.compile("vault:v(\\d{1,9}):([A-Za-z0-9_-]+)");

    private final Supplier<VaultOperations> operations;

    private final String mount;

    private final MeterRegistry registry;

    private final AutoCloseable resources;

    /**
     * 单元测试用：直接给出操作入口。
     *
     * @param operations 每次调用时取当前的 Vault 操作
     * @param mount      Transit 挂载点
     * @param registry   指标注册表
     */
    OpenBaoTransit(Supplier<VaultOperations> operations, String mount, MeterRegistry registry) {
        this(operations, mount, registry, () -> {
        });
    }

    private OpenBaoTransit(Supplier<VaultOperations> operations, String mount, MeterRegistry registry, AutoCloseable resources) {
        this.operations = operations;
        this.mount = mount;
        this.registry = registry;
        this.resources = resources;
    }

    /**
     * 以证书认证登录指定角色，返回 Transit 客户端。会话到期前续期、续不上就重新登录，换证后用新证书重新登录；
     * 构造时先登录一次，失败只记 WARN，第一次签名或读钥时再登录。
     *
     * @param properties 服务身份配置：OpenBao 地址、证书认证与 Transit 的挂载点、服务器身份；登录和签名都按 Transit 自己的超时
     *                   （{@code fleet.security.identity.openbao.transit.*}，缺省连接 1 秒、读 2 秒），不用领证书的那两个
     * @param source     身份来源：登录出示它的当前证书，并订阅换证；信任域取自当前身份
     * @param role       证书认证的角色名，例如 {@code user-tts}
     * @param registry   指标注册表，生产传 {@code Metrics.globalRegistry}（同 {@code IdentityMetrics}）
     * @return Transit 客户端，用完调 {@link #close()}
     */
    public static OpenBaoTransit login(IdentityProperties properties, WorkloadIdentitySource source, String role,
                                       MeterRegistry registry) {
        IdentityProperties.OpenBao openBao = properties.getOpenbao();
        if (openBao.getUri() == null || !"https".equalsIgnoreCase(openBao.getUri().getScheme())) {
            throw new IllegalStateException("fleet.security.identity.openbao.uri 未配置或不是 https：" + openBao.getUri());
        }
        OpenBaoSettings settings = OpenBaoSettings.forTransit(openBao, source.current().id().trustDomain());
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("fleet-openbao-session-");
        scheduler.setDaemon(true);
        scheduler.initialize();
        OpenBaoSession session;
        try {
            session = new OpenBaoSession(settings, source, role, scheduler);
        } catch (RuntimeException e) {
            scheduler.shutdown();
            throw e;
        }
        return new OpenBaoTransit(session::operations, openBao.getTransitMount(), registry, () -> {
            session.close();
            scheduler.shutdown();
        });
    }

    @Override
    public byte[] signJws(String key, int version, byte[] signingInput) {
        if (version < 1) {
            throw new IllegalArgumentException("Transit 钥的版本从 1 起，签名必须指定版本：" + version);
        }
        Timer.Sample sample = Timer.start(registry);
        String result = "failure";
        try {
            byte[] signature = sign(key, version, signingInput);
            result = "success";
            return signature;
        } finally {
            sample.stop(Timer.builder(SIGN_TIMER)
                    .description("经 OpenBao Transit 签名的耗时与结果")
                    .tag("result", result)
                    .publishPercentileHistogram()
                    .register(registry));
        }
    }

    @Override
    public TransitKey readKey(String key) {
        VaultResponse response;
        try {
            response = operations.get().read(mount + "/keys/" + key);
        } catch (RuntimeException e) {
            throw unavailable("读钥 " + key, e);
        }
        if (response == null) {
            throw new TransitUnavailableException("OpenBao Transit 里没有钥 " + key);
        }
        Map<String, Object> data = data(response, "读钥 " + key);
        try {
            int latest = integer(data.get("latest_version"));
            if (!(data.get("keys") instanceof Map<?, ?> keys) || keys.isEmpty()) {
                throw new TransitUnavailableException("OpenBao Transit 读钥 " + key + " 没有返回各版本");
            }
            SortedMap<Integer, TransitKeyVersion> versions = new TreeMap<>();
            for (Map.Entry<?, ?> entry : keys.entrySet()) {
                int version = Integer.parseInt(String.valueOf(entry.getKey()));
                versions.put(version, version(key, version, entry.getValue()));
            }
            if (!versions.containsKey(latest)) {
                throw new TransitUnavailableException("OpenBao Transit 钥 " + key + " 的最新版本 " + latest + " 不在返回的各版本里");
            }
            return new TransitKey(key, latest, versions);
        } catch (TransitUnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransitUnavailableException("OpenBao Transit 读钥 " + key + " 的返回无法解析：" + e.getMessage(), e);
        }
    }

    /**
     * 停掉会话：吊销令牌、关闭客户端与调度器。
     */
    @Override
    public void close() {
        try {
            resources.close();
        } catch (Exception e) {
            throw new IllegalStateException("关闭 OpenBao Transit 会话失败", e);
        }
    }

    private byte[] sign(String key, int version, byte[] signingInput) {
        Map<String, Object> body = Map.of(
                "input", Base64.getEncoder().encodeToString(signingInput),
                "hash_algorithm", "sha2-256",
                "marshaling_algorithm", "jws",
                "key_version", version);
        VaultResponse response;
        try {
            response = operations.get().write(mount + "/sign/" + key, body);
        } catch (RuntimeException e) {
            throw unavailable("签名（钥 " + key + " v" + version + "）", e);
        }
        Map<String, Object> data = data(response, "签名");
        Matcher matcher = data.get("signature") instanceof String signature ? SIGNATURE.matcher(signature) : null;
        if (matcher == null || !matcher.matches()) {
            throw new TransitUnavailableException("OpenBao Transit 返回的签名格式不对（钥 " + key + " v" + version + "）");
        }
        int signed = Integer.parseInt(matcher.group(1));
        int reported;
        try {
            reported = integer(data.get("key_version"));
        } catch (RuntimeException e) {
            throw new TransitUnavailableException("OpenBao Transit 签名没有返回 key_version（钥 " + key + "）", e);
        }
        if (signed != version || reported != version) {
            throw new TransitUnavailableException("OpenBao Transit 用的版本与请求的不同：请求 v" + version + "，签名前缀 v" + signed
                    + "，key_version " + reported);
        }
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(matcher.group(2));
        } catch (IllegalArgumentException e) {
            throw new TransitUnavailableException("OpenBao Transit 返回的签名不是 Base64URL（钥 " + key + "）", e);
        }
        if (raw.length != ES256_SIGNATURE_BYTES) {
            throw new TransitUnavailableException("OpenBao Transit 返回的签名是 " + raw.length + " 字节，ES256 的 R‖S 应为 64 字节"
                    + "（钥 " + key + " 的类型是不是 ecdsa-p256，marshaling_algorithm 是不是 jws）");
        }
        return raw;
    }

    private static TransitKeyVersion version(String key, int version, Object value) {
        if (!(value instanceof Map<?, ?> fields)) {
            throw new TransitUnavailableException("OpenBao Transit 钥 " + key + " v" + version + " 不是非对称钥（应为 ecdsa-p256）");
        }
        if (!(fields.get("public_key") instanceof String pem) || pem.isBlank()) {
            throw new TransitUnavailableException("OpenBao Transit 钥 " + key + " v" + version + " 没有公钥");
        }
        if (!(fields.get("creation_time") instanceof String created) || created.isBlank()) {
            throw new TransitUnavailableException("OpenBao Transit 钥 " + key + " v" + version + " 没有创建时间");
        }
        return new TransitKeyVersion(version, OffsetDateTime.parse(created).toInstant(), publicKey(key, version, pem));
    }

    private static ECPublicKey publicKey(String key, int version, String pem) {
        String base64 = pem.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", "").replaceAll("\\s", "");
        try {
            if (KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)))
                    instanceof ECPublicKey ec && ec.getParams().getCurve().getField().getFieldSize() == P256_FIELD_BITS) {
                return ec;
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new TransitUnavailableException("OpenBao Transit 钥 " + key + " v" + version + " 的公钥无法解析", e);
        }
        throw new TransitUnavailableException("OpenBao Transit 钥 " + key + " v" + version + " 不是 P-256 公钥");
    }

    private static Map<String, Object> data(VaultResponse response, String what) {
        Map<String, Object> data = response == null ? null : response.getData();
        if (data == null) {
            throw new TransitUnavailableException("OpenBao Transit " + what + "没有返回 data");
        }
        return data;
    }

    private static int integer(Object value) {
        if (value instanceof Number number && number.longValue() == number.intValue()) {
            return number.intValue();
        }
        if (value instanceof String text) {
            return Integer.parseInt(text);
        }
        throw new IllegalArgumentException("不是整数：" + value);
    }

    /** 非 2xx 带上状态码与 OpenBao 的原话（例如策略不许时的 403 permission denied），其余带异常说明。 */
    private static TransitUnavailableException unavailable(String what, RuntimeException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpStatusCodeException http) {
                return new TransitUnavailableException("OpenBao Transit " + what + "返回 " + http.getStatusCode().value() + "："
                        + VaultResponses.getError(http.getResponseBodyAsString()), e);
            }
        }
        return new TransitUnavailableException("OpenBao Transit " + what + "失败：" + e.getMessage(), e);
    }
}
