# 服务镜像

9 个 Java 服务（gateway、user、message、report、mcp、ai、ai-agent、ai-memory、rag）共用这一份 `Dockerfile`。CI 用 [`service-image.yml`](../../.github/workflows/service-image.yml) 构建与发布；在开发机或内网构建机上按下面的步骤也能构建出同样内容的镜像。rag 的 Python 引擎与 OCR 是另外两个镜像，定义在 rag 仓库的 `engine/`，与这里无关。

| 文件 | 作用 |
|---|---|
| `Dockerfile` | 把构建好的 bootJar 拆成四层，加上 OTel agent 文件，装配成镜像；不在里面跑 Gradle |
| `check_image.sh` | 核对构建出来的镜像：配置、入口脚本、应用能不能跑起来。不连外部系统 |

## 构建

构建上下文是一个只放两样东西的目录，布局固定：

| 上下文里的路径 | 从哪里来 |
|---|---|
| `application.jar` | 服务仓库 `./gradlew bootJar` 的产物 `build/libs/<服务>.jar`。同目录可能还有 `-plain.jar`、`-test-fixtures.jar`，不要拿错 |
| `otel/` | utils 的 `ops/observability/agent-extension/build/runtime/` 整个目录：官方 agent、隐私扩展、`SHA256SUMS` 三个文件 |

在 utils 仓库根目录执行：

```bash
./gradlew -p ops/observability/agent-extension runtimeChecksums
context="$(mktemp -d)"
mkdir "$context/otel"
cp ops/observability/agent-extension/build/runtime/* "$context/otel/"
cp "<服务仓库>/build/libs/<服务>.jar" "$context/application.jar"
docker build --file ops/image/Dockerfile --tag "<仓库前缀>/<服务>:<标签>" "$context"
bash ops/image/check_image.sh "<仓库前缀>/<服务>:<标签>"
```

- 要用 BuildKit（Docker 23 起 `docker build` 缺省就是）。
- 要出两个架构时用 `docker buildx build --platform linux/amd64,linux/arm64`。第二阶段没有 `RUN`，不用装模拟器。
- 内网构建：基础镜像先用 `skopeo copy --all` 搬进内网仓库（这样摘要不变），再加 `--build-arg BASE_IMAGE=<内网仓库>/eclipse-temurin:21-jre-noble@sha256:<同一个摘要>`；Gradle 依赖走内网的 Maven 代理：跑 Gradle 之前执行 `MAVEN_CENTRAL_MIRROR=https://<内网代理>/ bash ops/ci/use_maven_mirror.sh`，它就排在 Maven Central 与插件门户前面。构建机完全不通外网时，代理还要带上插件门户里的插件，各仓库 `settings.gradle` 里的阿里云插件源排在它前面，也要去掉。
- 不要用构建参数传机密：发布时的构建记录会带出构建参数的值。

## 镜像里有什么

| 路径 | 内容 |
|---|---|
| `/application/` | 解包后的 `application.jar` 与 `lib/`。依次是 `dependencies`、`spring-boot-loader`、`snapshot-dependencies`、`application` 四层，改业务代码只影响最后一层 |
| `/opt/otel/opentelemetry-javaagent.jar`、`/opt/otel/fleet-privacy-extension.jar` | 官方 agent 与隐私扩展，构建时核对过 SHA-256，缺省不启用 |
| `/__cacert_entrypoint.sh` | 基础镜像自带的入口脚本，见下文 |

运行用户是 `10001:10001`。镜像定义不设环境变量，没有环境名、地址、口令、证书、JVM 参数与时区，`APP_ENV` 也没有设：不给就是正常实例，同一个镜像给 `prod,canary` 就是灰度实例（见 [灰度规范](../../docs/ai-coding/CANARY_SPEC.md)）。

`application.jar` 里有服务自己的引导配置 `application-prod.yml`，它带着 Nacos 的缺省地址、环境名、应用账号与口令（与公开的服务仓库里写的相同，见 [环境配置入口规范](../../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)）。没给 `GITHUB_NACOS_*` 时应用按这些缺省值去连，不会因为缺变量而停下，部署清单因此一律显式给。

## 运行时要给什么

服务器上用 [`ops/compose/services`](../compose/services/README.md)，集群里用 `ops/k8s/fleet` 的 chart，它们已经按下面的要求写好。自己写部署清单时照这张表：

| 要给的 | 说明 |
|---|---|
| 环境变量 | 四个 `GITHUB_NACOS_*` 引导变量（不给就用上面说的缺省值）、服务身份的信任根、各服务自己的私有值，灰度实例另给 `APP_ENV=prod,canary`，见 [环境配置入口规范](../../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md) |
| 可写的 `/tmp` | 根文件系统可以只读，但 `/tmp` 要可写，而且不能带 `noexec`：Netty 一类的本地库要解到这里再加载。Docker 的 `--tmpfs` 缺省带 `noexec`，要写明 `exec` |
| 可写的 `/identity` | 服务身份的私有目录，属主是 10001，目录 0700 |
| `JAVA_TOOL_OPTIONS` | 堆大小、`-Duser.home=/tmp`（没有家目录，Nacos、Dubbo、RocketMQ 客户端的缓存与日志落在这里）等 JVM 参数 |

容器的内存上限要同时装得下堆和堆外。堆外（元空间、代码缓存、线程栈、直接内存）按 700 MiB 上下留，算法见 [`test_memory_limits.py`](../tests/test_memory_limits.py)；上面两份清单都是上限 1536 MiB、堆占一半。`/tmp` 用内存盘时，写进去的内容也算在上限里，包括上传文件的临时副本和客户端自己写的滚动日志。

### 信任自签的 CA

Keycloak 的证书由私有 CA 签发时，把 CA 证书挂到 `/certificates/` 下，并设 `USE_SYSTEM_CA_CERTS=1`。入口脚本会复制一份 JVM 信任库到 `/tmp`，把证书并进去，再启动应用。要求：

- 文件名以 `crt` 结尾，写成 `.pem` 不会被读到；内容是 PEM，一个文件里可以有几张，每张都要有 CN。
- 10001 能读到这个文件；空文件会让容器起不来。
- 只有 JVM 会信任它，容器里的 `curl` 不会。

### 打开 OTel agent

缺省不启用。用 [`ops/compose/services`](../compose/services/README.md) 起的，叠上那里的 `compose.monitoring.yaml` 就都带上了。自己开时给这个容器加环境变量，两个文件必须一起挂，不能只挂官方 agent：

```dotenv
JDK_JAVA_OPTIONS=-javaagent:/opt/otel/opentelemetry-javaagent.jar
OTEL_JAVAAGENT_EXTENSIONS=/opt/otel/fleet-privacy-extension.jar
```

`-javaagent` 放在 `JDK_JAVA_OPTIONS` 里，不放 `JAVA_TOOL_OPTIONS`：后者对 JDK 的每个工具都生效，入口脚本并证书时要跑好几次 `keytool`，每次都会把 agent 加载一遍；前者只有 `java` 命令会读。其余要成套给的变量（采样、导出地址、关掉 span 事件等）见 [隐私扩展的说明](../observability/agent-extension/README.md)；gateway 另有一对必须一起改的开关，见 gateway 仓库的 README。

## 发布与核对

各服务的 CI 在 `main` 的推送上调用 `service-image.yml`，产出 `ghcr.io/<属主>/<服务>` 的 `linux/amd64` 与 `linux/arm64` 镜像。拉取请求、分支和手动触发只构建 `linux/amd64` 并跑 `check_image.sh`，不推送。

- 标签有两个：服务的版本号，和 `sha-<完整提交号>`。版本号标签会被同版本的下一次提交盖掉，部署时按摘要引用。摘要写在那次运行的摘要页上，也可以用 `docker buildx imagetools inspect "ghcr.io/<属主>/<服务>:sha-<提交号>" --format '{{json .Manifest.Digest}}'` 查。
- 依赖先从谷歌存储上的 Maven Central 镜像下载，镜像里没有的才去 Maven Central（它对 GitHub 的公用出口限流）。打包任务不用 Gradle 缓存，每次从头下载。见 [`use_maven_mirror.sh`](../ci/use_maven_mirror.sh)。
- 物料清单（SPDX）与构建记录是镜像索引里的附加清单，随镜像走：`docker buildx imagetools inspect "ghcr.io/<属主>/<服务>@<摘要>" --format '{{json .SBOM}}'`。
- 来源证明由 GitHub 签发，核对时要指定签名的工作流，等于确认镜像出自这套构建步骤：

  ```bash
  docker login ghcr.io
  gh attestation verify "oci://ghcr.io/<属主>/<服务>@<摘要>" \
    --repo "<属主>/<服务>" \
    --signer-workflow "<属主>/utils/.github/workflows/service-image.yml"
  ```

- GHCR 的包第一次推上去时是私有的，拉取要先登录；要不要公开由维护者在网页上改。
- 镜像的创建时间固定显示 1980-01-01。为了让内容没变的层摘要也不变，构建时把层里的文件时间都改成了这个常数；实际的提交与版本看标签 `org.opencontainers.image.revision`、`org.opencontainers.image.version`。
- 搬到内网仓库时用 `skopeo copy --all` 或 `oras cp -r`，摘要不变；后者连来源证明一起带走。

## 换基础镜像

基础镜像按摘要锁定，不会自己更新，也没有扫描器提醒。JDK 每年 1、4、7、10 月出安全更新，每个季度换一次；Ubuntu 有严重漏洞时另换。

1. 查新摘要：`docker buildx imagetools inspect eclipse-temurin:21-jre-noble --format '{{json .Manifest.Digest}}'`。要的是多架构索引的摘要，不是某一个架构的。
2. 改 `Dockerfile` 里 `BASE_IMAGE` 的摘要，跑 `python3 -m unittest discover -s ops/tests -p 'test_service_image.py' -v`，提交到 utils。
3. 在一个服务仓库的分支上，把 `ci.yml` 里 `service-image` 任务的 `uses` 与 `utils-ref` 都改成新的 utils 提交号，看 CI。`check_image.sh` 会核对新的基础镜像里入口脚本与 `curl` 还在、只读根文件系统下还能并入证书。
4. 9 个服务都改到这个提交号，合入 `main` 后各自出新镜像。

两处提交号必须相同：`uses` 决定用哪一版构建步骤，`utils-ref` 决定用哪一版 `Dockerfile` 与公共库。改 `Dockerfile`、`service-image.yml` 或升 utils 版本时也走第 3、4 步。

## 换 OTel agent 或隐私扩展

版本与官方摘要在 `ops/observability/agent-extension/build.gradle` 里。换官方 agent 时，`Dockerfile` 的 `OTEL_AGENT_SHA256` 要一起改（`ops/tests` 核对两处相同），gateway 的 `ci.yml` 里也写着同一个版本与摘要。镜像里的文件名不带版本，部署清单不用改。

## 已知边界

- 没有漏洞扫描；物料清单已经随镜像交付，需要时对着它扫。
- 没有做 CDS 或 AOT 缓存：训练要把应用启动一遍，而启动必须连上 Nacos。
- 健康检查用的 `curl` 是基础镜像带的，上游说明它只是出于历史原因保留；哪天去掉了，`check_image.sh` 会先失败，那时要给 Compose 换一种检查办法（chart 的探针由 kubelet 发出，不受影响）。
