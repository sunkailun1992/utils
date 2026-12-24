import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;

/** 使用官方 SDK 在 --namespace 给出的命名空间校验或 CAS 发布，不输出内容或凭据。 */
public class GithubNacosConfigSync {
    public static void main(String[] args) throws Exception {
        List<String> options = List.of(args);
        boolean publish = options.contains("--publish");
        Path previous = options.contains("--previous")
                ? Path.of(args[options.indexOf("--previous") + 1]) : null;
        // 命名空间就是环境名，由 sync_nacos.py 按 --env 传入；这里不认识任何环境。
        String namespace = options.contains("--namespace") ? args[options.indexOf("--namespace") + 1] : "";
        if (!namespace.matches("[a-z](?:[a-z0-9-]{0,30}[a-z0-9])?")) {
            throw new IllegalArgumentException("缺少 --namespace 环境名，或写法不合规");
        }
        // 分组取渲染目录名：DEFAULT_GROUP，或唯一的跨分组特例 FLEET_SECURITY（见 nacos_groups.py）。
        String group = Path.of(args[0]).toAbsolutePath().normalize().getFileName().toString();
        if (!List.of("DEFAULT_GROUP", "FLEET_SECURITY").contains(group)) {
            throw new IllegalArgumentException("渲染目录名必须是 DEFAULT_GROUP 或 FLEET_SECURITY");
        }
        String server = System.getenv("GITHUB_NACOS_SERVER_ADDR");
        if (server == null || server.isBlank()) throw new IllegalArgumentException("缺少 Nacos server 配置");
        Properties properties = new Properties();
        properties.setProperty("serverAddr", server);
        properties.setProperty("namespace", namespace);
        properties.setProperty("enableRemoteSyncConfig", "true");
        // 发布与校验用 Nacos 管理员账号；服务账号只给服务。
        for (String key : List.of("username", "password")) {
            String value = System.getenv("GITHUB_NACOS_ADMIN_" + key.toUpperCase());
            if (value != null && !value.isBlank()) properties.setProperty(key, value);
        }
        ConfigService client = NacosFactory.createConfigService(properties);
        try (var stream = Files.list(Path.of(args[0]))) {
            for (Path file : stream.sorted().toList()) {
                String id = file.getFileName().toString();
                if (!id.endsWith(".yaml") && !id.endsWith(".yml")) continue;
                String expected = Files.readString(file);
                String before = client.getConfig(id, group, 5000);
                if (!expected.equals(before)) {
                    if (!publish) throw new IllegalStateException("远端配置不一致：" + id);
                    boolean accepted;
                    if (before == null) {
                        accepted = client.publishConfig(id, group, expected, "yaml");
                    } else {
                        if (previous == null || !before.equals(Files.readString(previous.resolve(id))))
                            throw new IllegalStateException("远端配置已变化或缺少已复核旧快照：" + id);
                        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                                .digest(before.getBytes(StandardCharsets.UTF_8)));
                        accepted = client.publishConfigCas(id, group, expected, md5, "yaml");
                    }
                    if (!accepted) throw new IllegalStateException("CAS 发布被拒绝：" + id);
                }
                String actual = null;
                for (int attempt = 0; attempt < 10; attempt++) {
                    actual = client.getConfig(id, group, 5000);
                    if (expected.equals(actual)) break;
                    Thread.sleep(200);
                }
                if (!expected.equals(actual)) throw new IllegalStateException("读回不一致：" + id);
                System.out.println("verified " + namespace + "/" + group + "/" + id);
            }
        } finally {
            client.shutDown();
        }
    }
}
