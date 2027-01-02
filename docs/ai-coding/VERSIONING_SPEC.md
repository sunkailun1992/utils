# 项目版本变更规范

本规范用于 AI 判断是否需要修改版本号、怎么修改版本号，以及公共包消费者如何同步。若用户在当前任务中明确指定版本号，以用户指定为准，并在交付说明里解释原因。

## 基础坐标

Java / Spring / Gradle 新项目默认使用以下基础坐标：

```groovy
group = 'com'
version = '1.5.2'
```

- 个人 GitHub 公共包统一使用 `com:utils` 和 `com:rpc-api`；美联使用 `com.kellen:utils` 和 `com.kellen:rpc-api`。同一个阿里云 Maven 仓库按 group 隔离制品路径，两边独立递增版本。不得把公司同步过来的 `com.kellen` group 或依赖坐标带入个人项目。
- 本次按用户要求将个人 utils 从误用的 `com.kellen:utils:1.4.9` 迁回 `com:utils:1.5.1`；所有个人消费者同步精确坐标。Java package `com.kellen.*` 保持不变，它与 Maven group 无关。后续补丁发布保持个人 `com` 坐标。远程个人版本清单已登记 `1.5.0`，本次不重复使用该版本；`1.5.1` 发布前须核对目标不存在。
- 非 Java 项目没有 Gradle `group`；如果存在 `package.json` 或其它制品版本，递增规则仍按本规范执行。
- 构建制品 `version` 不等同于接口版本、Nacos dataId 版本、流量治理头 `X-Release-Version`、数据库乐观锁 `version` 字段。

## 什么时候改 version

- 修改生产代码、运行时配置、构建脚本、数据库脚本、公共示例，或会改变制品行为的依赖版本时，本批未提交改动只提升一次 `version`。
- 纯 README、AI 编程规范、注释说明、非运行时文档改动，不强制提升制品 `version`。
- 独立运维边界：仅完全不进入 Maven 制品，且不改变 Java、打包资源、依赖或构建产物的 `ops/` 部署配置，可按 Git 提交与配置 SHA 独立交付，不提升 SDK 版本、不重复发布同版制品。交付须记录配置 SHA、目标服务、验证结果、发布观察和回滚。普通 application/Nacos/Spring 打包资源不属于此边界；凡 SDK 或打包资源行为变化，仍须提升版本、发布 Maven 制品并验证必要消费者。此边界不豁免配置安全、部署授权和真实环境验收。
- 只修改 Nacos 远程配置且没有提交仓库文件时，不修改仓库构建版本，但交付说明必须写清 dataId、group、namespace 和验证结果。
- 同一批改动后续补测试、补文档、修格式，不重复提升版本。

## 怎么改 version

项目内部采用小步补丁递增规则：

- 兼容修复、兼容内部增强、配置治理、测试修复、非破坏性调整：`x.y.z -> x.y.(z + 1)`。
- 当补丁位已经到 `9` 时，下一次升级进位：`x.y.9 -> x.(y + 1).0`。
- 不跳号：例如 `1.4.0` 默认升 `1.4.1`，不能直接升 `1.5.0`，除非用户明确指定或已经批准新的 release line。
- 不兼容 API、数据库、配置、RPC 契约或包坐标变化，才评估 minor / major 级别，并必须列出迁移步骤、消费者影响和回滚方案。

## 公共包和消费者

- `utils` 等公共包改动后，先提升公共包版本并发布到 Maven Local 验证。
- 消费者只引用已经存在的精确版本，不使用动态版本、版本范围或未发布的版本。
- 消费者升级公共包后，必须至少执行编译验证；涉及认证、租户、多数据源、Seata、Dubbo、网关头、序列化或数据库行为时补充测试。
- 公共包版本变化并从 `main` 发布该确定提交时，必须同步发布远程私有 Maven 制品；消费者仓库再更新依赖版本并验证。

## 子制品

- `fleet-observability`、`traffic-canary`、`fleet-identity`（2.2.0 起）、`fleet-resilience`（2.5.0 起）是独立坐标的子制品，各有自己的 `version`；改了哪个子制品的生产代码就提升它自己的版本，utils 的 POM 依赖它的新版本。子制品的代码没变、但发布 POM 里的依赖版本随根项目的 BOM 变了，也要提升该子制品的版本。
- 发布按制品分别执行：根项目 `./gradlew :publish` 只发 utils，改了的子制品各自 `./gradlew :<子项目>:publish`；版本没变的子制品不要再发（私服回 409）。发布前后都用私有工具 `maven-probe.py` 与 `maven-readback.py` 逐个核对。
- 2.2.0 的跨制品改动：`com:fleet-identity:1.0.0`（新）、`com:fleet-observability:0.1.5`、`com:utils:2.2.0`；`traffic-canary` 没变，仍是 0.1.1。
- 2.2.1：`com:fleet-identity:1.0.1`、`com:utils:2.2.1`；`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。
- 2.2.2：`com:fleet-identity:1.0.2`、`com:utils:2.2.2`；`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。
- 2.2.3：`com:utils:2.2.3`；`fleet-identity` 仍是 1.0.2，`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。
- 2.2.4：`com:utils:2.2.4`；`fleet-identity` 仍是 1.0.2，`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。
- 2.2.5：`com:fleet-identity:1.0.3`、`com:utils:2.2.5`；`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。两个都要发：`./gradlew :fleet-identity:publish :publish`。
- 2.2.6：`com:utils:2.2.6`；`fleet-identity` 仍是 1.0.3，`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。只发 utils：`./gradlew :publish`。
- 2.3.0：`com:fleet-identity:1.1.0`、`com:utils:2.3.0`；`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。两个都要发：`./gradlew :fleet-identity:publish :publish`。
- 2.4.0：`com:fleet-test-support:1.0.0`（新）、`com:fleet-identity:1.1.1`、`com:utils:2.4.0`；`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。三个都要发：`./gradlew :fleet-test-support:publish :fleet-identity:publish :publish`。
- 2.5.0：`com:fleet-resilience:1.0.0`（新）、`com:fleet-identity:1.2.0`、`com:fleet-test-support:1.1.0`、`com:utils:2.5.0`；`fleet-observability` 仍是 0.1.5，`traffic-canary` 仍是 0.1.1。四个都要发，utils 的 POM 依赖前两个，所以子制品先发：`./gradlew :fleet-resilience:publish :fleet-identity:publish :fleet-test-support:publish :publish`。
- 2.5.1：`com:fleet-observability:0.1.6`、`com:utils:2.5.1`；`fleet-resilience` 仍是 1.0.0，`fleet-identity` 仍是 1.2.0，`fleet-test-support` 仍是 1.1.0，`traffic-canary` 仍是 0.1.1。两个都要发，子制品先发：`./gradlew :fleet-observability:publish :publish`。
- 2.6.0：`com:fleet-identity:1.3.0`、`com:utils:2.6.0`；`fleet-observability` 仍是 0.1.6，`fleet-resilience` 仍是 1.0.0，`fleet-test-support` 仍是 1.1.0，`traffic-canary` 仍是 0.1.1。两个都要发，子制品先发：`./gradlew :fleet-identity:publish :publish`。
- 2.6.1：`com:fleet-identity:1.3.1`、`com:utils:2.6.1`；`fleet-observability` 仍是 0.1.6，`fleet-resilience` 仍是 1.0.0，`fleet-test-support` 仍是 1.1.0，`traffic-canary` 仍是 0.1.1。两个都要发，子制品先发：`./gradlew :fleet-identity:publish :publish`。
- 2.7.0：`com:traffic-canary:0.2.0`、`com:utils:2.7.0`；`fleet-observability` 仍是 0.1.6，`fleet-resilience` 仍是 1.0.0，`fleet-identity` 仍是 1.3.1，`fleet-test-support` 仍是 1.1.0。两个都要发，子制品先发：`./gradlew :traffic-canary:publish :publish`。
- 2.7.1：`com:utils:2.7.1`；`traffic-canary` 仍是 0.2.0，`fleet-observability` 仍是 0.1.6，`fleet-resilience` 仍是 1.0.0，`fleet-identity` 仍是 1.3.1，`fleet-test-support` 仍是 1.1.2。只发 utils：`./gradlew :publish`。
- 2.7.2：`com:utils:2.7.2`；`traffic-canary` 仍是 0.2.0，`fleet-observability` 仍是 0.1.6，`fleet-resilience` 仍是 1.0.0，`fleet-identity` 仍是 1.3.1，`fleet-test-support` 仍是 1.1.2。只发 utils：`./gradlew :publish`。
- `fleet-test-support`（2.4.0 起）也是独立坐标的子制品，但只给各仓库的 `integrationTest` 套件用，utils 的 POM 不依赖它；改了它的代码就提升它自己的版本并单独发布：`./gradlew :fleet-test-support:publish`。
  - 1.0.1：测试域打开 `editUsernameAllowed`，与 Terraform 管理的域一致，user 的账号同步测试才能改用户名；`com:utils` 仍是 2.4.0，用不到共用 Keycloak 的仓库不必跟着升。
  - 1.0.2：`SharedRocketMq` 等 broker 登记到 namesrv 才算就绪，免得第一条消息偶发报 `No route info of this topic`；`com:utils` 仍是 2.4.0，用不到共用 RocketMQ 的仓库不必跟着升。
  - 1.1.0（随 utils 2.5.0）：新 `SharedRedis`（Redis 7.4 前面挡 Toxiproxy，造卡住、断开），`SharedRocketMq.timerProgress()`。
  - 1.1.1：OpenBao 测试镜像升到 2.7.4，与 NAS 一致；`com:utils` 仍是 2.7.0，用不到 OpenBao 容器的仓库不必跟着升。
  - 1.1.2：`SharedRocketMq` 的 broker 端口改从 20000–29999 里挑，不再和 Docker 随机映射的宿主端口出自同一段，免得 broker 偶发起不来、报 `port is already allocated`；`com:utils` 仍是 2.7.0，用不到共用 RocketMQ 的仓库不必跟着升。

## 交付检查

- 最终说明写明旧版本、新版本、升级原因、是否发布 Maven、消费者是否同步、执行过哪些测试。
- docs-only 任务要明确说明未提升制品版本的原因。

## 修改版本前核对

修改版本前 fetch 并核对构建文件、远端 main、在途功能分支、tag 与已发布制品占用，按本文件规则选择未占用且递增的精确版本；同一批未提交改动只升一次。历史记录、已发布 tag 和同版私库制品不重写或覆盖。纯规范文档不提升业务/公共库版本，也不为文档推送重复发布旧制品；若本仓已接入自动检查，不得绕过；未接入时不宣称已有该能力。

远程发布从已验证的确定 commit 构建，读回 POM、JAR、sourcesJar、javadocJar 与 Maven metadata，核对坐标、版本和 SHA-256；消费者精确版本解析另行验证。Git 推送成功、Maven 发布成功与消费者构建通过分开记录；失败时写明已完成与待处理项。个人公共库保持 `com:utils` / `com:rpc-api`，不恢复公司 `com.kellen` 坐标。
