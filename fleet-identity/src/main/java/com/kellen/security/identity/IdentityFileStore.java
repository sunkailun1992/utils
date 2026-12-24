package com.kellen.security.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 身份文件：{@code <根目录>/<信任域>/bundle.pem}，{@code <根目录>/<信任域>/<服务名>/} 下的 {@code cert.pem}、
 * {@code key.pem} 与 {@code approle.json}。目录 0700、文件 0600。信任包也可以另给一个私有目录之外的文件（它不是秘密；
 * 本类只管读，每次读出来都由调用方先按配置的指纹核对再用）；Kubernetes 里没有 {@code approle.json}，凭 Pod 的投射令牌取证。
 *
 * <p>换证书时先写同目录临时文件并刷盘，再原子改名并刷目录，先私钥后证书。两次改名之间读的人可能拿到新私钥配旧证书，所以同一进程里
 * 按服务目录加读写锁：读写这两个文件都经本类，读到的总是一对。进程外的读者（Spring Boot 证书包重载）有静默期，
 * 等两个文件都写完才读。两次改名之间进程崩溃或掉电，磁盘上会留下新私钥配旧证书，下次启动由
 * {@link RenewingWorkloadIdentitySource#start()} 按“不是一对”用 AppRole 重新取证。
 */
public class IdentityFileStore {

    private static final Logger log = LoggerFactory.getLogger(IdentityFileStore.class);

    private static final Map<Path, ReadWriteLock> LOCKS = new ConcurrentHashMap<>();

    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------");

    private static final Set<PosixFilePermission> PRIVATE_FILE = PosixFilePermissions.fromString("rw-------");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Path trustDomainDirectory;

    private final Path serviceDirectory;

    private final Path bundleFile;

    private final ReadWriteLock lock;

    private final FileSync sync;

    /**
     * 指定私有目录、信任域与服务名。
     *
     * @param root        私有目录
     * @param trustDomain 信任域
     * @param serviceName 服务名
     */
    public IdentityFileStore(Path root, String trustDomain, String serviceName) {
        this(root, trustDomain, serviceName, null, IdentityFileStore::fsync);
    }

    /**
     * 同上，信任包可以放在私有目录之外（Kubernetes 里由 ConfigMap 挂进来）。
     *
     * @param root        私有目录
     * @param trustDomain 信任域
     * @param serviceName 服务名
     * @param bundleFile  信任包文件；{@code null} 为私有目录里的 {@code <信任域>/bundle.pem}
     */
    public IdentityFileStore(Path root, String trustDomain, String serviceName, Path bundleFile) {
        this(root, trustDomain, serviceName, bundleFile, IdentityFileStore::fsync);
    }

    IdentityFileStore(Path root, String trustDomain, String serviceName, FileSync sync) {
        this(root, trustDomain, serviceName, null, sync);
    }

    private IdentityFileStore(Path root, String trustDomain, String serviceName, Path bundleFile, FileSync sync) {
        this.trustDomainDirectory = root.resolve(trustDomain).toAbsolutePath().normalize();
        this.serviceDirectory = trustDomainDirectory.resolve(serviceName);
        this.bundleFile = bundleFile == null ? trustDomainDirectory.resolve("bundle.pem") : bundleFile.toAbsolutePath().normalize();
        this.lock = LOCKS.computeIfAbsent(serviceDirectory, key -> new ReentrantReadWriteLock());
        this.sync = sync;
    }

    /** 把文件或目录刷到磁盘。 */
    @FunctionalInterface
    interface FileSync {

        void force(Path path, boolean directory) throws IOException;
    }

    /**
     * 信任包文件：{@code <根目录>/<信任域>/bundle.pem}，或构造时另给的那个。
     *
     * @return 信任包文件
     */
    public Path bundleFile() {
        return bundleFile;
    }

    /**
     * 证书链文件 {@code cert.pem}。
     *
     * @return 证书链文件
     */
    public Path certificateFile() {
        return serviceDirectory.resolve("cert.pem");
    }

    /**
     * 私钥文件 {@code key.pem}。
     *
     * @return 私钥文件
     */
    public Path privateKeyFile() {
        return serviceDirectory.resolve("key.pem");
    }

    /**
     * AppRole 凭据文件 {@code approle.json}。
     *
     * @return AppRole 凭据文件（只在 dev）
     */
    public Path appRoleFile() {
        return serviceDirectory.resolve("approle.json");
    }

    /**
     * 读出身份，不做校验（校验见 {@link WorkloadIdentityValidator}）。信任包也是这一次从磁盘读的、没有核对指纹：拿它当信任锚之前
     * 先 {@link WorkloadIdentityValidator#validateBundle}，此前核对过另一次读取不算数。
     *
     * @param expected 本服务的身份
     * @return 身份
     * @throws InvalidWorkloadIdentityException 文件缺失时原因为 {@code MISSING}
     */
    public WorkloadIdentity load(SpiffeId expected) {
        lock.readLock().lock();
        try {
            return new WorkloadIdentity(expected, Pem.certificates(read(certificateFile())),
                    Pem.privateKey(read(privateKeyFile())), Pem.certificates(read(bundleFile())));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 只读信任包（AppRole 取证时还没有当前证书）。
     *
     * @return 信任包
     * @throws InvalidWorkloadIdentityException 文件缺失时原因为 {@code MISSING}
     */
    public List<X509Certificate> loadBundle() {
        return Pem.certificates(read(bundleFile()));
    }

    /**
     * 原子替换证书与私钥（信任包由登记时写入，这里不动）。
     *
     * @param identity 新身份
     */
    public void store(WorkloadIdentity identity) {
        lock.writeLock().lock();
        try {
            createPrivateDirectory(trustDomainDirectory);
            createPrivateDirectory(serviceDirectory);
            replace(privateKeyFile(), identity.privateKeyPem());
            replace(certificateFile(), identity.chainPem());
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 读出 AppRole 凭据。
     *
     * @return AppRole 凭据；文件不存在时为空
     * @throws InvalidWorkloadIdentityException 文件缺字段时原因为 {@code MISSING}
     */
    public Optional<AppRoleCredential> loadAppRole() {
        if (!Files.exists(appRoleFile())) {
            return Optional.empty();
        }
        JsonNode json = JSON.readTree(read(appRoleFile()));
        String roleId = json.path("role_id").asString("");
        String secretId = json.path("secret_id").asString("");
        if (roleId.isBlank() || secretId.isBlank()) {
            throw new InvalidWorkloadIdentityException(InvalidWorkloadIdentityException.Reason.MISSING,
                    "AppRole 凭据缺少 role_id 或 secret_id：" + appRoleFile());
        }
        return Optional.of(new AppRoleCredential(roleId, secretId));
    }

    /**
     * 建好信任域与服务两层私有目录（0700）；已有的不动，权限另由 {@link WorkloadIdentityValidator#validatePermissions} 检查。
     * 给 Kubernetes 用：那里私有目录是每个 Pod 新建的内存盘，启动时还没有这两层。
     */
    public void createPrivateDirectories() {
        createPrivateDirectory(trustDomainDirectory);
        createPrivateDirectory(serviceDirectory);
    }

    List<Path> privateDirectories() {
        return List.of(trustDomainDirectory, serviceDirectory);
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            throw new InvalidWorkloadIdentityException(InvalidWorkloadIdentityException.Reason.MISSING,
                    "身份文件缺失：" + file, e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void createPrivateDirectory(Path directory) {
        try {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY));
        } catch (FileAlreadyExistsException ignored) {
            // 已存在：权限由 WorkloadIdentityValidator#validatePermissions 检查
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 写临时文件并刷盘，原子改名，再刷所在目录让改名落盘：掉电后磁盘上要么是旧文件，要么是完整的新文件。 */
    private void replace(Path target, byte[] content) {
        try {
            Path temporary = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".tmp",
                    PosixFilePermissions.asFileAttribute(PRIVATE_FILE));
            try {
                Files.write(temporary, content);
                sync.force(temporary, false);
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                sync.force(target.getParent(), true);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 刷盘，做法同 Lucene {@code IOUtils.fsync}：文件按写打开再 {@code force}；目录按读打开，打不开或刷不了（Windows 等）就跳过——
     * 文件本身已落盘、改名仍是原子的，只是掉电时改名可能丢失、留下旧文件，不为此让换证书失败。
     */
    static void fsync(Path path, boolean directory) throws IOException {
        try (FileChannel channel = FileChannel.open(path, directory ? StandardOpenOption.READ : StandardOpenOption.WRITE)) {
            channel.force(true);
        } catch (IOException e) {
            if (!directory) {
                throw e;
            }
            log.debug("目录 {} 不能刷盘，跳过：{}", path, e.toString());
        }
    }
}
