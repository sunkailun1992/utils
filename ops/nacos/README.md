# 个人 Nacos 配置目录

本目录维护 21 个活跃模板，各环境共用：20 个在 `DEFAULT_GROUP/`，1 个在 `FLEET_SECURITY/`。`FLEET_SECURITY` 是唯一的跨分组特例，只放服务间调用的安全策略，服务账号只读、只由维护者账号发布，受它约束的服务改不了它；其余分组一律拒绝。渲染与发布一次只处理一个分组（`--group`，缺省 `DEFAULT_GROUP`），两个分组各跑一次；渲染结果缺省放 `nacos-rendered/<环境名>/<分组>/`，发布时目录名必须等于分组名。按职责分类，共享配置独立维护；服务自身和框架参数统一放在 `{service}-spring.yaml`。group、namespace 及保留项的 import 顺序不变。Yudao 与美联实际配置不在本目录维护范围。

每个文件开头写明 dataId、分类、用途与导入服务，此后每一行配置（含分组键和列表项）都紧贴一行注释或带行尾注释，由 `tests/test_nacos_comments.py` 检查。`GITHUB_*` 由私有环境渲染，Spring `${custom.*}` 等引用留给应用解析。[目录清单](catalog.json) 记录 dataId 说明、分类和消费者，供 Nacos 配置描述同步与一致性校验。Dubbo 自动生成的 metadata/mapping 不属于人工配置模板，不因数量多而删除。

## 共享变量

| dataId | 用途 | 导入服务 |
|---|---|---|
| [reuse-configuration.yaml](DEFAULT_GROUP/reuse-configuration.yaml) | 跨 dataId 引用的基础设施地址与 RPC 分组 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |

## 共享基础设施

| dataId | 用途 | 导入服务 |
|---|---|---|
| [dubbo.yaml](DEFAULT_GROUP/dubbo.yaml) | Dubbo Triple 协议和个人 namespace/group 隔离 | ai、ai-agent、ai-memory、mcp、message、rag、report、user |
| [mybatis-plus.yaml](DEFAULT_GROUP/mybatis-plus.yaml) | MyBatis-Plus 映射、逻辑删除和 MyBatis-Mate 授权 | ai、ai-agent、ai-memory、mcp、message、rag、report、user |
| [redis.yaml](DEFAULT_GROUP/redis.yaml) | 公共 Redis 缓存和 Spring Data Redis 共用连接 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |
| [seata.yaml](DEFAULT_GROUP/seata.yaml) | Seata 客户端：事务分组、TC 地址与数据源代理方式 | ai、ai-agent、ai-memory、mcp、message、rag、report、user |

## 安全与可观测性

| dataId | 用途 | 导入服务 |
|---|---|---|
| [actuator.yaml](DEFAULT_GROUP/actuator.yaml) | 管理端点访问令牌、暴露范围与健康详情策略 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |
| [logging.yml](DEFAULT_GROUP/logging.yml) | 全局日志等级与安全结构化 HTTP/AI 投影白名单 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |
| [canary.yaml](DEFAULT_GROUP/canary.yaml) | 灰度规则，写明哪些服务有灰度实例、谁走灰度、其余人按多大比例走 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |
| [security-auth.yaml](DEFAULT_GROUP/security-auth.yaml) | 数据权限与租户隔离 | ai-memory、mcp、message、rag、report、user |
| [swagger.yaml](DEFAULT_GROUP/swagger.yaml) | OpenAPI 文档和 Swagger UI 暴露开关 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |
| [traffic-governance.yaml](DEFAULT_GROUP/traffic-governance.yaml) | 流量治理上下文开关、服务发现泳道元数据与服务间熔断限流 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |
| [fleet-security-policy.yaml](FLEET_SECURITY/fleet-security-policy.yaml)（分组 `FLEET_SECURITY`） | 服务间调用、内部 HTTP 与用户上下文的安全模式、信任域与调用方白名单；导入写 `nacos:fleet-security-policy.yaml?group=FLEET_SECURITY&refreshEnabled=true`，必须存在 | ai、ai-agent、ai-memory、gateway、mcp、message、rag、report、user |

## 服务配置

| dataId | 用途 | 导入服务 |
|---|---|---|
| [ai-agent-spring.yaml](DEFAULT_GROUP/ai-agent-spring.yaml) | Agent 模型、注册、Prompt 同步、Keycloak 资源服务器和 Spring AI 模型实现选择 | ai-agent |
| [ai-memory-spring.yaml](DEFAULT_GROUP/ai-memory-spring.yaml) | ai-memory 的主/灰度数据源；均引用个人 schema | ai-memory |
| [ai-spring.yaml](DEFAULT_GROUP/ai-spring.yaml) | AI 主/灰度数据源、演示种子、Agent 发现与调用 Agent 的令牌交换 | ai |
| [gateway-spring.yaml](DEFAULT_GROUP/gateway-spring.yaml) | 网关路由、Redis 限流和浏览器 CORS 白名单 | gateway |
| [mcp-spring.yaml](DEFAULT_GROUP/mcp-spring.yaml) | MCP 主/灰度数据源、Agent 注册与 Keycloak 资源服务器 | mcp |
| [message-spring.yaml](DEFAULT_GROUP/message-spring.yaml) | message 的主/灰度数据源；均引用个人 schema | message |
| [rag-spring.yaml](DEFAULT_GROUP/rag-spring.yaml) | RAG 主/灰度数据源、独立向量集合、嵌入模型和解析/检索引擎 | rag |
| [report-spring.yaml](DEFAULT_GROUP/report-spring.yaml) | report 的主/灰度数据源；均引用个人 schema | report |
| [user-spring.yaml](DEFAULT_GROUP/user-spring.yaml) | 用户服务主/灰度数据源、Keycloak 资源服务器与管理客户端 | user |

## 只在服务进程里解析的项

下面这些只属于某一个服务，渲染时一律保留占位符，由服务进程的环境变量在运行期解析；私有输入文件里即使有同名的值也不写进 Nacos：

- Keycloak 客户端密钥：`${GITHUB_KEYCLOAK_AI_CLIENT_SECRET}`、`${GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET}`、`${GITHUB_KEYCLOAK_RAG_CLIENT_SECRET}`、`${GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET}`。
- 模型虚拟 key：`${GITHUB_GOOGLE_API_KEY}`、`${GITHUB_DEEPSEEK_API_KEY}`、`${GITHUB_QWEN_API_KEY}`（ai-agent），`${GITHUB_RAG_QWEN_API_KEY}`（rag）。

其余的值都能由模板加私有输入文件完整渲染出来，没有只存在于远端的值，换一个环境照样渲染即可。2.6.0 之前模型网关与 RAG 引擎的地址、`rag.vector.hybrid-write-enabled`、`rag.vector.default-knowledge-base` 只维护在远端，现在都写进私有输入文件。

## 灰度的名单与比例改哪里

`canary.yaml` 里会经常改的三项来自私有输入文件，不写就是没有灰度：

| 变量 | 内容 |
|---|---|
| `GITHUB_CANARY_SERVICES` | 已经起了灰度实例的服务名，逗号分隔，如 `message,user` |
| `GITHUB_CANARY_USERS` | 走灰度的登录名，逗号分隔 |
| `GITHUB_CANARY_PERCENT` | 名单以外的登录用户走灰度的百分比，0–100 的整数 |

改完照下面的发布步骤发 `DEFAULT_GROUP`，只有 `canary.yaml` 一份不同，发布后立刻生效、不用重启。先改哪一项、后改哪一项见 [灰度规范](../../docs/ai-coding/CANARY_SPEC.md)「开、关、换标签」。

急着退回时，直接在控制台把名单清空、比例改成 0 也立刻生效；事后要把私有输入文件改成一样，否则下次发布会把旧名单写回去。

## 发布步骤

`DEFAULT_GROUP` 与 `FLEET_SECURITY` 每次都各走一遍：脚本不给 `--group` 只处理 `DEFAULT_GROUP`，会漏掉安全策略那一份。两个分组都用维护者的管理员账号发布，服务账号对 `FLEET_SECURITY` 只有读权限。命令在 `ops/` 目录执行。

1. **只读盘点并留快照**：读取远端 `<环境名>` 命名空间里两个分组的全部 dataId，在 Git 外 0700 目录保存 JSON 快照，另存一份远端原文，按分组放 `<快照目录>/DEFAULT_GROUP/` 与 `<快照目录>/FLEET_SECURITY/`（文件名即 dataId，0600）。第 4 步的 `--previous` 与回滚都用这份原文，发布完不要删；存完先拿它当候选只读比对一次（`python3 scripts/sync_nacos.py --env <环境名> --group <分组> --directory <快照目录>/<分组>`），两个分组都一致，才算能用来回滚，也顺带确认 SDK 类路径与管理员账号可用；要停服务的发布，停之前就做完这一步。日志只打印 dataId 与数量。
2. **渲染**：

   ```bash
   python3 scripts/render_nacos.py --env <环境名> --group DEFAULT_GROUP
   python3 scripts/render_nacos.py --env <环境名> --group FLEET_SECURITY
   ```

   缺省写到 `~/.config/kellen-github/nacos-rendered/<环境名>/<分组>/`，下文的 `<渲染目录>` 指其中的 `nacos-rendered/<环境名>`；用 `--output` 换地方时要在 Git 外，最后一级目录名等于分组名。输出目录含非当前模板的文件会直接报错、一份都不写，避免已退役 dataId 随发布被重新写回；有模板退役之后第一次渲染会碰上它，先删掉目录里旧的那一份，或者换一个空目录。模板里没有缺省的私有键（例如 `GITHUB_REDIS_DATABASE`）漏给时渲染失败，报错点名是哪个键。

   值只来自模板与私有输入文件；远端有而渲染结果没有的值，先补进私有输入文件或模板，不留在远端。
3. **证明等价**：两个分组都逐 dataId 比较候选与远端的解析结果，键、类型、列表顺序一致；差异只能是计划内的删除与有意变更。`sync_nacos.py` 不带 `--publish` 时只读比对，但遇到第一份不同就停；要看全哪几份不同，用 `diff -rq <快照目录>/<分组> <渲染目录>/<分组>`，它只列文件名。
4. **CAS 发布并读回**：

   ```bash
   python3 scripts/sync_nacos.py --env <环境名> --group DEFAULT_GROUP --publish --previous <快照目录>/DEFAULT_GROUP
   python3 scripts/sync_nacos.py --env <环境名> --group FLEET_SECURITY --publish --previous <快照目录>/FLEET_SECURITY
   ```

   更新远端已有的 dataId 必须带 `--previous`；远端在盘点后被改过会拒绝发布。发布按文件名逐份进行，不是事务：中途失败就停在那一份，已经发出去的不会退回。停在中间时不要启动服务，先发出去的可能引用了共享地址表里还没发布的键；看私有日志 `last-nacos-sync.log`（在私有输入文件旁边，后一次运行盖掉前一次）找到原因，再用原命令重跑，已经一致的只读回，其余接着发。两个分组都读回一致，才启动服务。这次改动涉及互相引用的几份时，先停服务再发布。
5. **验证运行态**：重启受影响服务，健康为 UP，启动日志无缺少配置的报错。
6. **同步描述并退役旧项**：`python3 scripts/maintain_nacos_catalog.py --env <环境名> --directory <候选目录> --backup-directory <Git 外目录> --apply` 先核对远端内容等于候选，再把配置描述同步为 catalog 的说明。它的 `--directory` 要恰好包含 catalog 的全部 21 份：先把两个分组的渲染结果平铺拷到同一个新目录（目录 0700，文件 0600）。退役项加 `--retire --previous <快照目录>/DEFAULT_GROUP`，只要求仍在远端的旧项有快照，删除前逐项核对未漂移，删除后读回不存在。退役要等全部服务都升级、重启并核对过：旧版本可能必需导入它，先删就起不来。

## 回滚

`--previous` 只是 CAS 比对用的旧值，不会把远端退回去。回滚是反过来再发布一次：发布前的快照当候选，这次的渲染目录当 `--previous`，两个分组各一条。这次新建的 dataId 不在快照里，反向发布不会动它。

```bash
python3 scripts/sync_nacos.py --env <环境名> --group DEFAULT_GROUP --directory <快照目录>/DEFAULT_GROUP --publish --previous <渲染目录>/DEFAULT_GROUP
python3 scripts/sync_nacos.py --env <环境名> --group FLEET_SECURITY --directory <快照目录>/FLEET_SECURITY --publish --previous <渲染目录>/FLEET_SECURITY
```

- 回滚前不要重新渲染：这次的渲染目录被盖掉以后，`--previous` 对不上远端，发布会被拒绝。
- 代码（各服务与 kellen-workspace）、私有引导文件、这次发布的几份 dataId 同进同退，不能只退一边。例如 2.6.0 起 Keycloak 签发地址渲染在共享地址表里，新版 kellen-workspace 不再把它交给服务进程；只退 Nacos 的话，旧内容里的占位符没有人给值，网关起不来，其余服务拒绝令牌。
- 顺序：先停服务；用这一版的脚本与私有输入文件反向发布，两个分组都读回一致；再退代码、恢复私有文件；最后启动。

## 退役项

退役 dataId 及原因见 [retired-dataids.json](retired-dataids.json)。`elasticsearch.yaml`、`rabbitmq.yaml`、`a2a.yaml`、`qdrant.yaml`、`ai-model-secrets.yaml`、`storage.yaml`、`xxl-job.yaml` 没有服务导入或代码读取，已从模板和远端删除；Git 外私有快照保留，恢复须重新发布并恢复对应服务的导入。`local-canary.yaml` 从 2.7.0 起由 `canary.yaml` 接替；2.6.1 及更早的服务必需导入它，全部服务升级以后才能从远端删除。

同批删除的无用键（无代码绑定、无 `${}` 引用，或框架已不再提供）：

| dataId | 键 | 原因 |
|---|---|---|
| mybatis-plus.yaml | `mybatis-plus.typeEnumsPackage`、`mybatis-plus.global-config.field-strategy` | MyBatis-Plus 3.5.18.1 已无这两个属性 |
| rag-spring.yaml | `rag.engine.retrieval-enabled`、`rag.engine.graph-enabled` | `RagEngineProperties` 无对应字段，仅远端残留 |
| redis.yaml | `redis.hostName`、`redis.port`、`redis.database`、`redis.password` | 只被同文件 `spring.data.redis.*` 转引，连接改为只声明一次 |
| swagger.yaml | `swagger.enable` | 无读取方，文档开关以 `springdoc.*` 为准 |
| user、ai-memory、message、ai、mcp、rag、report 的 `-spring.yaml` | `postgresql.*`、`postgresql-gray.*` | utils 1.6.9 起数据源改由 `spring.datasource.dynamic.datasource.master/gray` 读取，旧键无读取方、无 `${}` 引用（第3阶段删除） |

## 维护与验收

- 统一规则见 [Nacos 注释与归类规范](../../docs/ai-coding/NACOS_COMMENT_SPEC.md)。
- 渲染必须保留说明，不能用普通 YAML dump 丢弃注释。
- 注释不赋予修改真实值的权限；凭据只在私有文件及目标 Nacos 中处理，不写入本文。
- 指标使用受令牌保护的 Prometheus 端点，链路由服务 JVM 专用 OpenTelemetry agent 上报；`admin.yaml`、`zipkin.yaml` 早已退役。调度使用 NAS 上独立的 Conductor OSS，不存在对应的 Java 配置 dataId。
