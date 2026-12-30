# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 分支不切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

## 只有一份环境配置（2.7.0 起）

每个服务的引导配置只有两个文件，原来的 dev、test、prod 三份并成一份（维护者 2026-12-26 定）：

| 文件 | 内容 |
|---|---|
| `application.yml` | 端口、服务名、缺省分组、`spring.profiles.active: ${APP_ENV:prod}` |
| `application-prod.yml` 第一段 | 所有实例共用：连 Nacos 的四项、config 与 discovery 的绑定、`spring.config.import` 清单 |
| `application-prod.yml` 第二段 | 带 `spring.config.activate.on-profile: canary`，只在灰度实例上生效。gateway 没有这一段 |

启动时只有两种形态，由 `APP_ENV` 决定：

| `APP_ENV` | 实例 |
|---|---|
| 不给，或 `prod` | 正常实例。本机、服务器、容器、Kubernetes 都一样 |
| `prod,canary` | 灰度实例，给一部分人先用新版本时另起一份。gateway 没有这种 |

灰度怎么选人、怎么开关、写代码要守什么，见 [灰度规范](CANARY_SPEC.md)。不要再加别的 profile 文件：换服务器、换中间件改的是下面这些变量，不是文件。`verify_configuration.py` 见到 `application-prod.yml` 以外的 profile 文件就报错。

本机的网关有三处与服务器不同，都由 kellen-workspace 的启动器用环境变量给，不写进仓库的 yaml：只监听 `127.0.0.1`；不登记到 Nacos；开放 Swagger 与 OpenAPI 文档入口（`gateway.exposure.api-docs-enabled`，没配时回 404）。不经那几个启动器起的网关没有这三处差别，会监听全部网卡。

## 连哪个环境

环境名决定连哪一套资源：Nacos 命名空间、信任域、Keycloak 域、库名与消息队列名的前缀都由它派生，见 [个人环境的配置与运维](../../ops/README.md)。现在只有一套，名字是最早建的时候起的 `github-dev`。它就是正式在用的那一套，没有跟着改成 prod：命名空间编号建好后不能改，其余名字要改就得停机搬数据。

连 Nacos 的四项写在 `application-prod.yml` 里当缺省值（维护者 2026-12-25 定），拉下代码就能连上，都能用同名变量覆盖：

| 配置键 | 取值 | 说明 |
|---|---|---|
| `custom.nacos-ip` | `${GITHUB_NACOS_SERVER_ADDR:<host:port>}` | 缺省值是现在这台 Nacos；换服务器时 9 个服务一起改，或用变量覆盖 |
| `custom.namespace` | `${GITHUB_NACOS_NAMESPACE:<环境名>}` | 命名空间 ID，也就是环境名 |
| `custom.nacos-username`、`custom.nacos-password` | `${GITHUB_NACOS_USERNAME:<环境名>-app}`、`${GITHUB_NACOS_PASSWORD:<口令>}` | 该环境的应用账号，不是管理员 `nacos` |

给了变量就以变量为准，所以同一份制品能部署到任意环境：连哪个 Nacos、哪个环境，看进程拿到的五个变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`；其余中间件的地址都在该环境的 Nacos 里。各服务仓库公开，写进引导配置的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；9 个服务的缺省值必须逐项相同，`verify_configuration.py` 会点名漏改的服务。各种部署怎样给变量：

| 部署方式 | 五个变量由谁给 |
|---|---|
| 本机 IDEA、`bootRun`、`java -jar` | 不用给，用引导配置里的缺省值；要换时用进程环境变量 |
| 服务器、容器（systemd、`docker run`、Compose） | 进程环境变量；环境文件由部署流水线或运维放到目标机，不进镜像 |
| Kubernetes | chart 的 values 与集群里已有的 Secret，经 `env`、`envFrom` 成为进程环境变量 |

- 只覆盖命名空间、不换账号时，取配置会被拒绝：应用账号只对自己那个命名空间有权限。
- 变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public。环境里不要留空的变量。
- 要再建一个环境（例如换服务器时从零初始化）照 `ops/README.md` 置备，部署时用变量给名字，不用改服务仓库。不得指向公司 dev 临时替代。
- `GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 从 2.6.0 起不再读、不留别名，更早的 `NACOS_NAMESPACE` 同样不读。

地址写主机名、服务名还是 IP，由那一次部署自己定，换一台机器或换一个机房不用改代码、不用重新打包。Nacos 里的地址也只有一处（共享地址表 `reuse-configuration.yaml`），换服务器、换 IP 或端口的步骤见 [运维说明](../../ops/README.md)；用 `ops/compose/middleware` 搭的环境，要你动手的几处都在[装好以后要调整什么](../../ops/compose/middleware/README.adjust.md)。

这五个与 `APP_ENV` 以外，部署方还要给两类变量，都不写进 Nacos：工作负载身份的信任根（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`，Kubernetes 上另有下文的开关）；只属于某一个服务的私有值（Keycloak 客户端密钥 `GITHUB_KEYCLOAK_*_CLIENT_SECRET`、模型虚拟 key `GITHUB_*_API_KEY`、存储控制台的主密钥 `AI_STORAGE_KEK_*`、读模型目录的 `AI_MODELCONTROLPLANE_*`），按服务分发。其中与地址有关的有两处，都只进 ai：模型网关的地址 `AI_MODELCONTROLPLANE_APIBASEURL`、`AI_MODELCONTROLPLANE_CONSOLEBASEURL`；存储控制台允许连接的对象存储来源 `AI_STORAGE_ALLOWED_ORIGINS`，它属于安全边界，有意只认进程环境变量，不能让能写 Nacos 的人放宽。用 `provision_env.py service-env` 裁变量的环境里，前两个由环境参数文件的 `GITHUB_AI_MODEL_CATALOG_URL`、`GITHUB_AI_MODEL_CONSOLE_URL` 来，后一个由 `GITHUB_RUSTFS_URL` 与 `GITHUB_AI_STORAGE_ALLOWED_ORIGINS` 拼成。

## 引导配置里放什么

application.yml 仅保留端口、服务名、`APP_ENV` 的缺省值与 GITHUB_NACOS_GROUP。application-prod.yml 声明连接地址、namespace、config/discovery 绑定和 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回引导配置。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口见 [个人环境的配置与运维](../../ops/README.md)。`~/.config/kellen-github/` 下的私有输入不进 Git。前端通过 `http://localhost:7100` 访问后端。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。Nacos 的地址与应用账号的口令写在各服务的引导配置里（见上）；管理员账号与别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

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
