# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 阶段不自动切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

环境与 profile 是两回事（2.6.0 起）。环境名（例如 `github-dev`）决定连哪一套资源：Nacos 命名空间、信任域、Keycloak 域、库名与消息队列名的前缀都由它派生，见 [GitHub 独立开发环境](../../ops/README.md)。profile（`APP_ENV`，缺省 `dev`）只决定加载哪个 `application-<profile>.yml`：`dev` 只用于开发机，部署到别处必须给 `test` 或 `prod`，差别见部署方式表下面一段。连 Nacos 的四项写在各服务三个 profile 的引导配置里当缺省值（维护者 2026-12-25 定），拉下代码、选好 profile 就能连上，四项都能用同名变量覆盖：

| 配置键 | 取值 | 说明 |
|---|---|---|
| `custom.nacos-ip` | `${GITHUB_NACOS_SERVER_ADDR:<host:port>}` | 缺省值是现在这台 Nacos，三个 profile 相同；换服务器时 9 个服务一起改，或用变量覆盖 |
| `custom.namespace` | `${GITHUB_NACOS_NAMESPACE:<环境名>}` | 命名空间 ID，也就是环境名；缺省值按 profile：dev 是 `github-dev`，test 是 `github-test`，prod 是 `github-prod` |
| `custom.nacos-username`、`custom.nacos-password` | `${GITHUB_NACOS_USERNAME:<环境名>-app}`、`${GITHUB_NACOS_PASSWORD:<口令>}` | 该环境的应用账号（不是管理员 `nacos`）；dev 与 test 带口令缺省值，生产环境还没有建、prod 的口令不带缺省值，由部署给 |

不给变量时，profile 名就是连的环境。给了变量就以变量为准，所以同一份制品照旧能部署到任意环境：连哪个 Nacos、哪个环境，看进程拿到的五个变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`；其余中间件的地址都在该环境的 Nacos 里。各服务仓库公开，写进引导配置的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；同一个 profile 的 9 个服务缺省值必须逐项相同，`verify_configuration.py` 会点名漏改的服务。各种部署怎样给变量：

| 部署方式 | 五个变量由谁给 | `APP_ENV` |
|---|---|---|
| 本机 IDEA、`bootRun`、`java -jar` | 不用给，用引导配置里的缺省值；要换时用进程环境变量，或服务仓库根目录下被 Git 忽略的 `config/application-dev.yml`（只在 `dev` profile 读） | 不用给，缺省 `dev` |
| 服务器、容器（systemd、`docker run`、Compose） | 进程环境变量；环境文件由部署流水线或运维放到目标机，不进镜像 | 必须给 `test` 或 `prod` |
| Kubernetes | chart 的 values 与集群里已有的 Secret，经 `env`、`envFrom` 成为进程环境变量 | 必须给 `test` 或 `prod` |

开发机以外的部署漏给 `APP_ENV`，就落到缺省的 `dev`。`dev` 是开发机上的本地灰度形态：Nacos 连接的写法与另外两个相同（缺省值不同），但多导入一份必须存在的 `local-canary.yaml`，并带下面这些设置，`test`、`prod` 都没有：

- 网关的主端口只监听 `127.0.0.1`，从别的机器或容器外连不上；不注册到 Nacos；打开到各服务灰度实例的分流。
- 其余 8 个服务注册成 `<服务名>-canary-<灰度标签>`（标签缺省 `kellen-local`），不用稳定服务名，网关常规路由的 `lb://<服务名>` 找不到它们；只收带灰度授权的调用；`local-canary.yaml` 的 `ready` 不是 true 时不注册。
- user、ai-memory、rag 的 Dubbo 接口带灰度标签，不进稳定候选；`ready` 不是 true 时不导出。
- ai 不写演示种子；ai-agent、mcp 不往 Nacos AI Registry 登记，ai-agent 也不同步 Prompt。

漏给时进程多半照样起得来，看不到启动报错，只表现为从外面连不上网关、服务之间互相找不到。profile 只给出缺省的环境：给了 `GITHUB_NACOS_NAMESPACE`（连同该环境的账号、口令）就以它为准，把开发环境部署到服务器上同样用 `test` 或 `prod` profile，再用这几个变量指回 `github-dev`。`test` 与 `prod` 之间，网关在 `prod` 下缺省挡掉 Swagger 与 OpenAPI 文档入口（没配 `gateway.exposure.api-docs-enabled` 时回 404），`test` 不挡。

地址写主机名、服务名还是 IP，由那一次部署自己定，换一台机器或换一个机房不用改代码、不用重新打包。Nacos 里的地址也只有一处（共享地址表 `reuse-configuration.yaml`），换服务器、换 IP 或端口的步骤见 [运维说明](../../ops/README.md)。

这五个与 `APP_ENV` 以外，部署方还要给两类变量，都不写进 Nacos：工作负载身份的信任根（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`，Kubernetes 上另有下文的开关）；只属于某一个服务的私有值（Keycloak 客户端密钥 `GITHUB_KEYCLOAK_*_CLIENT_SECRET`、模型虚拟 key `GITHUB_*_API_KEY`、存储控制台的主密钥 `AI_STORAGE_KEK_*`），按服务分发。其中只有 `AI_STORAGE_ALLOWED_ORIGINS` 与地址有关：它是存储控制台允许连接的对象存储来源，属于安全边界，有意只认 ai 的进程环境变量，不能让能写 Nacos 的人放宽。

`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 从 2.6.0 起不再读、不留别名，更早的 `NACOS_NAMESPACE` 同样不读。`test`、`prod` profile 名称不代表已经建立或部署对应环境；不得指向公司 dev 临时替代。新建一个环境照 `ops/README.md` 置备；名字不在三个 profile 缺省值里的环境，部署时用变量给，不用改服务仓库。

application.yml 仅保留端口、服务名、默认 APP_ENV=dev 与 GITHUB_NACOS_GROUP。application-*.yml 同时声明连接地址、namespace、config/discovery 绑定和本 profile 的 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回本地 profile。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口见 [GitHub 独立开发环境](../../ops/README.md)。本机 dev 不需要私有引导文件；要覆盖缺省值时可以用各服务仓库根目录的私有 `config/application-dev.yml`（也可用 `.yaml`），写入前先在服务仓库设置 Git 忽略规则，确认路径已忽略且未跟踪，再保存为当前用户持有的 `0600` 普通文件。`~/.config/kellen-github/` 下的私有输入同样不进 Git。前端通过 `http://localhost:7100` 访问后端。

本机直接启动时，五个引导变量（`GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`）没给就用引导配置里的缺省值；私有引导文件里有同名键时以私有文件为准。开发机上已有的私有引导文件与观测入口给的同名变量优先于缺省值：只改引导配置里的缺省值时，要同时改掉或删掉私有的那一份。IDEA、`bootRun` 或本机直接执行 `java -jar` 时，工作目录使用对应服务仓库根。旧 `config/application-dev.properties` 仍可用。同目录两种格式并存时，同名属性以 properties 为准。迁移后将旧文件备份到 Spring 配置搜索路径之外。直接启动时 OS 环境变量可覆盖私有文件。使用个人工作区观测入口且仅保留 YAML 时，Nacos 地址、命名空间、group、账号和密码从 YAML 读取，启动器固定 `dev` profile。服务器托管 Jar 继续读取目标服务器的私有 env。

显式启用 `test` 或 `prod` 时，Spring 不读取 `dev` 引导文件，用该 profile 文件里的缺省值，进程环境或对应 profile 的私有文件可以覆盖。每个 profile 的缺省值只指向自己的环境，不会连到别的环境；`prod` 的口令没有缺省值，没提供时 Nacos 连接属性拿到的是没解析的占位符，登录被拒，服务起不来。只覆盖命名空间、不换账号时取配置被拒绝（应用账号只对自己那个命名空间有权限）。变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public，所以私有文件与环境里不要留空的键。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。命名空间 ID 与环境名相同（开发环境是 github-dev），与显示名一致。Nacos 的地址与开发、测试环境应用账号的口令写在各服务的引导配置里（见上）；管理员账号、生产环境的口令与别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

只读校验：在 utils 运行 python3 ops/scripts/verify_configuration.py。渲染、发布与维护脚本用 `--env <环境名>` 选环境，写操作必须显式给出；私有环境文件要自己写明 `GITHUB_NACOS_NAMESPACE` 并与 `--env` 一致。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 容器部署的开关（2.6.0 起）

服务跑在容器里的环境才设，开发环境不设、行为不变。匿名探针那一项在 Kubernetes 和服务器上的 Compose（`ops/compose/services`）里都要开，两边的健康检查都不带客户端证书；其余几项只有 Kubernetes 要设，Compose 用缺省值。说明见 [认证规范](AUTH_SPEC.md)「服务身份」「内部 HTTP mTLS」。

| 键 | 在哪 | 没配时 | 改后 |
|---|---|---|---|
| `fleet.security.http.anonymous-probes`（没有证书的存活、就绪探针是否放行） | `FLEET_SECURITY/fleet-security-policy.yaml`，模板值 `${GITHUB_FLEET_HTTP_ANONYMOUS_PROBES:false}` | false | 不用重启 |
| `fleet.security.identity.openbao.bootstrap`、`kubernetes.token-file`、`kubernetes.mount`、`kubernetes.role` | 进程环境变量（部署清单） | `approle`；令牌文件无缺省 | 重启 |
| `fleet.security.identity.bundle.file`（信任包放在私有目录之外） | 同上 | 私有目录里的 `bundle.pem` | 重启 |
| `fleet.security.identity.openbao.namespace`（共用 OpenBao 实例时的命名空间） | 同上 | 不带命名空间头 | 重启 |

## 服务间熔断与超时（2.5.0 起）

这一轮新增或改过的键如下。只有 `fleet.resilience.*` 改了不用重启（Nacos 推送后整组重读，校验通过才换上）；其余的在建客户端或连接时读一次，改了要重启对应服务。“没配时”指 Nacos 与本地都没写这个键时代码或库的取值，模板值是 `ops/nacos` 里提交的值。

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
