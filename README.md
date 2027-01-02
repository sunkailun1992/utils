# utils

`utils` 是面向 Spring Boot 4 / Java 21 的公共基础能力包，是 `user`、`message` 等业务服务复用通用能力的唯一来源。业务项目和网关项目不要复制本仓库里的工具类源码；需要公共能力时，先在本仓库维护并发布 Maven 制品，再让消费者项目升级依赖。

当前提供统一响应、错误码、统一异常处理、认证上下文、多租户、数据权限、MyBatis-Plus 基础配置、Redis/Redisson、RocketMQ 消息收发、HTTP、JSON、对象存储等通用工具；写法对照同类里 GitHub 关注度最高的项目，过时或无人使用的工具直接删除。

## 当前定位

- 发布坐标：`com:utils:2.7.2`（服务身份核心另发 `com:fleet-identity:1.3.1`，服务间熔断与并发上限另发 `com:fleet-resilience:1.0.0`，utils 都以 api 引入；容器集成测试支撑另发 `com:fleet-test-support:1.1.2`，只进测试类路径）
- Java 版本：`21`
- Gradle：`9.9.4`（wrapper 校验官方分发 SHA-256）
- Spring Boot：`4.1.3`
- Spring Cloud：`2025.1.5`
- Spring Cloud Alibaba：`2025.1.0.0`
- Nacos Client / Server：`3.3.0`
- Seata Server：`2.7.0`
- Seata Client：`2.6.0`
- Servlet / Validation 包名：统一使用 `jakarta.*`
- 统一响应：只使用 `com.kellen.utils.response.ApiResponse`
- 统一错误码：只使用 `com.kellen.utils.enumeration.ReturnCode`
- 全局异常处理：使用 `com.kellen.utils.exception.ApiExceptionHandler`；响应已经开始输出以后才出错的，由自动装上的 `CommittedResponseExceptionResolver` 收尾
- 认证上下文：使用 `SecurityUser` 与 `UserContextHolder`
- 租户上下文：使用 `TenantContextHolder`
- 动态数据源：只保留 `master` 与 `gray`
- 个人业务库为 PostgreSQL；数据源用 dynamic-datasource 原生配置（各服务 `application.yml` 的 `spring.datasource.dynamic` 块，地址与账号在 Nacos 的 `spring.datasource.dynamic.datasource.master/gray`），字符串租户与 Boolean 逻辑删除、独立测试库及切换边界见 [PG 底座说明](docs/postgresql-fleet-foundation.md)。历史 MySQL 仍供其它项目或必要中间件使用，本轮不删除其数据库、账号或容器。
- 数据源连接健康：各服务 `application.yml` 的 `spring.datasource.dynamic.druid` 统一设借出前 `SELECT 1` 校验、空闲检测与保活（检测 30 秒、保活 60 秒，保活间隔须大于检测间隔，否则 Druid 启动失败）及连接 3000 毫秒、读取 30000 毫秒超时；JDBC URL 不带 `connectTimeout`、`socketTimeout`，见[超时单位说明](docs/postgresql-druid-timeouts.md)
- 实体基类：`EntityBase` 保留全部公共字段 `id`、`code`、`description`、`createTime`、`createBy`、`updateTime`、`updateBy`、`deleted`、`label`、`sort`、`version`（审计字段按 RuoYi-Vue、RuoYi-Vue-Plus、JeecgBoot 等主流项目的多数命名），`TenantEntityBase` 再加 `tenantId`、`createDept`；时间、创建人、修改人、租户与创建部门由 `MyMetaObjectHandler` 自动填充；乐观锁 `version` 只表示 MyBatis-Plus `@Version` 数据库版本号
- JSON：`JsonUtil` 使用 Spring Boot 4 默认 Jackson 3 databind API；`json/bean/list` 方法签名保持兼容

### Jackson 3 迁移说明

- `JsonUtil.getJsonMapper()` 的返回类型由 Jackson 2
  `com.fasterxml.jackson.databind.ObjectMapper` 调整为 Jackson 3
  `tools.jackson.databind.ObjectMapper`，直接调用该方法的消费者必须重新编译。
- `1.6.8` 起方法名对照 Hutool `JSONUtil` 改为 `toJsonStr`、`toBean`、`toList`，容器内改用 Spring Boot
  配好的 `JsonMapper`，不再沿用单引号、浮点默认转 BigDecimal、自定义日期格式等旧规则。
- Jackson 注解仍使用 `com.fasterxml.jackson.annotation` 包；这里只迁移 databind/core API，
  不要求业务 DTO 改写注解。

## 仓库边界

- `utils`：公共工具、公共配置、公共注解、公共异常、公共上下文和可被多个服务复用的第三方封装。
- `user`：用户、认证、租户、权限、账号等业务实现，依赖 `com:utils` 制品，具体版本以消费者项目 `build.gradle` 为准。
- `gateway`：只做路由、跨域、限流、Actuator 访问保护和 OpenAPI 聚合；不保留 `com.kellen.utils` 本地副本。

维护原则：

- 公共工具类只在本仓库新增、修改和删除。
- 单个业务项目专用逻辑不要放入本仓库。
- 消费者项目发现缺少公共能力时，先评估是否属于多项目通用能力；确认通用后再改 `utils`。
- 从历史项目迁移代码时，必须先搜索消费者引用，避免把已经废弃的旧认证、旧响应、旧数据源逻辑带回来。

## 构建验证

```bash
./gradlew clean build -x test
./gradlew publishToMavenLocal
```

单元测试（`test`）不连接外部组件。用到中间件的测试都在 `src/integrationTest`（`./gradlew integrationTest`，`build` 包含），
由 [fleet-test-support](fleet-test-support/README.md) 起临时容器，只在 CI 实际跑；本机没有 Docker 时整类跳过。
真实 Seata 两库提交与回滚由[跨进程 PostgreSQL 合同](docs/seata-live-contract.md)验证：两个独立 JVM 通过 Triple 调用并连接两个测试库，
复用公共数据源代理与 XID filter，TC 与 PostgreSQL 都是 CI 里起的临时容器。该基础设施合同与 fleet 业务全局事务接入分别验收。

## 管理端点与私有文件存储

- `ActuatorSecurityConfig` 为已暴露的 Actuator 端点建立独立安全链，与是否接入资源服务器无关。health 及探针保持公开；其它端点需要 `actuatorReq` 请求头匹配运行时 `security.actuator.token`，配置缺失时拒绝访问。令牌每次请求重新读取，轮换无需重启。旧 MVC `ActuatorInterceptor` 已停用，不能再注册为保护措施。
- 身份由 NAS 上的 Keycloak 签发：配了 `spring.security.oauth2.resourceserver.jwt.issuer-uri` 的服务自动成为 OAuth2 资源服务器（只收 RS256、校验签发方与受众，Keycloak 不可达时启动不受影响、受保护接口返回 401），业务上下文经 `SecurityContextRpcService` 按请求取自 user 服务并缓存（2.2.5 起用户上下文模式不是 off 时，改为凭 user 签发的事务令牌经 `UserContextRpcService` 取 user 签名的业务上下文，Dubbo 提供方也按事务令牌得知用户）；出站服务间调用用客户端凭证或 RFC 8693 令牌交换。自签 JWT（jjwt、`JwtUtils`）、网关透传身份头已删除。接入方式见 [认证规范](docs/ai-coding/AUTH_SPEC.md)。
- MVC 租户上下文只取认证上下文：活动租户由 `X-Tenant-Id` 在用户所属租户里选择（user 服务校验归属），`tenantId`、`tenant-id` 等其它 HTTP 头不认；已认证但无租户的请求返回 403，匿名请求不带租户上下文。`tenant.ignore-without-tenant=false` 防止 SQL 层缺上下文时跳过租户条件；Dubbo/MQ 的既有租户头契约保留。
- 文件存储统一入口是 `com.kellen.storage.PrivateObjectStorageService`，使用 X File Storage `2.3.0`（2.4.0 起只用核心包 `x-file-storage-core`）管理阿里云 OSS、腾讯 COS 与 S3 兼容（RustFS 等）平台与客户端。`1.6.3` 补充 COS 原生 POST 表单签名，固定官方 SDK `com.qcloud:cos_api:5.6.283`，保留原方法与构造器。S3 兼容平台走 X File Storage 的 `AmazonS3V2FileStorage`（AWS SDK for Java v2，同步客户端用 SDK 默认的 Apache 5）；MinIO 平台与 MinIO SDK 已在 2.4.0 删除。
- 门面不是 Spring bean（2.4.0 起）：调用方用自己装配的 `FileStorageService` 构造，平台、凭据与默认平台由调用方维护。OSS 用 `endPoint`、`accessKey`/`secretKey`，COS 用 `region`、`secretId`/`secretKey`，S3 兼容用 `endPoint`、`region`、`accessKey`/`secretKey`；平台项有稳定 `platform` 和私有 `bucketName`；`basePath` 必须为空，由业务 `baseDir` 形成对象键。凭据仅在服务端注入，不进入源码、日志或管理元数据响应。AI 的 DB 加密配置、权限和动态句柄管理属于 AI 业务控制面，不放进公共包。
- `createUploadPolicy(...)` 返回 `UploadPolicy`，保持 POST 表单上传；`formFields` 是完整表单字段，客户端原样提交。只有 OSS、COS 支持，COS 使用官方 `COSSigner.buildPostObjectSignature` 及其专用表单协议；S3 兼容平台调用时抛 `UnsupportedOperationException`（表单签名随 MinIO 一起删除，要用时另行设计）。两者均固定精确对象 key、MIME、大小范围和到期时间，不能用普通请求签名冒充 POST 签名。真实云端权限/CORS、私有访问和读写仍需单独验收。
- `verifyObjectExists(platform, key)`、`signedViewUri(platform, key, expiry)` 支持读取持久化平台；调用方必须先完成所有者和展示 token 校验（`DisplayTokenUtils.matches`，库里只存哈希），不能把此通用门面当成授权服务。历史文件保留原平台，切换默认平台不会迁移已有对象。
- 上传下载统一走 X File Storage，OSS 只是其中一个平台；阿里云 OSS 专用的静态配置（`aliyun.oss.*`、`AliyunKey`）与直传工具已删除。

## 消息队列（RocketMQ）

- 基于 rocketmq-spring 2.3.6（`api` 依赖 `rocketmq-spring-boot-starter`），RocketMQ 客户端锁 5.5.1，与 NAS 上的 5.5 服务端同一版本线；只在服务配了 `rocketmq.name-server` 时装配，没配的服务不连 RocketMQ。
- 发送用 `MqTemplate`（同步发送；`sendAfterCommit` 事务提交后才发），选项有 tag、key、延时与顺序键。消费用 rocketmq-spring 的 `@RocketMQMessageListener` 加 `RocketMQListener<T>`，只支持单条，必须幂等。
- 收发钩子让租户、操作人、数据源标记与灰度标记随消息传递；灰度实例用自己的消费组、只收灰度消息，消费方没有灰度实例时由正常实例处理（2.7.0 起）。
- 收发消息的服务要在自己的 `build.gradle` 把 RocketMQ 客户端锁到 5.5.1（Spring Cloud Alibaba 的 BOM 会压回 5.3.1，缺 ACL 签名类、启动失败），见规范的「服务接入」。
- 配置模板、命名、账号授权与禁止事项见 [消息队列规范](docs/ai-coding/MQ_SPEC.md)。

## 灰度（2.7.0 起）

- 同一个环境里，一个服务可以同时跑正常实例与灰度实例。网关按 Nacos `canary.yaml` 的名单与比例决定谁走灰度，HTTP、Dubbo 与消息都跟着走；清空名单与比例就全部回到正常实例，不用重启。
- 判断只有一份代码：子制品 `traffic-canary`（utils 以 api 引入，网关单独引入）。业务代码不用改，但改表、改缓存与消息格式时要让新旧两个版本都读得懂。
- 怎么开关、写代码要守什么、怎么排查见 [灰度规范](docs/ai-coding/CANARY_SPEC.md)。

## 服务间熔断、并发上限与超时（2.5.0 起）

- 子制品 `fleet-resilience`（utils 以 api 引入）给 Dubbo 调用方按“接口 + 泳道”熔断、限制并发（每个目标 50），给 Dubbo 提供方限制每个进程同时处理的请求（32），内部 HTTP 客户端 `FleetInternalHttp` 也接上熔断与并发上限；拒绝的请求不发出，Dubbo 回 `RESOURCE_EXHAUSTED`，统一重试不再重试。接入、什么算失败、指标与日志见 [fleet-resilience/README.md](fleet-resilience/README.md)。
- 开关 `fleet.resilience.mode`（off、observe、enforce）与阈值在 Nacos `traffic-governance.yaml`，改了不用重启；没配置时按 off。
- 同一轮收紧的超时：内部 HTTP（`fleet.http.internal.*`）、Redis 命令与连接（Nacos `redis.yaml`，Redisson 只重发 1 次）、取 Keycloak 元数据与公钥（`fleet.security.oauth2.jwk-set.*`）、OpenBao 签名（`fleet.security.identity.openbao.transit.*`），改了要重启。各键的缺省值见 [环境配置规范](docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)「服务间熔断与超时（2.5.0 起）」。
- `com.kellen.http.sse.SseHeartbeat` 给 SSE 流加心跳（一订阅就发一行，之后每 15 秒一行注释），接收方据此分清“还在想”和“卡死了”。
- Dubbo 提供方出口统一整形异常（`ProviderExceptionFilter`，替换 Dubbo 自带的 `ExceptionFilter`）：经过提供方过滤器链的异常，调用方只收到 `RpcException`（码与消息）、Triple 状态异常（码与描述）或一句固定的 `RuntimeException`，原异常只记在提供方日志（ERROR，带 trace_id）；这些异常不再因为传不出去而断开整条连接。不经过过滤器链的（Triple 在链外回的错、流式调用的 `onError`）不在内。写接口时的约定见 [RPC 规范](docs/ai-coding/RPC_API_CODING_SPEC.md)「提供方异常的出口整形（2.5.0 起）」。

## 远程发布

个人公共包统一使用 `com:utils:1.6.0` 和 `com:rpc-api:1.0.7`；美联公共包使用 `com.kellen:utils` 和 `com.kellen:rpc-api`。两边共用阿里云 Maven 地址，由 group 形成不同仓库路径，独立发布和递增版本。个人消费者不得引用 `com.kellen` 的这两个制品；Java package `com.kellen.*` 不受 Maven group 迁移影响。

个人坐标此前从 `com.kellen:utils:1.4.9` 迁移到 `com:utils:1.5.1`，`1.5.2` 增加 ES 请求日志索引配置；`1.5.3` 增加 Prometheus registry、真实 OTel trace/span 快照与异步上下文恢复。观测使用 API 1.59.0，不在应用内创建第二个 SDK。保留旧制品用于历史构建，不覆盖或删除美联制品。回滚需同时回滚消费者依赖和对应代码，不能仅改制品 group。

`1.5.4` 修复 `ops/observability/` 的采集状态配色、缺失目标判定、Collector UTF-8 指标名及无数据语义。本批没有修改 Java API 或运行时 JAR 逻辑，观测配置独立于 Maven JAR 分发；消费者无需仅为本批观测配置修复升级 `com:utils`，可以继续使用已发布的精确版本。新版本从 `main` 发布时仍须按本仓规则同步发布 Maven 制品。

`1.5.5` 首次引入轻量 `com:fleet-observability:0.1.0`，统一受控HTTP终态与输入输出投影；旧审计/慢请求提醒不再保存或发送原始参数与返回对象。独立Web栈、隐私与传输合同见 [HTTP安全结构化观测](docs/fleet-http-observability.md)。

请求日志索引通过 `elasticsearch.request-log-index` 配置；未指定时保留 `request_log`，个人 `github-dev` 使用 `github_dev_request_log`。Nacos namespace 只隔离配置与服务发现，不能隔离同一 ES 的索引。更换索引不会搬迁或删除历史日志，发布后需重新启动消费者以载入新的实体映射。

阿里云 Maven 仓库凭证不要写入仓库文件，放到本机 `~/.gradle/gradle.properties`：

```properties
privateMavenUrl=<PRIVATE_MAVEN_URL>
privateMavenUsername=<PRIVATE_MAVEN_USERNAME>
privateMavenPassword=<PRIVATE_MAVEN_PASSWORD>
```

发布到阿里云 Maven 仓库（只发版本变了的制品：`:publish` 是 utils 本身，子制品各自 `:<子项目>:publish`；版本没变的再发私服回 409，见[版本规范](docs/ai-coding/VERSIONING_SPEC.md)「子制品」）：

```bash
./gradlew :publish
```

版本与发布规则：

- 只要本次任务修改生产代码、配置、构建脚本或公共示例，就必须提升一次 `build.gradle` 中的 `version`；完全不进入 Maven 制品的独立 `ops/` 部署配置仅按[版本规范的窄边界](docs/ai-coding/VERSIONING_SPEC.md#什么时候改-version)交付，不能据此豁免普通应用配置或安全验证。
- 同一批未提交改动只提升一次版本号；提交前继续补代码、补测试、补文档或修编译错误时，不得再次提升版本号。
- 纯 README、AI 规范、注释或说明文档改动不强制提升制品版本；如果同一任务同时改了代码或构建配置，则仍按代码改动规则提升一次。
- 非 `main` 分支或未提交状态默认只执行 `./gradlew publishToMavenLocal` 做消费者本地验证，不推送远程私有 Maven 制品。
- 从 `main` 分支开始提交并推送 Git 仓库时，必须同步执行 `./gradlew :publish`（连同版本变了的子制品 `:<子项目>:publish`），把同版本 jar、sourcesJar、javadocJar 和 Maven 元数据推送到远程私有 Maven 仓库。

消费者项目升级 `utils` 后，应同步执行消费者项目编译验证。例如 `user` 项目：

```bash
cd ../user
./gradlew clean compileJava -x test
```

如果调整了 gateway 会关心的公共约定，还需要验证 gateway：

```bash
cd ../gateway
./gradlew clean test bootJar --no-daemon
```

## 重要约束

- 不再使用旧 `Json` 统一返回对象。
- 不再通过旧 `token` 请求头或 Redis token 用户模式作为认证授权来源。
- 不再把 HTTP 请求头里的 `version` 当作业务版本校验。
- 不再新增 `bank`、`hz`、`hx`、`jghx` 等动态数据源常量或配置。
- 不在 `gateway`、`user` 等消费者项目内复制 `utils` 工具类源码。
- utils 不放迁移；各业务服务的表结构只由本服务 `src/main/resources/db/migration` 的 Flyway 迁移管理；已提交的迁移文件不修改，改结构只新增 `V<下一个>__<说明>.sql`；新库保持空库，由服务首次启动时的 Flyway 建表，不手工执行任何公共脚本；Seata 固定开启，utils 在建数据源之前先执行迁移，空库首次启动不用关 Seata。
- 不把网关路由、Nacos 配置、SLS/Logback 本地配置放进本仓库。
- AI 新增或修改 Java 代码时，必须补充说明公共职责、消费者影响和安全边界的有效注释，禁止机械逐行或行尾堆叠注释。
- 新增 Java 类必须补齐类注释、字段注释、方法 JavaDoc，并在关键逻辑块前说明为什么这样实现。
- 新增公共类型必须遵守 PascalCase 命名，文件名必须与 public 类型名一致。

## AI 阅读入口

AI 或新接手开发者按下面顺序阅读，不要只根据类名推断行为：

1. [AI 根入口](AGENTS.md)：确认公共包职责、阅读顺序、工程门禁和消费者验证要求。
2. [AI 编码入口](docs/ai-coding/README.md)：确认修改前检查项、验证命令和文档维护要求。
3. [AI 编码指导规范](docs/ai-coding/AI_CODING_GUIDE.md)：确认公共包 AI 修改流程、工程门禁和消费者验证要求。
4. [项目编码规范](docs/ai-coding/PROJECT_CODING_SPEC.md)：确认响应、异常、认证、租户、动态数据源、乐观锁和注释规则。
5. [安全编码规范](docs/ai-coding/SECURITY_CODING_SPEC.md)：修改认证、权限、SQL、文件、脱敏、上传下载、日志和第三方 SDK 前必须阅读。
6. [工具类归类目录](docs/ai-coding/UTILS_TOOL_CATALOG.md)：确认现有能力应该复用哪个包和哪个类。
   涉及消息收发时读 [消息队列规范](docs/ai-coding/MQ_SPEC.md)。
7. [包结构整理建议](docs/ai-coding/PACKAGE_REFACTOR_GUIDE.md)：新增或迁移工具类前确认目标包。

## AI 修改流程

1. 先用 `rg` 搜索本仓库和消费者项目引用，确认真实调用点。
2. 判断能力归属：多项目通用留在 `utils`，业务专用迁回业务项目，网关专用留在 `gateway`。
3. 修改公共 API 时同步更新本 README 和 `docs/ai-coding/*` 对应文档。
4. 执行 `./gradlew clean build -x test`，需要消费者验证时再执行对应消费者项目编译。
5. 发布前执行 `./gradlew publishToMavenLocal`；从 `main` 分支提交并推送 Git 仓库时必须同步执行 `./gradlew :publish`（连同版本变了的子制品），凭证放本机 Gradle 配置或环境变量。

## 个人微服务观测

唯一公共模板、独立极空间编排、采集目标渲染与验收步骤见 [观测部署说明](ops/observability/README.md)。服务日志在请求线程通过 `TraceContextSnapshot.capture()` 取得真实 trace/span，异步保存保持该快照；业务会话 ID 不作为链路标识。公共异步池通过 `TraceContextTaskDecorator` 绑定并恢复 OTel Context，不替代用户与租户授权。

个人 Java 服务已移除 XXL-JOB 依赖、执行器配置与演示任务，不再读取 `xxl-job.yaml`。Conductor OSS 作为 NAS 独立服务通过 REST 接入；当前未接入业务 Java 调度接口，不添加 Java 21 SDK 或虚构任务开关。NAS XXL-JOB 服务按用户后续授权另行退役，先确认美联 dev 已显式关闭执行器；旧 MySQL 调度数据保留。

`1.6.0` 将个人业务 JDBC 驱动、方言与 Boolean 逻辑删除切换为 PostgreSQL，并移除个人 XXL-JOB 依赖；这是需要数据库迁移与配置联动的 minor 变更。配套轻库 `0.1.1` 修复 Boot ECS 中同名 MDC/KVP 导致整条事件丢失的问题，必须与 `logging.structured.json.context.include=false` 一起使用。源码/制品校验通过与实际配置发布、数据库切换、服务及链路验收分别取证。

`1.6.2` 配套轻库 `0.1.2` 修复 Servlet Security 在 ERROR 分派内再次 `sendError(403)` 时等待不存在后续分派而遗漏终态的问题；同时保留已提交响应上 `sendError` 抛错的一次失败终态。不改变认证规则或 403 响应，也不增加日志字段。真实 Tomcat/Security 回归、异步/取消相邻路径与运行态日志联结分别验收。

`1.6.6` 是第1阶段底座升级：JDK 21、Gradle 9.9.1、Spring Boot 4.0.9、Spring Cloud 2025.1.4、Nacos 客户端 3.3.0、Dubbo 3.3.7、MyBatis-Plus 3.5.18.1 等依赖顺延，公共 API 不变。配套轻库 `0.1.4` 与 `com:traffic-canary:0.1.1` 只改编译基线与依赖版本；OTel API/BOM 对齐 Java agent 2.33.1 内置的 1.67.0，不让应用侧 API 比 agent 新。消费者须运行在 Java 21。

`1.6.7` 修复 `DubboContextPropagationFilter` 拿不到 Spring 绑定配置的问题。Dubbo 3 创建过滤器后按 setter 名（`trafficGovernanceProperties`、`tenantProperties`）到 Spring 容器取 Bean，不按类型查找；`@EnableConfigurationProperties` 注册的 Bean 名对不上，过滤器一直用默认值，结果是提供方拒绝所有灰度授权、灰度实例不带授权也放行、自定义租户头名不生效。新增 `DubboExtensionPropertiesAliasConfig` 给容器里唯一的同类型 Bean 补别名，不新增 Bean；`DubboContextPropagationFilterInjectionTest` 按 Dubbo 真实注入路径覆盖。公共 API 不变，消费者升级后重启生效。

`1.6.8` 是第2阶段 utils 改造（一次发版）：删除过时、小众、从未生效或无人使用的 51 个类与十余个依赖（钉钉与阿里云短信/直播/工作流、请求日志写 ES、从未生效的防重复提交、PdfUtils、RabbitMQ 配置、Dozer、Orika、Aviator、Guava 显式声明、Jedis 等）；`GeneralConvertor` 改用 Hutool，`OkHttpUtils` 恢复默认证书校验并按官方用法关闭响应；Redis 连接与 `RedissonClient` 交给 Spring Boot 与 Redisson 官方 starter 自动配置，锁工具补回调式加锁与安全解锁；缓存序列化器换成 Jackson 3 实现；数据权限改为直接构造 JSqlParser 表达式、出错不再放行；异步任务带上提交时的租户与用户上下文；`ReturnCode` 常量改英文命名（编码与文案不变）；`ApiResponse` 去掉与 `errorMessage` 重复的 `msg`、新增 `traceId`、时间固定 GMT+8；`ApiExceptionHandler` 继承 `ResponseEntityExceptionHandler`，补齐 Spring MVC 标准异常与兜底；`@Phone`、`IpUtils`、`JsonUtil` 按 Hutool 写法改写；javadoc 报错即失败。消费者升级时需把错误码常量改成新名、删掉子类里与基类重复的异常处理、需要上传的服务自行声明 `spring.servlet.multipart.*`、需要 WebSocket 或 POI 的服务自行声明依赖。

`1.6.9` 是第3阶段 utils 改造（一次发版）：删除 MyBatis-Plus DDL 建表方式（`PostgresqlDdl*` 与公共建表脚本），`api` 带上 Flyway 11.14.1 与其 PostgreSQL 模块，各服务表结构改由自己的 `db/migration` 迁移管理；实体基类按芋道两层，`EntityBase` 只留 `createTime`、`updateTime`、`creator`、`updater`、`deleted`（列 `is_deleted`），`TenantEntityBase` 只多 `tenantId`，`MyMetaObjectHandler` 插入时填创建人、更新人（取当前登录用户，没有就不填），数据权限默认本人字段改为 `creator`；删除自写的 `DynamicDataSourceConfig`，数据源改用 dynamic-datasource 原生配置，`seata` 跟随 `seata.enabled`。消费者升级时需新增 `V1__baseline.sql` 等迁移并删掉 `IDdl` 实现与旧脚本，实体改继承 `TenantEntityBase` 并自行声明 `id`、`version` 等字段，`application.yml` 加数据源与 Flyway 块，Nacos 换成 `spring.datasource.dynamic.datasource.master/gray` 键（URL 不带 `connectTimeout`、`socketTimeout`）。

`1.7.0` 是第3阶段返工（一次发版）：实体基类恢复全部公共字段，`EntityBase` 有 `id`、`code`、`description`、`createTime`、`creator`、`updateTime`、`updater`、`deleted`、`label`、`sorting`、`version`，`TenantEntityBase` 再加 `tenantId`、`createDept`（插入时取当前登录用户的部门），数据权限默认部门列改为 `create_dept`；Seata 固定开启（数据源块 `seata: true`，不再跟随 `seata.enabled`），新增 `EarlyFlywayMigration` 在建数据源之前先按 `spring.flyway.*` 迁移，新空库开着 Seata 也能首次启动；删除阿里云 OSS 专用代码（`com.kellen.aliyun`），上传策略改为 `com.kellen.storage.UploadPolicy`（去掉恒为空的 `securityToken`），展示 token 改为 `DisplayTokenUtils.hash/matches`。消费者升级时删掉实体里基类已有的 `id`、`code`、`description`、`label`、`sorting`、`version` 声明，租户表用新迁移加 `create_dept` 列，`application.yml` 数据源块改为 `seata: true`，并把 `OssTokenUtils`、`OssUploadPolicy` 换成新类。

`1.7.1` 把审计字段改为主流项目的多数命名：`EntityBase` 的 `creator`、`updater` 改为 `createBy`、`updateBy`（列 `create_by`、`update_by`，与 RuoYi-Vue、RuoYi-Vue-Plus、JeecgBoot 一致），数据权限默认本人列改为 `create_by`；规范改为每张新建表都必须包含全部基础字段。消费者升级时用新迁移把 `creator`、`updater` 列改名为 `create_by`、`update_by`，代码里的 `getCreator`、`getUpdater` 改为 `getCreateBy`、`getUpdateBy`。

`1.7.2` 是第4阶段（一次发版）：新增 RocketMQ 消息模块，基于 rocketmq-spring 2.3.6、客户端锁 5.5.1，只在服务配了 `rocketmq.name-server` 时装配——`MqTemplate` 同步发送与事务提交后发送（tag、key、延时、顺序键），收发钩子让租户、操作人与数据源标记随消息传递，消费组与订阅按实例泳道自动隔离；用法见 [消息队列规范](docs/ai-coding/MQ_SPEC.md)。用户、租户、数据源标记、忽略数据权限标记与流量治理快照五个线程上下文不再向新建线程继承，线程池里执行要带上下文的任务须经 `TtlRunnable`、`TtlExecutors` 或 utils 的异步线程池（`TraceContextTaskDecorator`）。另把 RabbitMQ 描述改为 RocketMQ，运维模板与测试文档串里的默认本人列改为 `create_by`（只改注释）。公共 API 只增不改，消费者升级时只改依赖版本。

`2.0.0` 是第5阶段（一次发版，不兼容）：认证换成 Keycloak。服务配了 `spring.security.oauth2.resourceserver.jwt.issuer-uri` 就成为标准资源服务器（只收 RS256、校验签发方与受众，业务上下文经 Dubbo 向 user 服务取并缓存，`X-Tenant-Id` 在用户所属租户里选活动租户）；配了 `spring.security.oauth2.client.registration.*` 就有出站令牌（客户端凭证与 RFC 8693 令牌交换，`FleetOAuth2Clients`）。删除 jjwt、`JwtUtils`、自签令牌过滤器与旧认证开关，HTTP 头里的租户与身份一律不信任。用法见 [认证规范](docs/ai-coding/AUTH_SPEC.md)。

`2.0.1` 给出站取令牌加超时：访问 Keycloak 令牌端点缺省连接 5 秒、读取 10 秒（`fleet.security.oauth2.token-endpoint.*`）。此前 HTTP 客户端库不限读取时间，Keycloak 卡住时取令牌的请求与线程会一直挂着；超时与 Keycloak 拒绝一样按没取到令牌处理，不调用下游。公共 API 只增不改。

`2.0.2` 给 `FleetOAuth2Clients` 加 `bearerToken(注册ID)`：不经 `RestClient`/`WebClient` 的客户端（如 rag 调 RAG 引擎用的 JDK `HttpClient`）按同样的主体与缓存规则取访问令牌，没取到就报错，即 Spring Security 文档里直接使用 `OAuth2AuthorizedClientManager` 的写法。公共 API 只增不改。

`2.0.3` 补全受保护资源元数据（RFC 9728）：Spring Security 7 在每条资源服务器链上发布 `/.well-known/oauth-protected-resource`（资源标识按取元数据的地址推出，401 质询的 `resource_metadata` 指向它），此前元数据里没有授权服务器，客户端无从发现去哪里取令牌；现在默认链声明授权服务器为 `issuer-uri`（Keycloak 域地址）。mcp 按 MCP 授权规范靠它让客户端发现 Keycloak。公共 API 不变。

`2.0.4` 修复业务上下文的 Dubbo 引用在消费服务里建不出来：引用原先写成资源服务器自动配置里的嵌套配置，消费服务的主类在 `com.kellen` 包、默认组件扫描覆盖 utils，嵌套配置被当成普通配置提前处理，早于 `@EnableDubbo` 登记引用注解处理器，条件判定不成立，除 user 外的服务把所有用户令牌按“用户不存在”拒绝（401）。现在由独立的 `FleetSecurityContextDubboAutoConfiguration`（排在 Dubbo 自动配置之后）创建；测试按消费服务的接线（`@EnableDubbo` 加组件扫描）复核，并约束 utils 登记的自动配置及其嵌套类都不是组件扫描的候选（Spring Boot 要求自动配置只由 imports 文件加载）。公共 API 不变。

`2.0.5` 让业务上下文的 Dubbo 引用与各服务既有引用一样在启动时不初始化（`init = false`）：2.0.4 的引用沿用 Dubbo 默认在启动时初始化全部引用，没配注册中心的完整上下文测试（ai、ai-agent 的测试启动类）因此起不来（No such any registry to reference）；现在第一次需要业务上下文的请求才初始化并连接，初始化失败与调用失败一样按 user 服务不可用返回 503。测试覆盖不配注册中心时上下文照常启动、首个请求 503，以及本进程有提供方时首个请求才初始化并放行；user 服务里用不到的那个自引用也不再在启动时初始化。公共 API 不变。

`2.0.6` 落实设计里的“受众默认 github-api”：服务没配 `spring.security.oauth2.resourceserver.jwt.audiences` 时，只收受众含 `github-api` 的令牌（`fleetDefaultAudienceValidator`，Spring Boot 按 issuer-uri 建解码器时装上容器里的 `OAuth2TokenValidator`），漏配不再变成不校验受众、接受本域发给别的服务的令牌；配了就照旧由 Spring Boot 校验。运维的 `verify_configuration` 同时要求配了签发方的模板显式写受众。第5阶段整体复查发现。公共 API 只增不改。

`2.0.7` 新增 `com.kellen.security.TenantBoundary`：接口参数或请求体里点名的 `tenantId` 只能等于当前用户的活动租户（资源服务器按 `X-Tenant-Id` 经 user 核实后写入 `UserContextHolder`），平台超级管理员（`ROLE_PLATFORM_SUPER_ADMIN`）可以点名任一租户；不满足时抛 `AccessDeniedException`，回 403。服务在把请求里的租户写进 `TenantContextHolder` 之前先调 `TenantBoundary.require(tenantId)`。做法同芋道 `TenantSecurityWebFilter`（登录用户的租户与请求租户不一致即拒绝），依据 OWASP API Security Top 10 2023 的 API1。起因是第 5 阶段最终复核发现 user 与 message 的管理接口用请求里的 tenantId 覆盖已核实的活动租户。

`2.0.8` 收掉第 5 阶段推迟的资源服务器小问题（依据见 `docs/ai-coding/AUTH_SPEC.md`）：令牌有效但 user 里没有该用户时由 401 改 403「账号未开通」（RFC 6750 §3.1，避免网关 BFF 反复重新登录）；`SecurityUser` 新增 `idpSubject`，资源服务器核对 `user_id` 属于令牌的 `sub`（OIDC Core §5.7），不一致回 403；新增 `FleetIssuedAtValidator`，`iat` 必须有且不能晚于当前时间 60 秒以上（口径同 PyJWT）；没有业务上下文提供方时启动失败，并由启动失败分析说明做法；业务上下文的 Redis 副本由 30 分钟改为 5 分钟，版本自增失败的日志写出真实的失效上限。新增 Gradle 测试夹具 `FakeIssuer`（分类器 `test-fixtures`），消费者不再各自复制。公共 API 只增不改：`SecurityUser` 保留 9 个参数的构造器，`SecurityContextResult.Status` 新增只在本地判定的 `SUBJECT_MISMATCH`。

`2.0.9` 是第6阶段第三部分（不兼容）：实体基类的排序字段 `sorting` 改名 `sort`，Java 访问方法随之变为 `getSort()`、`setSort()`，对应列名 `sort`。消费方升级到 2.0.9 时，同一批上线里要用 Flyway 把各表的 `sorting` 列改名为 `sort`（`ALTER TABLE … RENAME COLUMN sorting TO sort`），查询白名单和排序字段里的 `sorting` 一并改为 `sort`，前端同批改字段；只升依赖不改列名，MyBatis-Plus 读写 `sort` 会报列不存在。做法按《Refactoring Databases》的 Rename Column：每张表只由一个服务读写、前后端同批发布，所以直接改名，不留过渡列。没升级的服务继续用 2.0.8，不受影响。回退：消费方的 Flyway 改名迁移是在服务启动时执行的，没有改名前的备份，回退要反向改名——在一个事务里把各表的 `sort` 改回 `sorting`、删掉对应的 `flyway_schema_history` 记录、确认 `undo_log` 为空，再把 utils 换回 2.0.8、各服务换回上一版，各服务 CI 固定的 utils 检出提交一并退回（逐库做法见 user、message、ai、ai-memory 的 README）。

`2.1.0` 修 C0110（资源服务器偶发 503「用户安全上下文暂不可用」）：调用端到 user 的 Triple 连接断开后，Dubbo 3.3.7 在重连完成前直接拒绝请求（UNAVAILABLE、没有可用提供方），资源服务器第一次取业务上下文就回 503。现在 `FleetJwtAuthenticationConverter` 对这两类请求没到 user 的失败按 `SecurityContextLookupRetry` 指数退避加抖动重试（最多 4 次、累计 2.25 至 2.9 秒），其余失败照旧第一次就回 503；接口、配置与 Dubbo 引用不变，消费方只需升级版本。详见 `docs/ai-coding/AUTH_SPEC.md`「租户与业务上下文」。

`2.1.1` 把 2.1.0 的做法推广到全部同步 Dubbo 调用（行为变化，接口兼容）：调用端协议层过滤器 `UnprocessedRequestFilter` 在连接不可用时不发请求、标记“未发出”，集群层过滤器 `ConsumerRetryClusterFilter` 包住整次调用。请求没发出的失败（Triple 连接待重连、提供方暂被移出可用列表等复查）对任何方法都在这次调用的超时内按指数退避加抖动重试（剩余时间不够一次退避就停）；请求发出后的连接类失败（Triple UNAVAILABLE、CANCELLED，含 Triple 放在结果里带回的）只对提供方声明了幂等的方法重试，最多 3 次尝试，并受 gRFC A6 的令牌桶预算约束；超时、业务异常与其它失败不重试。每次尝试里 Dubbo 自己的重试都设为 0，全服务群只有这一层重试。提供方用 `@DubboService(methods = @Method(name = "…", parameters = {"idempotent", "true"}))` 声明幂等方法，调用端同名参数优先；没声明的只有第一层。`SecurityContextLookupRetry` 已去掉，业务上下文查询改由统一重试负责。截止时间按引用自己配的超时算，没配时按协议缺省（Triple 3000 毫秒、dubbo 1000 毫秒），上游带来的剩余时间更短时以它为准；每次同步调用都会把剩余时间以 `_TO` 附件发给提供方，提供方再调下游时默认受它约束（Dubbo 的超时倒计时，可在下游引用的方法参数 `enable-timeout-countdown=false` 关掉）。经注册中心的引用要求提供方保留接口级注册（Dubbo 默认 `register-mode=all`）。新增指标 `dubbo.consumer.retries`、`dubbo.consumer.retry.recoveries`、`dubbo.consumer.retry.giveups`。消费方只需升级版本，提供方按需加幂等声明。不降版本就能关掉：`dubbo.consumer.filter` 或引用的 `filter` 写 `-kellenUnprocessedRequest,-kellenConsumerRetry`。回滚：调用方退回 2.1.0，即回到只有业务上下文查询重试、其余调用用 Dubbo 默认失败转移；提供方的幂等声明对旧版调用方没有影响。详见 `docs/ai-coding/RPC_API_CODING_SPEC.md`「调用端统一重试」。

`2.1.2` 收掉 2.1.1 运行验证里发现的两处问题，三处改动都不设开关（行为变化；公共 API 只有 `SecurityUserCache#get` 改为四个参数、三参数版本删除，各服务只用 `bumpVersion`，不受影响）。一是关掉 Dubbo 3.3.7 自带的 Spring Security 认证传递：它在每次 Dubbo 调用里把调用方的认证对象连同访问令牌原文序列化进附件 `security_authentication_context`，提供方反序列化时被 Spring Security 的 Jackson 白名单拒收、只记告警，没有任何使用方；按 RFC 9700 §2.3（令牌限定受众、最小权限）与 §4.9.3（不得明文转发令牌），新增 Dubbo `ConfigPostProcessor` 扩展 `SecurityPropagationExclusion`，给所有引用排除 `authenticationPrepare`、`contextHolderParametersSelectedTransfer`，给所有服务排除 `authenticationResolver`、`authenticationExceptionTranslator`（滚动升级期间上游仍是 2.1.1 时，Dubbo 默认的附件透传仍会把它带到下一跳，8 个服务一起升级后没有产生方）。二是灰度授权在认证之前写入：新增 `CanaryGrantBindingFilter`（排在 Spring Security 过滤器链之前，只处理 REQUEST 派发），有效授权在认证阶段就写入 `CanaryContext` 与流量治理上下文，资源服务器取业务上下文的 Dubbo 调用按灰度路由，本机经网关的请求不再因选不到提供方返回 503；只写入、不拒绝，没带或无效的授权仍由 `ReqInterceptor` 在认证之后拒绝，状态码不变。三是业务上下文缓存按灰度和稳定分开：Redis 键改为 `fleet:security:ctx:<stable|canary-<标签>>:<userId>:<版本>:<租户或_>`，灰度 user 算出的结果不再被稳定实例使用；灰度核验没通过、随后会被拒绝的请求不读也不写这份缓存（灰度实例上它们的结果可能由灰度代码算出）；版本键两路共用，user 改动后两路一起失效。消费方只需升级版本，升级后各用户第一次请求重新加载一次，旧格式的键不再读写、5 分钟内自然过期。回滚：调用方退回 2.1.1。详见 `docs/ai-coding/AUTH_SPEC.md` 与 `docs/ai-coding/RPC_API_CODING_SPEC.md`「Dubbo 调用不带认证对象」。

`2.1.3` 加服务身份与 Dubbo mTLS（设计第一期，缺省不开、不改行为）：`fleet.security.rpc.mode` 默认 `off`，与 2.1.2 相同。设成 `permissive` 或 `strict` 并重启后：服务启动时从私有目录读本服务的 X.509 证书（SPIFFE ID `spiffe://<信任域>/<服务名>`），没有或已过期就用私有目录里的 AppRole 凭据向 OpenBao 取一张 24 小时证书，之后到期前自动续期（失败每分钟重试，剩不到三分之一寿命时记 ERROR）；启动检查（证书、私钥、信任包指纹、目录权限、身份）不过就启动失败并给出原因与做法。Dubbo Triple 连接两端都出示证书：提供方按 `fleet.security.rpc.services.[接口全名].callers` 放行调用方，消费方建流前核对服务端证书的身份等于表里的 `provider`；表里没有的接口两边都拒绝，`org.apache.dubbo.` 开头的框架接口在信任域内互通。宽松模式只记“本该拒绝”（服务端身份不符两种模式都拒），严格模式直接拒绝（禁止访问，统一重试不重试）。从 off 打开要重启；运行中 `permissive` 与 `strict` 可经 Nacos 互换，改成 `off` 只降到宽松。配置：`fleet.security.rpc.{mode,trust-domain,services}`（策略表放 Nacos，白名单改动即时生效）；每台机器不同的三项走 OS 环境变量 `FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`、`FLEET_SECURITY_IDENTITY_OPENBAO_URI`。Dubbo 3.3.7 缺的能力由三处过渡补丁补上（关 Netty 默认主机名校验、读 Triple 对端证书、消费端换证书后重建 SslContext），各有守护测试与删除条件；换证书只对新连接生效，已建立的连接与进行中的请求不受影响（与上游 Dubbo 3.3 分支的做法一致）。另修统一重试的判类竞态：目录复查恰在“没有可用提供方”与判类之间放回提供方时，仍按未发出重试。新增指标 `fleet.rpc.identity.decisions`、`fleet.identity.certificate.remaining`、`fleet.identity.renewals`、`fleet.rpc.identity.consumer.refreshes`。消费方只需升级版本（模式保持 off）；接入步骤见 `docs/ai-coding/AUTH_SPEC.md`「服务身份」，新增 Dubbo 接口要同时登记到策略表（`docs/ai-coding/RPC_API_CODING_SPEC.md`）。回滚：模式改回 `off` 并重启，或退回 2.1.2。

`2.1.4` 修 2.1.3 在 `permissive`、`strict` 下拒掉 Dubbo 自己取提供方元数据的调用：Dubbo 3.3.7 建 `MetadataService` 引用时取协议不要包装（`MetadataUtils#referProxy` 的 `getExtension(协议, false)`），引用没有过滤器链，消费方期望过滤器不执行，建流时线程上没有期望，2.1.3 就按“没有期望”拒绝（宽松与严格都拒）；消费方需要经 RPC 取提供方元数据时（本地缓存没有、提供方修订号变了）每隔几秒报一次错，提供方元数据变化后可能路由不到它。2.1.4 起调用线程上没有期望时，建流工厂按这次调用自带的接口名（`TripleClientCall` 的 `requestMetadata.service`，3.3.7 在调建流工厂前已赋值；没有公开取法，属过渡做法）用与过滤器相同的规则求期望：框架接口接受信任域内任意身份，表里的接口核对提供方，表里没有的严格模式拒绝、宽松模式只记“本该拒绝”；接口名也读不到才按“没有期望”拒绝。公共 API 不变。

`2.1.5` 收掉服务身份第一期补审的问题（行为变化，公共 API 不变）：
- 身份过滤器不能被配置去掉：启动模式不是 off 时，服务或引用最终的 filter 配置（含配置中心的外部配置）去掉了 `kellenServiceIdentity`、`kellenServerExpectation`（或 `-default`），就在导出或引用之前启动失败（新增 Dubbo `ConfigPostProcessor` 扩展 `IdentityFilterGuard`）。共享的 `dubbo.yaml` 同时设 `dubbo.registry.use-as-config-center: false`，Dubbo 不再读服务账号可写的注册分组里的外部配置。
- 不经过滤器链的调用只认 Dubbo 取元数据的 `MetadataService`、`MetadataServiceV2`，其余按“没有期望”拒绝。2.1.4 按调用自带的接口名求期望，而应用级服务发现时这个名字取自对端提供的路径。
- 安全策略推送：快照按 SPIFFE ID 校验信任域与服务名，不合法就整份拒收、计数并继续用上一份。策略不再注册成 `@ConfigurationProperties` bean，环境后处理器在配置刷新时也不再读环境，写错的推送不再中断整次 Spring Cloud 刷新。启动时模式不是 off 而策略不合法，直接启动失败。
- 同一 JVM 里，自动配置条件、身份桥与补丁 1 统一按本 JVM 的启动模式。续期遇到虚拟机错误，抛出前记 ERROR。发现 `org.apache.hc.client5.http` 开着 DEBUG 时记 WARN（它会把 OpenBao 的令牌与 `secret_id` 写进日志）。
- 过渡补丁 4（读调用自带的接口名）挪进 `patch` 包，改名 `TripleRequestedServicePatch` 并配守护测试；过渡补丁共四处。
- 测试 JVM 只对 Netty 的 `IntObjectHashMap` 关断言（Dubbo 3.3.7 的流控竞态，见 `docs/ai-coding/TESTING_SPEC.md`），换证书并发用例改为核对返回值。

消费方只需升级版本。回滚：退回 2.1.4（`dubbo.yaml` 那一项可以保留）。

`2.1.6` 修 2.1.5 的回归（行为变化，公共 API 不变）：2.1.5 的身份过滤器守卫把 Dubbo 自己导出的元数据服务也拦下了。Dubbo 在应用的内部模块里导出 `MetadataService`、`MetadataServiceV2`，固定 `filter=-default`（框架接口不经过滤器链），守卫按“配置去掉了身份过滤器”拒绝：提供方启动时记一条 ERROR（`DefaultApplicationDeployer`，错误码 5-14），服务照常起来，但不导出元数据服务，消费方本地元数据缓存未命中时取不到提供方元数据、找不到服务。2.1.6 起守卫只放过内部模块里这两个接口（与消费端不经过滤器链时只认的两个接口相同，调用方仍要过 mTLS 握手），业务模块里的同名接口、Dubbo 其他内部服务（指标服务、MCP 等）照常核对。

消费方只需升级版本；用了 2.1.5 的都升到 2.1.6。

`2.1.7` 收掉服务身份第一期推迟的 7 条小问题（行为变化；公共 API 一处不兼容：`OpenBaoCertificateAuthorityClient` 构造器加必填的信任包指纹参数，只有 utils 自己的自动配置调用它）：
- 建流时连接未就绪不再算身份拒绝：取不到连接、连接已断开、TLS 握手没在本次调用的剩余时间内完成（仍封顶 3 秒）、握手途中连接断开或读写失败，都还没发请求帧，标“未发出”并抛网络错误，统一重试按透明重试处理（gRFC A6），不记 `fleet.rpc.identity.decisions`；只有 TLS 层报错（证书不受信任、对端报警、对端回的不是 TLS 数据）仍记 `handshake_failed` 并拒绝；对端不回话就断开（如提供方还是明文，Dubbo 的端口认不出 TLS 就关连接）也算连接未就绪，重试到截止时间后失败，排查看消费端 `SslClientTlsHandler` 的 ERROR。
- injvm 调用（同一进程）：提供方记 `allowed`、原因 `local`，调用方是本服务自己，严格模式也不拒绝；消费方引用不是 Triple 协议族（`tri`、`grpc`）的远程协议（如 `dubbo`）时两种模式都按 `no_tls` 拒绝（只有它们在建流前核对服务端证书）；没写协议的引用由守卫限定为 `tri,grpc`，提供方同时导出别的协议时不会被随机选到。
- 身份文件换证书时临时文件先刷盘、改名后刷目录（同 Lucene、Kafka 的做法）；启动时私钥与证书不是一对（换证书在两次改名之间中断）与缺失、过期一样用 AppRole 重新取证。
- 运行中证书过期改用 AppRole 时，先按 `fleet.security.identity.bundle.sha256` 核对从磁盘重读的信任包，不符就不连 OpenBao。
- 消费端换证书刷新连接时，过渡补丁 3 在刷新前后保住重连用的承诺引用：与之并发的 Dubbo 断线重连不再因此失败，只剩 `initBootstrap` 执行的几毫秒内仍可能失败一次（由 Dubbo 的重连重排）。
- 身份桥查找不加锁，单独安装随应用模型销毁移除；过渡补丁 2 的反射按通道类缓存；`bcpkix-jdk18on` 由 `api` 改为 `implementation`（公共接口不含 BouncyCastle 类型，使用方运行时照常带上，直接 import 它的要自行声明依赖）。
- 补测试：双向流两侧核对（客户端流在调用端与双向流同一段代码）、OpenBao 接得通 TCP 却不应答时证书过期的启动在超时内失败。

消费方只需升级版本。回滚：退回 2.1.6。

`2.2.0` 加内部 HTTP mTLS（服务身份第二期，缺省不开）并拆出身份核心（配置一处不兼容：信任域改读共用的 `fleet.security.trust-domain`，不再读 `fleet.security.rpc.trust-domain`）：
- 身份核心挪到新子制品 `com:fleet-identity:1.0.0`（包名不变，不依赖 Dubbo 与 Servlet），网关可以单独引入；utils 以 `api` 引入它，身份的测试夹具（`TestPki`、`FakeIdentitySource` 等）以 `test-fixtures` 分类器发布。`FleetServiceIdentityAutoConfiguration` 拆成 fleet-identity 的 `FleetWorkloadIdentityAutoConfiguration`（RPC 或 HTTP 任一启动模式不是 off 就建身份来源）与 utils 的 `FleetDubboIdentityAutoConfiguration`（只接 Dubbo）。
- 内部 HTTP：`fleet.security.http.mode` 默认 `off`，行为同 2.1.7。打开后各服务 HTTP 端口（含独立管理端口）用身份证书走 HTTPS（`client-auth: want`，证书换新不重启），servlet 服务按策略表的 HTTP 部分核对调用方证书身份，新增内部 HTTP 客户端 `FleetInternalHttp`（Nacos 加 LoadBalancer 选实例、灰度不回落、按目标服务核对身份）。详见 `docs/ai-coding/AUTH_SPEC.md`「内部 HTTP mTLS」。
- utils 新引入 `spring-cloud-starter-loadbalancer`；`fleet-observability` 升 0.1.5（路由观测加跳 `http_consumer`）。

升级步骤：先在 Nacos `FLEET_SECURITY/fleet-security-policy.yaml` 发布 `fleet.security.trust-domain`（旧键先留给 2.1.x 的服务），再升级并重启服务；没有新键时模式不是 off 的服务启动失败并写明缺这一项。回滚：退回 2.1.7（新键与 `http` 一节可以留在 Nacos，2.1.7 不读）。

`2.2.1`（`fleet-identity` 1.0.1）修 2.2.0 在接入 ai、网关时发现的三处问题（行为变化，公共 API 不变）：
- 内部 HTTP 客户端的 `webClient` 在服务带 reactor-netty（WebFlux）时改用 Netty 连接器：调用方取消流式响应（例如用户关掉页面）时真正关掉到上游的连接，上游随之停下；2.2.0 用 JDK 连接器，取消后连接还开着。
- `FleetInternalHttp` 关闭时不再等在途请求（JDK `HttpClient#close` 会一直等到流式响应结束，应用关不掉）。
- 独立管理端口按 Spring Boot `ManagementPortType` 的口径判定：管理端口写 0（随机端口）也是独立端口，同样上 TLS。

消费方只需升级版本。回滚：退回 2.2.0。

`2.2.2`（`fleet-identity` 1.0.2）修服务身份第二期终审的两处问题（行为变化，公共 API 只增不改）：
- 内部 HTTP 客户端在 TLS 模式下，负载均衡之后的地址必须是 https：注册中心的实例没声明 TLS（Nacos 没有 `secure` 元数据时，LoadBalancer 会把 https 基址重建成 http）就抛 `InsecureInstanceException`、请求不发出，记 `fleet.http.identity.decisions{side=client, reason=insecure_instance}`。2.2.1 会静默退回明文、绕过身份核对。走不走 TLS 由本服务的模式决定，注册中心的自报信息只可能导致拒绝，不可能导致降级。
- servlet 服务的 HTTP 身份过滤器改为挂到每一条安全链（发布 `Customizer<HttpSecurity>`，服务自己加的链也覆盖到），并加启动守卫：HTTP 启动模式不是 off 时，`springSecurityFilterChain` 里任一条链（含 `web.ignoring()` 生成的空链）缺身份过滤器就启动失败。
- `fleet-identity` 1.0.2：判定原因加 `INSECURE_INSTANCE`。

消费方只需升级版本；用 `web.ignoring()` 绕开 Spring Security 的服务要改用注入的 `HttpSecurity` 建链。回滚：退回 2.2.1。

`2.2.3` 给 `FleetOAuth2Clients` 加 `webClientConfiguration(注册ID)`（公共 API 只增不改）：`WebClient.builder().apply(...)` 的构建配置，即 Spring Security 文档的 `oauth2Configuration()` 写法，每个请求建立时从当前线程记下当前用户与 servlet 请求，再挂上与 `webClientFilter(注册ID)` 相同的过滤器。叠在内部 HTTP 客户端上必须用它：`FleetInternalHttp#webClient(服务)` 的负载均衡在 `boundedElastic` 线程上往下调（Nacos 的响应式服务发现在那条线程上取实例），排在后面的 `webClientFilter` 只能从 Reactor 上下文取当前用户，而 Spring Security 放进去的值到第一次读取时才从当时线程取，换线程后取不到，令牌交换失败（`未取得访问令牌，已阻止调用下游`）。`fleet-identity` 仍是 1.0.2。

消费方把 `.filter(clients.webClientFilter(注册ID))` 改成 `.apply(clients.webClientConfiguration(注册ID))`；不经内部 HTTP 客户端、过滤器在订阅线程上执行的可以不改。回滚：退回 2.2.2。

`2.2.4` 修服务身份证书续期失败（2026-12-04 各服务证书到期）：腾讯 COS SDK（cos_api 5.6.283）依赖已停更的 `bcprov-jdk15on` 1.70，它与 `bcprov/bcutil-jdk18on` 1.85 同包同类、坐标不同，Gradle 不当冲突处理；在 IDEA 与 Spring Boot 胖包的类路径里排在 bcutil 前面时，旧的 `MiscObjectIdentifiers` 遮住新版，`JcaContentSignerBuilder` 初始化失败，续期生成 CSR 一直报 `NoClassDefFoundError`（启动时不生成 CSR，所以服务照常起来，要到续期才暴露）。cos_api 的依赖改为排除 `bcprov-jdk15on`，统一用 jdk18on；POM 带排除，消费方的运行时类路径随之干净。新增 `BouncyCastleClasspathTest`：运行时类路径不得出现 `*-jdk15on` 的 BouncyCastle，且能生成续期用的 CSR。`fleet-identity` 仍是 1.0.2。

消费方只需升级版本，IDEA 里要重新加载 Gradle 才会去掉旧包。回滚：退回 2.2.3（续期会再失败）。

`2.2.5`（`fleet-identity` 1.0.3）是服务身份第三期：用户上下文令牌。公共 API 只增不改（枚举加了一个值，见下），开关缺省 off，off 时行为不变：
- Dubbo 提供方凭 user 签发的事务令牌（`txntoken+jwt`，ES256，寿命 300 秒）知道“替哪个用户、在哪个租户办事”。策略表里标了 `user-context: required` 的接口，消费方过滤器 `TxnTokenConsumerFilter` 带上本请求的令牌；提供方过滤器 `TxnTokenProviderFilter` 验证后核对范围、租户与方法权限码，再写入 `UserContextHolder` 与 `TenantContextHolder`。新包 `com.kellen.security.txn`。
- 资源服务器给每个外部请求开一个会话，第一次用到才向 user 的令牌服务申请，一个请求至多一张。业务上下文凭令牌经新契约 `UserContextRpcService#current()` 取 user 签名的形式，缓存只存签名的形式、读出时验签。信任域内的调用方转来的 `Txn-Token` 头，与访问令牌逐项核对后沿用。
- 模式 `fleet.security.user-context.mode`（off、permissive、strict，经 Nacos 实时互切）；不是 off 时 RPC 与 HTTP 的模式都必须是 strict。新指标 `fleet.user.context.decisions`、`fleet.txn.token.acquisitions`、`fleet.txn.jwks.fetches`。
- `fleet-identity` 1.0.3：OpenBao Transit 签名客户端（`TransitOperations`、`OpenBaoTransit`；证书认证登录、换证后重新登录；签名计 `fleet.identity.transit.sign`）与测试夹具 `FakeTransit`。utils 的测试夹具加 `TestTxnTokens`。
- ops：Nacos 策略表模板加用户上下文一节与路由 `user-tts`，`http.mode` 改成与运行中一致的 strict，删掉已退役的 `rpc.trust-domain`；user 模板加令牌服务登记表与 `/internal/tts/**` 放行路径；`verify_configuration.py` 核对登记表、受众与路由一致；告警加 `FleetTransitSignFailures`。

消费方升级版本即可。注意三点：`SecurityContextResult.Status` 新加 `TXN_TOKEN_REJECTED`（403“事务令牌无效”），对它写了穷举 `switch` 的代码要补分支；服务自己提供业务上下文来源时，bean 名要用 `securityContextSource`；不是 user 的资源服务器会自动多一个 `UserContextRpcService` 的 Dubbo 引用（启动时不初始化）。开关怎么切见 [认证规范](docs/ai-coding/AUTH_SPEC.md)「用户上下文令牌」。回滚：开关改回 off，或退回 2.2.4。

`2.2.6` 是服务身份第三期的终审修复，只发 utils（`fleet-identity` 仍是 1.0.3）。公共 API 只增不改（`TxnTokenSession#inboundTenant()`）：
- 取不到事务令牌的公钥集合时报暂不可用。Nimbus 的限频也挡缓存为空或到期时的阻塞加载，user 不可用期间每 30 秒只有前两次真的去取；限频挡下时若最近一次取是失败的，验证报 `keys_unavailable`（strict 回 503），不再记成 `unknown_key`。`SignedContextCodec` 的 `verify` 与 `decode` 遇到它抛 `TxnTokenRejectedException`，不再当成验不过；`SecurityUserCache` 按暂不可用处理，Redis 里的签名副本不删、也不重新取。
- 资源服务器沿用入站事务令牌、请求又没带租户头时，按令牌里的租户取业务上下文，不再落到缺省租户的 `_` 键。
- ops：`verify_configuration.py` 加门禁，用户上下文模式不是 strict（且 RPC 不是 off）时策略表必须有旧接口 `SecurityContextRpcService`（provider user）；告警加 `FleetTxnTokenIssuanceUnavailable`（令牌端点签不出事务令牌，故障持续期间一直触发）；认证规范写明 permissive 回退与回滚的前提。
- 测试：`UserContextRpcService#current()` 经真实 Triple 加 mTLS 的集成测试（tlsTest）。

消费方升级版本即可；自己调 `SignedContextCodec` 的 `verify`、`decode` 的代码，要把 `keys_unavailable` 当技术故障处理（各服务目前都不直接调）。回滚：退回 2.2.5。

`2.3.0`（`fleet-identity` 1.1.0）升 Spring Boot 4.1.3、Spring Cloud 2025.1.5（原为 4.0.9、2025.1.4；4.0.x 的免费支持 2026-12-31 结束）。公共 API 不变：
- Boot 4.1 把 OAuth2 资源服务器的自动配置拆成解码器（`OAuth2ResourceServerAutoConfiguration`）与过滤器链（`web.OAuth2ResourceServerWebSecurityAutoConfiguration`）两个类，Fleet 排在两者之前；解码器定制器改用新包的 `JwkSetUriJwtDecoderBuilderCustomizer`（`servlet` 包的旧接口 4.1 标了将删除）。过滤器链仍只由 Fleet 声明；解码器与 4.0 一样由 Boot 按 `issuer-uri` 建，装上 Fleet 的校验器与算法定制器，再交给 Fleet 的过滤器链用。行为不变：`FleetResourceServerBootSplitTest` 守着装配，`FleetResourceServerTest` 守着只收 RS256。4.1 的解码器配置不再限定应用类型，类路径上同时有 servlet 与 reactive 两套类的服务会多出一个没人注入的闲置解码器（gateway、ai、ai-agent），延迟构建，不影响认证。
- Seata、Dubbo 的环境后处理器还登记在 Boot 的旧键下，4.1 照常执行，新测试 `LegacyEnvironmentPostProcessorKeyTest` 守着；4.2 起不再读旧键，所以暂不升 4.2。
- `fleet-identity` 1.1.0 只为发布 POM 换基线：它导入的 Boot、Spring Cloud BOM 随根项目变了，class 与 1.0.3 相同。`fleet-observability` 0.1.5、`traffic-canary` 0.1.1 的 jar 与 POM 都没变，不重发。

还在 Boot 4.0 的服务不能用 2.3.0：新的 class 引用了 4.1 才有的类。消费方把 Boot 升到 4.1.3、Spring Cloud 升到 2025.1.5，写了 `fleetIdentityVersion` 的改为 1.1.0；测试里引用旧类 `servlet.OAuth2ResourceServerAutoConfiguration` 的同样一换二。回滚：服务与 utils 一起退回 Boot 4.0.9、utils 2.2.6。

`2.4.0`（`fleet-identity` 1.1.1，新子制品 `fleet-test-support` 1.0.0）删 MinIO，S3 兼容存储改用 AWS SDK v2；用到中间件的测试改在 CI 起临时容器。公共 API 不兼容，消费者只有 ai：
- 删除 MinIO 平台与 `io.minio:minio`（连同它独有的 simple-xml-safe、commons-compress、snappy-java）。S3 兼容存储（RustFS 等）改走 X File Storage 的 `AmazonS3V2FileStorage`：AWS SDK for Java v2（`api` 带出 `s3`、`apache5-client` 与它们的 BOM 2.60.2；BOM 是 Gradle 平台，按源码引用 utils 的组合构建也拿得到版本；不带 Netty 异步客户端），支持上传、查存在、签名下载。OSS、COS 的代码一字未动。
- X File Storage 从 `x-file-storage-spring` 换成核心包 `x-file-storage-core`：`ObjectStorageConfig`（`@EnableFileStorage`）删除，`PrivateObjectStorageService` 不再是 Spring bean，调用方用自己装配的 `FileStorageService` 构造。
- 浏览器表单直传（`createUploadPolicy`）只有 OSS、COS；S3 兼容平台调用时抛 `UnsupportedOperationException`。
- 测试：PostgreSQL、RocketMQ、Seata、Keycloak 与对象存储的测试都改成 `src/integrationTest` 里的容器测试，由新子制品 `fleet-test-support`（见 [fleet-test-support/README.md](fleet-test-support/README.md)）起临时容器，只在 CI 跑，汇总检查不许跳过；连 NAS 的环境变量开关与真库测试删除。Keycloak 合约在 HTTP 与 HTTPS 下各跑一遍，HTTPS 证书由 `fleet-identity` 测试夹具新增的 `TestPki.issueTlsServer` 现签。
- `fleet-identity` 1.1.1 只改了测试夹具（`TestPki.issueTlsServer`），class 与 1.1.0 相同。`fleet-observability` 0.1.5、`traffic-canary` 0.1.1 没变，不重发。

ai 随这次改动删 MinIO 类型、S3 兼容改用 AWS SDK v2（ai 2.1.5）；其它服务不用存储门面，升级版本即可，各自的中间件测试改用 `fleet-test-support`。回滚：ai 与 utils 一起退回 ai 2.1.4、utils 2.3.0；库不用动（迁移只软删了 MinIO 配置、改了历史映射，没有改表结构）。

`2.5.0`（新子制品 `fleet-resilience` 1.0.0，`fleet-identity` 1.2.0，`fleet-test-support` 1.1.0）加服务间熔断与并发上限，收紧服务之间与访问中间件的超时（kellen-workspace 的服务间熔断设计稿 `docs/superpowers/specs/2026-12-15-service-resilience-design.md`）。熔断与并发上限的开关缺省 off，off 时什么也不做；超时不随开关：
- 新子制品 `com:fleet-resilience:1.0.0`：Resilience4j 2.3.0 的熔断器加三档开关（off、observe、enforce）、按“目标 + 泳道”的熔断与调用方并发计数、提供方并发计数、指标与日志。不依赖 Dubbo、Servlet 与 Reactor，utils 以 `api` 引入，网关单独引入。开关与阈值在 Nacos `traffic-governance.yaml` 的 `fleet.resilience`，改了不用重启。见 [fleet-resilience/README.md](fleet-resilience/README.md)。
- Dubbo：调用方加两个集群过滤器，`CallerLimitClusterFilter`（每个接口、每个泳道同时在途 50 个，在统一重试外面）与 `CircuitBreakerClusterFilter`（每次尝试过熔断，在统一重试里面）；提供方加 `ProviderLimitFilter`（每个进程同时处理 32 个请求）。拒绝时回 Triple `RESOURCE_EXHAUSTED`，统一重试把它归为过载、不重试。本进程拒绝（接口不在身份策略表、取不到事务令牌、对方身份没核对上）抛出前标上新的 `LocalRejection`，不算对方的失败。`TriRpcStatus` 登记进 Dubbo 序列化白名单（`security/serialize.allowlist`），过载状态才传得到调用方。
- 内部 HTTP `FleetInternalHttp`：接上熔断与并发上限（`restClient` 用信号量，按目标与泳道计；`webClient` 用连接池，目标的每个实例 50 条，排队 1 秒）。超时：连接 2 秒（原 5 秒）；`restClient` 没给时限时 5 秒（原为不限）；`webClient` 等响应头 8 秒、正文两段数据之间 45 秒（原都不限）。键在 `fleet.http.internal.*`。拒绝时按 I/O 失败抛出，原因是 `CallRejectedIOException`。`FleetOAuth2Clients#webClientConfiguration` 把取令牌的过滤器插到最前面，排在负载均衡与熔断外面，Keycloak 变慢不再算成目标服务的失败。
- 新工具 `com.kellen.http.sse.SseHeartbeat`：SSE 流一订阅就发一行注释，之后每 15 秒一行。
- Redisson 只重发 1 次（原 4 次），间隔 100–200 毫秒；Nacos `redis.yaml` 模板加命令超时 1 秒、连接超时 2 秒。Redis 卡住时一条命令最坏约 2.2 秒，CI 容器测试实测 2189–2225 毫秒。
- 资源服务器取 Keycloak 元数据与公钥：连接 2 秒、整次请求 5 秒（`fleet.security.oauth2.jwk-set.*`；原为库缺省的各 30 秒，公钥接口卡住时实测 60 秒才回 401），改用 JDK 客户端，对方一点一点吐字节也在整次时限内断开。
- `fleet-identity` 1.2.0：OpenBao Transit 签名会话单独设超时 `fleet.security.identity.openbao.transit.*`（缺省连接 1 秒、读 2 秒）；领证书与续期仍是 5 秒、10 秒。
- `fleet-test-support` 1.1.0：新 `SharedRedis`（Redis 7.4 前面挡一个 Toxiproxy，造卡住、断开），`SharedRocketMq.timerProgress()`（延时消息等不到时诊断）。
- ops：Nacos 模板（`traffic-governance.yaml` 加 `fleet.resilience`，先 observe；`redis.yaml` 两个超时；`gateway-spring.yaml` 连接 2 秒、响应 9 秒、限流超限交给统一出错处理、按登录用户限流、四条长接口路由；`rag-spring.yaml` 图谱查询 7 秒）；三条告警、看板“服务间调用”一行与 promtool 夹具；`verify_configuration.py` 按请求方法匹配路由。
- Dubbo 提供方出口整形异常（kellen-workspace 的设计补充 `docs/superpowers/specs/2026-12-16-provider-exception-transport-design.md`）：新 `ProviderExceptionFilter`（顺序 −200,000）把经过提供方过滤器链出去的异常换成三种一定传得过去的形状，不带原因、被抑制的异常和栈，描述与消息截到 1,024 字，整形与记日志自己出错也照样回固定的那句话；`ExceptionFilterExclusion` 给每个服务的 `filter` 追加 `-exception`，去掉 Dubbo 自带的 `ExceptionFilter`；`ProviderTraceContextCapture`（顺序 0）在 OTel agent 开的服务端 span 里记下上下文，整形记日志时恢复，日志带上 trace_id。以前异常的对象图里有类不在序列化白名单时编码失败，Dubbo 3.3.7 断开整条连接，同一连接上的在途调用一起失败；现在只有出错的这一个调用失败。
- `fleet-observability` 0.1.5、`traffic-canary` 0.1.1 没变，不重发。

公共 API 有一处不兼容：`FleetInternalHttp` 的构造器从 5 个参数变成 7 个（加 `FleetResilience`、`FleetInternalHttpProperties`），自己 new 它的要改（ai 的 `AgentInstances`），用自动配置的 bean 不受影响。行为变化：`restClient(服务)` 原来不限时，现在 5 秒；内部 HTTP 的连接超时由 5 秒改为 2 秒；Redis 卡住时更快失败；Dubbo 调用方不再收到提供方的原异常（类、消息、原因与栈），业务异常只剩一句固定的话，排查按 trace_id 查提供方日志。

升级步骤：先发三个子制品再发 utils，各服务与网关（1.5.0）跟版本；Nacos 发布 `fleet.resilience`（`mode: observe`）与 Redis 超时；逐个重启，ai-agent 先于 ai（新版 ai 靠心跳判断 ai-agent 还活着）；网关先停，再发布 `gateway-spring.yaml`（引用网关 1.5.0 才有的 `userKeyResolver`），再启动；全部服务升到 2.5.0、核对没有“达到阈值”的记录以后，才把 `mode` 改成 enforce（2.4.0 及更早的服务解不出过载状态）。回滚：熔断或并发上限误伤时 `mode` 改 off，立即生效；超时太短就改 Nacos 里的值、重启对应服务；代码退回 2.4.0 之前先把 `mode` 改回 observe 或 off（2.4.0 同样解不出过载状态），再退版本，Nacos 里多出来的键旧版忽略；网关先停，恢复上一版 `gateway-spring.yaml` 与网关版本再启动。提供方异常的整形不设开关，出问题按 utils 版本回滚：退回 2.4.0 即恢复 Dubbo 的 `ExceptionFilter`，传不出去的异常断开整条连接的问题也随之回来。

`2.5.1`（`fleet-observability` 0.1.6）修流式响应偶发截断。异步推送开始以后，接口线程上还有两处在碰响应头，和推送的线程同时改 Tomcat 不加锁的响应头，会出空指针、截断响应，Tomcat 回收这次响应时还会再报一次空指针。2.5.0 的 SSE 心跳一订阅就发第一行，碰上的机会变多：ai 本机全量构建 256 例中出过 1 次。
- 安全响应头改在请求开头写：新 `FleetSecurityHeadersAutoConfiguration` 打开 Spring Security 自带的 `HeaderWriterFilter#setShouldWriteHeadersEagerly`，以 `Customizer<HttpSecurity>` 应用到每条安全链（utils 的 Actuator 链、资源服务器链与服务自己加的链）。Spring Security 默认等过滤器链返回后在接口线程上补写；spring-security 9175 号的修复只防重复写，管不到这种情况。代价在缓存头：接口用 `ResponseEntity` 或 `setHeader` 设的 `Cache-Control` 仍替换安全头的值，但安全头带的 `Pragma: no-cache`、`Expires: 0` 留着（原来晚写时，接口设了缓存头，安全头就一个都不写）。有 `max-age` 时 `Expires` 不起作用（RFC 9111 §5.3），`Pragma: no-cache` 却会让 Chromium 把响应当作不能直接复用；要让浏览器缓存的接口，所在的链关掉缓存头（`headers.cacheControl(cache -> cache.disable())`），缓存头全由接口自己写。304 响应也会带上缓存头。现有服务的接口都不让缓存，不受影响。
- `fleet-observability` 0.1.6：Servlet 观测过滤器在异步开始以后退出时只记路由，响应类型留到写出或完成时再读，原来在接口线程上读 `Content-Encoding`。只影响开了 `fleet.observability.enabled` 的服务（Mac 上的运行脚本都开着）。
- `fleet-resilience` 1.0.0、`fleet-identity` 1.2.0、`fleet-test-support` 1.1.0、`traffic-canary` 0.1.1 没变，不重发。

公共 API 不变。有流式接口的 ai、ai-agent 跟 2.5.1；其余服务没有流式接口，可以留在 2.5.0，下次改到时再跟。发布：子制品先发，`./gradlew :fleet-observability:publish :publish`。回滚：退回 2.5.0，安全头恢复晚写，偶发截断随之回来。

`2.6.0`（`fleet-identity` 1.3.0）按环境参数化运维配置，并让服务能在 Kubernetes 上取证、过探针。现在没有集群，开发环境的行为不变：新开关都缺省关。
- 环境：运维目录从 `ops/github-dev/` 上移到 `ops/`；Nacos 模板与清单里的环境名改成记号 `${FLEET_ENV}`、`${FLEET_ENV_UNDERSCORE}`、`${FLEET_ENV_UPPER}`，渲染时整篇替换；渲染、发布、维护与启动脚本用 `--env <环境名>` 选环境，写操作必须显式给，只读缺省 `github-dev`。私有环境文件要自己写明 `GITHUB_NACOS_NAMESPACE` 并与 `--env` 一致，留着 `GITHUB_NACOS_DEV_*` 旧键会被拒绝；渲染结果放 `nacos-rendered/<环境名>/<分组>/`。服务引导配置改读 `GITHUB_NACOS_SERVER_ADDR` 与 `GITHUB_NACOS_NAMESPACE`，都不带默认值，`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读、不留别名。
- 地址只有一处：Nacos 里全部地址与端口收进共享地址表 `reuse-configuration.yaml`（新增 Qdrant、OpenBao、RAG 引擎、四个模型接口、网关对外地址、管理台来源），其它 dataId 只引用 `${custom.*}`，`verify_configuration.py` 拦住写在别处的地址。`GITHUB_KEYCLOAK_ISSUER_URI` 改为渲染进 Nacos；网关对外地址与管理台来源不再带 localhost 缺省，私有输入文件要补 `GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS`、`GITHUB_OPENBAO_URI`。Redis 逻辑库号不再带缺省 `12`，没写过 `GITHUB_REDIS_DATABASE` 的私有输入文件也要补（开发环境是 `12`），漏给时渲染失败。换服务器的步骤见 `ops/README.md`。
- Kubernetes 取证：`fleet.security.identity.openbao.bootstrap=kubernetes` 时凭 Pod 的投射令牌经 OpenBao 的 Kubernetes 认证登录，不用 AppRole；令牌文件 `kubernetes.token-file` 必填，角色 `kubernetes.role` 不填为服务名；私有目录由服务自己建；信任包可从目录外读（`fleet.security.identity.bundle.file`），身份来源启动时对装进内存的那一份再按指纹核对一次；`fleet.security.identity.openbao.namespace` 给每个请求加命名空间头。指标 `fleet.identity.renewals` 的 `method` 多一个取值 `kubernetes`。
- 匿名探针：策略开关 `fleet.security.http.anonymous-probes`（缺省 false）为 true 时，没有客户端证书的 `GET /actuator/health/liveness` 与 `/actuator/health/readiness` 放行，其余请求照旧；模板里是 `${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES:false}`。
- `fleet-observability` 0.1.6、`fleet-resilience` 1.0.0、`fleet-test-support` 1.1.0、`traffic-canary` 0.1.1 没变，不重发。
- 引导合同修订（2026-12-25，只改 `ops` 的校验脚本、测试与文档，制品不变、不另发版）：维护者定把 Nacos 的地址、命名空间、账号、口令写回各服务三个 profile 的引导配置当缺省值，同名变量照旧可以覆盖。`verify_configuration.py` 改为要求四项写成 `${变量:缺省值}`：每个 profile 的命名空间与账号缺省值只认自己的环境（`github-dev`、`github-test`、`github-prod` 与各自的 `<环境名>-app`，管理员 `nacos` 不许当缺省值），dev 与 test 必须带口令缺省值、prod 可以不带，同一个 profile 的 9 个服务缺省值逐项相同。上面“都不带默认值”的说法到此为止。

公共 API 有一处不兼容：`RenewingWorkloadIdentitySource` 的构造器多一个必填的信任包指纹参数（只有 `fleet-identity` 自己的自动配置调用它）。其余向后兼容：`OpenBaoSettings` 与 `HttpSecurityPolicy` 两个记录各多了组件，原来的构造器都留着；`CertificateAuthorityClient` 多一个带缺省实现的 `bootstrapMethod()`；`HttpAccessReason` 多一个 `ANONYMOUS_PROBE`。升级步骤：先发 `fleet-identity` 再发 utils（`./gradlew :fleet-identity:publish :publish`），各服务与网关跟版本并把三个 profile 的引导配置改成新变量名；本机先停服务，私有引导文件与 `dev.env` 改键名、补 `GITHUB_NACOS_NAMESPACE`，再把 `DEFAULT_GROUP`、`FLEET_SECURITY` 两个分组各渲染、各 CAS 发布一次，都读回一致才统一启动（策略文件多了 OpenBao 地址的引用与缺省关的匿名探针开关）。回滚：代码（各服务与 kellen-workspace）、私有引导文件与这次发布的几份 dataId 同进同退，不能只退一边；Nacos 用发布前的快照反向发布，私有文件用改名前的备份恢复，顺序见 `ops/nacos/README.md` 的「回滚」。

`2.6.1`（`fleet-identity` 1.3.1）修正服务在 JRE 镜像里起不来的问题，并带上镜像、Compose 与 Kubernetes 的交付配置。公共 API 不变，开发机的行为不变。
- 续期抖动的随机源：1.3.0 用 `RandomGenerator.getDefault()` 取续期抖动，缺省算法在 `jdk.random` 模块里，只带 JRE 的镜像（`eclipse-temurin:21-jre`）没有这个模块，服务一启动就失败；开发机与 CI 的测试跑完整 JDK，所以 2.6.0 没有暴露。1.3.1 改用 `java.util.Random`（`RenewalSchedule.jitterSource()`）：抖动只为错开各实例的续期时刻，不要求密码学强度。`RenewalScheduleTest` 另起一个只带 `java.se` 模块的 JVM 守住这一点。
- 交付配置（都在 `ops/` 与 `.github/workflows/`，不进 Maven 制品）：中间件的 Compose 定义、镜像摘要锁与初始化脚本 `ops/compose/middleware/`（NAS 与 Linux 两种主机），服务的 Compose 定义 `ops/compose/services/`，服务镜像 `ops/image/`，Helm chart `ops/k8s/fleet/`，新环境的置备脚本 `ops/scripts/provision_env.py`、`fresh_environment.py`、`terraform_env.py`，可复用的服务镜像流水线 `service-image.yml`；Keycloak 与 OpenBao 的 Terraform 改为按环境给变量。做法见 `ops/README.md` 与各目录下的 README。
- 没有 mybatis-mate 授权的环境：`provision_env.py service-env` 在 `GITHUB_MYBATIS_GRANT`、`GITHUB_MYBATIS_LICENSE` 没给全时让服务排除 `mybatis.mate.autoconfigure.MpmAutoConfiguration`（Compose 的 `SPRING_AUTOCONFIGURE_EXCLUDE`、chart 的 `autoconfigureExclude`）并提示增强能力不可用；给全了就不排除。离线镜像包（`bootstrap.py`）只认恰好一个镜像且摘要等于锁定值。
- `fleet-observability` 0.1.6、`fleet-resilience` 1.0.0、`fleet-test-support` 1.1.0、`traffic-canary` 0.1.1 没变，不重发。

要做成镜像的服务都跟 2.6.1，只在开发机上跑的不受影响。发布：子制品先发，`./gradlew :fleet-identity:publish :publish`。回滚：退回 2.6.0，服务只能跑在完整 JDK 上。

`2.7.0`（`traffic-canary` 0.2.0）把 dev、test、prod 三份引导配置并成一份，灰度从“本机固定一条线”改成按名单和比例选人（维护者 2026-12-26 定）。
- 一份配置：各服务只留 `application.yml` 与 `application-prod.yml`，缺省就是 `prod`，连的还是 `github-dev` 那一套环境。`application-prod.yml` 第二段（`on-profile: canary`）只写灰度实例的差别，`APP_ENV=prod,canary` 起的就是灰度实例；网关没有灰度实例。多出别的 profile 文件时 `verify_configuration.py` 报错。
- 灰度规则：Nacos 新增 `canary.yaml`（标签、签名密钥、有灰度实例的服务、登录名名单、比例），9 个服务都导入，发布后立刻生效、不用重启。它接替 `local-canary.yaml` 和 `traffic.governance.canary` 下的 `http-tag`、`service`、`require-grant`、`rpc-sources`、`routes`。谁走灰度、下一跳去哪、凭据认不认，都由子制品里的 `CanaryPolicy` 判断，网关、内部 HTTP、Dubbo 与消息共用这一份。
- 灰度请求：目标服务有灰度实例就去灰度实例，没起来就报错、不悄悄换成正常实例；没有灰度实例就走正常实例，标记照样往下传。凭据每一跳现签、45 秒有效，只在入口核对一次，长请求不会因为凭据过期在半路被拒。utils 的异步线程池把标记带到子线程。
- 消息：灰度标记随消息走、消费时还原。正常实例的消费组与订阅不变，遇到归灰度实例的消息就跳过，它自己处理失败、等着重投的除外；消费方没有灰度实例时由正常实例处理（原来灰度实例发出的消息只有同一条线的消费者收，没有就没人处理）。
- 部署：Compose 清单里除网关外每个服务多一个 `<服务>-canary`，缺省不起；chart 的服务可以加 `canary`，多出一个 Deployment；`start_service.py` 加 `--canary`。`provision_env.py`、`fresh_environment.py` 去掉 `--profile`，`APP_ENV` 不再是部署参数。
- `fleet-observability` 0.1.6、`fleet-resilience` 1.0.0、`fleet-identity` 1.3.1、`fleet-test-support` 1.1.0 没变，不重发。

公共 API 不兼容的地方：`CanaryContext.Snapshot` 只剩标签；`CanaryTargetResolver`、`CanaryTarget`、`InstanceCanaryLane`、`MqInstanceLane` 与 `TrafficGovernanceProperties.Canary` 已删，改问 `CanaryPolicy`；`FleetInternalHttp`、`MqTemplate`、收发钩子、`CanaryGrantBindingFilter`、`ReqInterceptor`、`ReqConfig` 的构造参数换成或多了 `CanaryPolicy`。用自动配置的 bean 不受影响；测试里自己拼最小应用、只扫描 `com.kellen.config.web` 的，要导入 `CanaryAutoConfiguration`。两个 Dubbo 灰度过滤器从子制品搬进 utils，网关不再带 Dubbo 相关类。

升级步骤：9 个服务一起升、一起重启，新旧混着跑时灰度请求会被拒。先发子制品再发 utils（`./gradlew :traffic-canary:publish :publish`）；渲染 Nacos 配置之前，先删掉渲染目录里旧的 `local-canary.yaml` 或换一个空目录，否则脚本报错；发布 `canary.yaml` 与 `traffic-governance.yaml`，还在跑的 2.6.1 不受影响；以前只跑过本机灰度线的环境，正常消费组是第一次启用，先把它的起点设到最新；再合代码、统一重启。`local-canary.yaml` 等全部服务升级以后再从远端删除。回滚：代码退回 2.6.1 并统一重启，Nacos 这两份恢复发布前的快照；远端的 `local-canary.yaml` 已经删掉的，要先从快照发布回去，2.6.1 没有它起不来。

`2.7.1` 把 Dubbo 升到 3.3.8，撤掉两处过渡补丁。公共 API 不变，Nacos 配置不用改。
- 消费端 TLS：新 `FleetClientTls` 把我们自己的 TLS 上下文直接交给 Dubbo（放在 Dubbo 的包里，因为它用的入口只在包内可见）。上下文建一次、长期用，每次握手现取当前证书与信任包；对方不在本信任域里，握手时就拒绝。换证书后用反射刷新各条连接的过渡补丁 3 与指标 `fleet.rpc.identity.consumer.refreshes` 随之删除。
- 主机名校验：只有这一个上下文不核主机名（证书里只有服务名，没有 IP），不再改整个进程的 Netty 缺省值；过渡补丁 1 与启动时的自检删除。
- 提供方照旧给每条新连接新建 TLS 上下文、每次完整握手。3.3.8 缺省会长期复用同一份，断线的一方凭旧会话就能接着连、不再核对证书，证书过期了也一样；`FleetCertProvider` 避开了它。
- 握手失败：3.3.8 要握手成功才算连上，这样的调用先按“未发出”失败，身份指标的 `handshake_failed` 基本不会再出现，排查看日志（见认证规范的“排查”）。
- 没有用 3.3.8 自带的证书更新（`dubbo.ssl.refresh-interval-ms`）：它只管自己读的证书文件，又按实例地址核证书，我们的证书里没有 IP。
- 状态异常：3.3.8 把提供方抛出的 Triple 状态写进 gRPC 状态尾部，不再整个序列化。状态码不变，调用方读到的描述前面多一截状态名（如 `RESOURCE_EXHAUSTED : busy`）；熔断与重试按状态码归类，不受影响。
- 连接断开时在途的调用改报 `UNAVAILABLE`（以前是 `CANCELLED`），统一重试对两种一样处理。
- 测试：3.3.8 已把流控额度放回事件循环里回收，测试任务不再关 Netty 哈希表的断言。
- 子制品都没变，不重发。

自己写了 Dubbo 版本的消费方要一起改成 3.3.8（现在只有 ai-agent）：`FleetClientTls` 用到 3.3.8 才有的类，留在 3.3.7 时第一次建 TLS 连接就报类找不到。新旧版本能混着跑，服务可以逐个重启。发布：`./gradlew :publish`。回滚：退回 2.7.0，ai-agent 的 Dubbo 一起退回 3.3.7。

`2.7.2` 修正“响应已经开始输出以后才出错，却当成处理完了”。公共 API 只增不改，Nacos 配置不用改。
- 新 `CommittedResponseExceptionResolver`，由 `CommittedResponseAutoConfiguration` 自动装到每个用 Tomcat 的 servlet 服务，排在 Spring 自己那一组异常处理器前面，只管已经开始输出的响应：对方自己断开了的只记 DEBUG；别的抛给容器，由它记一条带堆栈的错误（流式的会记两条）、断开连接，调用方会报错，看得出没收全，访问日志也记成失败。
- 以前这时响应照常收尾，调用方以为收全了：业务异常的，后面又接上一份错误报文；结果转成 JSON 转到一半失败的，Jackson 已经把括号补齐，收到的是一份少了几项、却合法的 JSON，日志里也只有一条没有堆栈的 WARN。对方自己断开时倒多记一条 WARN。
- 还没开始输出的不变，照旧由 `ApiExceptionHandler` 回统一报文。Tomcat 攒满 8 KB 才开始发，算好再返回的小响应碰不到这种情况。
- 牵涉 SQL 异常的，包过一层的也算，日志里只留 SQLState、厂商码与出错的位置，不写报错原文。
- `SseEmitter`、`StreamingResponseBody` 已经发过内容以后才超时的，以前照常结束，现在也断开、记错误。靠超时结束的长连接，要在超时回调里自己正常结束。
- 服务要换一种收尾办法，自己声明一个 `CommittedResponseExceptionResolver` 类型的 Bean。边算边发的接口该怎么写见[编码规范](docs/ai-coding/PROJECT_CODING_SPEC.md)的“错误码与异常”。
- 子制品都没变，不重发。

`ai` 2.3.2 自己带的那一份由 2.3.3 删掉，两份并存也不冲突。新旧版本能混着跑，服务可以逐个重启。发布：`./gradlew :publish`。回滚：退回 2.7.1。
