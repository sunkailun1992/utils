# fleet-test-support

个人 Java fleet 的容器集成测试支撑制品：`com:fleet-test-support:1.1.0`。只放进测试类路径（各仓库的 `integrationTest` 套件），不进服务的运行时依赖。

用到中间件的测试一律是 `src/integrationTest` 里以 `IT` 结尾的容器测试：由本制品在测试 JVM 里起临时容器，只在 CI 上实际跑；本机没有 Docker 时整类跳过（`@Testcontainers(disabledWithoutDocker = true)`），CI 的汇总检查不许跳过，也不许拿旧报告顶替（套件设了 `outputs.upToDateWhen { false }`，每次都实际跑，不从构建缓存回放）。不再有连 NAS 的环境变量开关，也不需要测试凭据。

## 接入

```groovy
testing {
    suites {
        integrationTest(JvmTestSuite) {
            dependencies {
                implementation "com:fleet-test-support:1.1.0"
            }
        }
    }
}
```

utils 自己的模块写 `implementation project(':fleet-test-support')`。

## 共用容器

每种中间件在一个测试 JVM 里只起一份：第一次调用 `shared()` 时启动并初始化，之后各测试类共用。启动失败会记住原因，后面的调用直接报同一个原因，不再重试（免得每个用例都等一轮超时）。凭据每次启动现生成，连接记录的 `toString()` 不带口令与密钥。

Spring 上下文测试用 `@DynamicPropertySource` 接连接信息，不要给共用容器加 `@Container`：那样会在测试类结束时把共用容器停掉。

| 类 | 起什么 | 对外给什么 |
| --- | --- | --- |
| `SharedPostgres` | PostgreSQL 18，库名与用户固定，口令随机 | `shared()`：JDBC 地址、用户名、口令；`createDatabase(name)`：另建一个库，返回它的 JDBC 地址 |
| `PostgresqlSchemaFixture` | 基类，连 `SharedPostgres` | 每个测试独占一个随机 schema，结束时只删自己的 |
| `SharedRocketMq` | 一个 namesrv 加一个 broker；ACL 2.0、自动建主题、属性过滤（SQL92 订阅要用）都开 | `shared()`：namesrv 地址、访问密钥对；`timerProgress()`：broker 定时消息的最近进度（延时消息等不到时诊断用） |
| `SharedNacos` | 单机模式，客户端鉴权开，令牌密钥与服务端身份键值随机 | `shared()`：服务地址、gRPC 端口偏移、管理员账号与口令 |
| `SharedSeata` | Seata TC，镜像自带的 file 模式，不连 Nacos，也不要数据库 | `shared()`：填进 `service.default.grouplist` 的地址 |
| `SharedRustFs` | RustFS（S3 兼容），网页控制台关 | `shared()`：S3 地址、访问密钥对、区域 |
| `SharedRedis` | Redis 7.4，口令随机；同一 Docker 网络里前面挡一个 Toxiproxy | `shared()`：主机、直连端口、经代理的端口、口令与代理；在 `proxy()` 上造卡住（`timeout` toxic，回复全丢、连接不断）或断开（`disable()`），每个用例结束调 `heal()` 去掉全部故障 |
| `SharedKeycloak` | Keycloak（`start-dev`），导入 realm 模板 `github-dev` | `shared()`：签发方，网关、ai、user 管理三个机密客户端的密钥，测试用户；`startTls(证书, 私钥)`：另起一个走 HTTPS 的，用完 `close()` |

Keycloak 的 realm 模板在类路径 `/fleet-test-support/keycloak/github-dev-realm.json`，与 `ops/github-dev/keycloak/terraform` 一致（`RealmTemplateTest` 逐项核对 user 管理客户端）。三个客户端密钥与测试口令写成 `${REALM_…}` 占位符，导入时由环境变量填入本次现生成的值；不建 master 域的引导管理员。

## 镜像目录

`TestImages` 列出用到的全部镜像，每个都写版本加多架构清单摘要（linux/amd64 与 linux/arm64）：`imageName()` 给 Testcontainers 用，`reference()` 是 `仓库:版本@摘要` 的文本。版本与 NAS 上运行的一致（Toxiproxy 只在测试里用，NAS 上没有）；NAS 升级某个中间件时，在同一次改动里改这里的版本与摘要，并重新核对多架构。

## 镜像地址改写

环境变量 `FLEET_TEST_REGISTRY_PREFIX` 不为空时，所有容器镜像（含 Testcontainers 的 Ryuk）改从这个镜像仓库拉：`<前缀>/<去掉原仓库主机的仓库名>`，标签与摘要原样保留；变量为空时不改写。用于与公网隔离的本地化部署：内网镜像仓库预先按 `TestImages` 的摘要同步。改写器 `FleetImageNameSubstitutor` 由制品里的 `testcontainers.properties` 注册，代码不用改。

## 不开 reuse

不开 Testcontainers 的 reuse：每个测试 JVM 起自己的容器，结束时由 Ryuk 回收，不在 CI 或本机留下常驻容器与数据，也不跨运行共用状态。

## 凭据与日志

`TestSecrets` 每次运行现生成口令（`password()`）、令牌（`token(bytes)`）、base64 密钥（`base64Key(bytes)`）与资源名（`name(prefix)`）。发出的机密都登记在本 JVM 里，`assertAbsent(text)` 核对日志、报错或响应里没有带出它们；资源名不算机密，不登记。仓库与 CI 都不需要测试密钥。
