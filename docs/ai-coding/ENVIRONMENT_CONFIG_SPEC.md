# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 阶段不自动切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

| profile | 默认 namespace | Nacos 地址变量 |
|---|---|---|
| dev | github-dev | GITHUB_NACOS_DEV_SERVER_ADDR → GITHUB_NACOS_SERVER_ADDR（不带默认地址，两者都缺时启动失败） |
| test | github-dev | 同 dev |
| prod | github-dev | 同 dev |

按用户当前决定，三个 profile 均连接个人 `github-dev`，统一接受 `GITHUB_NACOS_DEV_NAMESPACE` 显式覆盖，不再接受旧 `NACOS_NAMESPACE` 回退。`test`、`prod` profile 名称不代表已经建立或部署对应环境；不得指向公司 dev 临时替代。未来建立独立环境时，需同时调整 profile、契约测试与本规范。

application.yml 仅保留端口、服务名、默认 APP_ENV=dev 与 GITHUB_NACOS_GROUP。application-*.yml 同时声明连接地址、namespace、config/discovery 绑定和本 profile 的 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回本地 profile。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口见 [GitHub 独立开发环境](../../ops/github-dev/README.md)。本机 dev 引导首选各服务仓库根目录的私有 `config/application-dev.yml`（也可用 `.yaml`）。写入前先在服务仓库设置 Git 忽略规则，确认路径已忽略且未跟踪，再保存为当前用户持有的 `0600` 普通文件。`~/.config/kellen-github/` 下的私有输入同样不进 Git。前端通过 `http://localhost:7100` 访问后端。

本机直接启动时，Spring Boot 从私有引导文件读取 `GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`。IDEA、`bootRun` 或本机直接执行 `java -jar` 时，工作目录使用对应服务仓库根。旧 `config/application-dev.properties` 仍可用。同目录两种格式并存时，同名属性以 properties 为准。迁移后将旧文件备份到 Spring 配置搜索路径之外。直接启动时 OS 环境变量可覆盖私有文件。使用个人工作区观测入口且仅保留 YAML 时，Nacos 地址、group、账号和密码从 YAML 读取，启动器继续固定 `dev` 和 `github-dev`。服务器托管 Jar 继续读取目标服务器的私有 env。

显式启用 `test` 或 `prod` 时，Spring 不读取 `dev` 引导文件，连接仍沿用各 profile 中的个人 Nacos 变量（namespace 缺省 `github-dev`）。地址不带默认值：两个地址变量都没提供时启动失败，不会连到 localhost 或任何写在仓库里的地址。变量设成空串不算没提供：不报错、也不再读下一个变量，Nacos 客户端回落到 127.0.0.1:8848，所以私有文件与环境里不要留空的地址键。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。命名空间 ID 为 github-dev，与显示名一致。真实地址及账号密码只填入上述本机私有文件。

只读校验：在 utils 运行 python3 ops/github-dev/scripts/verify_configuration.py。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 服务间熔断与超时（2.5.0 起）

这一轮新增或改过的键如下。只有 `fleet.resilience.*` 改了不用重启（Nacos 推送后整组重读，校验通过才换上）；其余的在建客户端或连接时读一次，改了要重启对应服务。“没配时”指 Nacos 与本地都没写这个键时代码或库的取值，模板值是 `ops/github-dev/nacos` 里提交的值。

| 键 | 在哪 | 没配时 | 模板值 | 改后 |
|---|---|---|---|---|
| `fleet.resilience.mode` | `DEFAULT_GROUP/traffic-governance.yaml` | off | enforce（2026-12-23 起；上线时先 observe） | 不用重启 |
| `fleet.resilience.breaker.window-type`、`window-size`、`minimum-calls`、`failure-rate`、`open-duration` | 同上 | count、10、5、50、10s | 同左 | 不用重启 |
| `fleet.resilience.max-concurrent-calls`（调用方，每个目标、每个泳道；Dubbo 与内部 HTTP 的 `restClient`） | 同上 | 50 | 50 | 不用重启 |
| `fleet.resilience.max-concurrent-requests`（Dubbo 提供方，每个进程） | 同上 | 32 | 32 | 不用重启 |
| `fleet.resilience.targets."[目标]".*`（个别目标另设，写法同全局） | 同上 | 无 | `{}` | 不用重启 |
| `fleet.http.internal.connect-timeout` | 各服务（模板未写） | 2s | — | 重启 |
| `fleet.http.internal.read-timeout`（`restClient` 没给时限时的总时限） | 各服务（模板未写） | 5s | — | 重启 |
| `fleet.http.internal.response-header-timeout`（`webClient` 等响应头） | 各服务（模板未写） | 8s | — | 重启 |
| `fleet.http.internal.body-gap-timeout`（`webClient` 正文两段数据之间） | 各服务（模板未写） | 45s | — | 重启 |
| `fleet.http.internal.max-connections`（`webClient` 对目标每个实例的连接数，也就是它的并发上限） | 各服务（模板未写） | 50 | — | 重启 |
| `fleet.http.internal.acquire-timeout`（`webClient` 等空闲连接） | 各服务（模板未写） | 1s | — | 重启 |
| `fleet.security.oauth2.jwk-set.connect-timeout`、`read-timeout`（取 Keycloak 元数据与公钥；读是整次请求的时限） | 各服务（模板未写） | 2s、5s | — | 重启 |
| `fleet.security.identity.openbao.transit.connect-timeout`、`read-timeout`（OpenBao 签名会话，user 用） | user（模板未写） | 1s、2s | — | 重启 |
| `spring.data.redis.timeout` | `DEFAULT_GROUP/redis.yaml` | Lettuce 60 秒，Redisson 3 秒 | 1s | 重启 |
| `spring.data.redis.connect-timeout` | 同上 | 10 秒 | 2s | 重启 |
| `spring.cloud.gateway.server.webflux.httpclient.connect-timeout`（毫秒） | `DEFAULT_GROUP/gateway-spring.yaml` | Netty 30 秒 | 2000 | 先停网关，发布后再启动 |
| `spring.cloud.gateway.server.webflux.httpclient.response-timeout` | 同上 | 不限 | 9s | 同上 |
| `spring.cloud.gateway.server.webflux.filter.request-rate-limiter.throw-on-limit` | 同上 | false | true | 同上 |
| 路由 `metadata.response-timeout`（毫秒）、`metadata.long-running`（四条长接口） | 同上 | 用全局 9 秒 | 60000–590000、true | 同上 |
| `rag.engine.graph-timeout-millis` | `DEFAULT_GROUP/rag-spring.yaml` | rag 代码缺省 | 7000（原 10000） | 重启 rag |

- Redisson 只重发 1 次、间隔 100–200 毫秒写在 utils 代码里，不是配置项。
- 网关模板的限流键改成 `'#{@userKeyResolver}'`，网关 1.5.0 才有这个 bean：模板与网关版本一起换，先停网关再发布。
- 开关只管熔断与并发上限，表里的超时与连接池上限不随它变。各键的用途与单位写在模板注释里，发布照本文件上面的规则读回、CAS、逐项核对。
