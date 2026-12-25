# Nacos 配置中心规范（GitHub 个人项目）

> 配置注释必须遵循 [Nacos 注释与归类规范](NACOS_COMMENT_SPEC.md)，覆盖可提交模板、私有渲染产物、引导配置和发布工具。

## 当前环境与配置来源

个人服务为 `gateway`、`user`、`message`、`report`、`ai`、`ai-agent`、`ai-memory`、`rag`、`mcp`；`utils` 提供公共配置绑定与唯一模板目录，本身不作为 Nacos 服务启动。

`dev`、`test`、`prod` 三个 profile 各连各的环境（`github-dev`、`github-test`、`github-prod`，命名空间就是环境名）：Nacos 的地址、命名空间、账号、口令写在对应的 `application-<profile>.yml` 里当缺省值，分组缺省 `DEFAULT_GROUP`；同名变量（`GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`）可以覆盖，服务器或容器用进程环境、Kubernetes 用 values 与 Secret，见 [环境配置入口规范](ENVIRONMENT_CONFIG_SPEC.md)。Git 分支不切换环境，也不回落美联 dev。具体地址、控制台和 SDK 端口的区别见 [个人环境说明](../../ops/README.md)。Yudao 与美联实际配置不在个人目录维护范围。

当前 21 个活跃 dataId 的职责和消费者清单见 [配置分类索引](../../ops/nacos/README.md)。它来自九个服务的实际 `application-dev.yml` import，不能继续沿用早期五服务清单或公司 `aliyun.yaml` 配置清单。远端生效值仍以目标 Nacos 的当前读回为准，仓库只保存默认值和占位符。

## 1. 引导与导入机制

- 使用 Spring Cloud Alibaba `spring.config.import`，不混用 `bootstrap.yml` 与 `shared-configs/extension-configs`。
- `application.yml` 维护服务名、端口、profile 入口和默认 group；`application-dev.yml`、`application-test.yml`、`application-prod.yml` 维护 Nacos 接入与 import。地址必须与对应 import 位于同一 profile 文件，不能依赖尚未加载的远端配置提供连接信息。
- 当前 import 同时存在 `optional:nacos:` 与必需的 `nacos:` 项。是否 optional、`refreshEnabled`、group 和顺序均属于运行契约，注释整理不得改变。
- 默认 group 由 `custom.nacos-group` 与 `spring.cloud.nacos.config.group` 控制，跨 group 特例才在 import URL 显式声明。
- 共享值通过 Spring `${custom.*}` 引用；`GITHUB_*` 是私有渲染/本地引导输入。不要把两类占位符相互替换，不将真实凭据复制进模板。
- **地址与端口只写在 `reuse-configuration.yaml` 一份里**（中间件、Keycloak、OpenBao、RAG 引擎、模型接口、网关对外地址、管理台来源都算），值整个取自 `${GITHUB_*}`；缺省值只许为空、组件的标准端口或公开的 https 入口，不许是 `localhost`、IP 或内网名。其它 dataId 与服务仓库里的配置只引用 `${custom.*}`。换服务器、换 IP 或端口因此只改这一份，步骤见 [运维说明](../../ops/README.md)「换服务器、换 IP 或端口」。`verify_configuration.py` 会拦住写在别处的地址；`lb://<服务名>` 与服务自己监听的端口不算。

## 2. 职责分类

| 分类 | dataId / 入口 | 维护边界 |
|---|---|---|
| 本地引导 | `application*.yml`，私有 `config/application-dev.yml` | 连接 Nacos 前需要的服务与环境入口。私有文件已忽略且未跟踪，兼容旧 `.properties` |
| 共享变量 | `reuse-configuration.yaml` | 共享地址表：全部中间件、认证、模型与对外入口的地址和端口，另有 Dubbo 分组；别处用 `${custom.*}` 引用 |
| 共享基础设施 | `redis.yaml`、`dubbo.yaml`、`mybatis-plus.yaml`、`seata.yaml` | 中间件连接、隔离边界及模块开关 |
| 安全与可观测性 | `security-auth.yaml`、`actuator.yaml`、`logging.yml`、`traffic-governance.yaml`、`local-canary.yaml`、`swagger.yaml` | 数据权限/租户、管理端点、日志、流量治理和本地灰度授权 |
| 服务配置 | `{service}-spring.yaml` | 同一服务的数据源地址与账号（`spring.datasource.dynamic.datasource.master/gray` 的 `url`、`username`、`password`、`driver-class-name`；连接池与 Seata 参数在服务 `application.yml`）、模型选择、路由及服务专属参数；Google 凭据、模型与可选原生代理入口由 `ai-agent-spring.yaml` 显式维护 |

分类是维护索引，不是新的目录或 group。当前保留 21 个活跃 dataId：20 个在 `DEFAULT_GROUP`，`fleet-security-policy.yaml` 在 `FLEET_SECURITY`。`FLEET_SECURITY` 是唯一的跨分组特例（服务间调用的安全策略，服务账号只读，受它约束的服务改不了它），其余配置一律 `DEFAULT_GROUP`，渲染、发布和校验脚本拒绝第三个分组；经单独授权并验证后，5 个服务专属文件合并到相邻的 `{service}-spring.yaml`，3 个空服务文件移除。没有导入或读取方的 dataId 与键按用户要求删除，清单与原因见分类索引的「退役项」和 `retired-dataids.json`。不得在纯注释任务中擅自再次调整结构。

## 3. 配置归属与隔离

- 相同配置职责和完整键的归属必须明确，不能靠未说明的重复键覆盖完成迁移；绑定类、消费者、引用关系与必要覆盖顺序一并记录。
- `reuse-configuration.yaml` 只承载共享变量；Nacos 登录配置来自本地引导，数据库与模型凭据通过私有环境渲染到对应 dataId，不能为省事集中到公开文档。
- 本机私有 `config/application-dev.yml` 首选用于 Nacos 引导。Spring 同目录读到旧 `.properties` 时，对同名属性优先使用 properties。备份旧文件时移出配置搜索路径。服务器托管 Jar 继续使用服务器私有 env。
- `storage.yaml` 已退役删除；存储连接和策略在 AI 控制台数据库管理，根密钥仅由服务 OS 环境提供。个人服务不导入公司的 OSS/SMS/钉钉/医疗业务配置。`security-jwt.yaml`（共享签名密钥）第5阶段起退役：各服务改为 Keycloak 资源服务器，签发方与受众在 `{service}-spring.yaml` 的 `spring.security.oauth2.resourceserver.*`；`security-auth.yaml` 维护数据权限与租户规则。
- 命名空间隔离之外，继续保持现有数据库、Redis 库号、Dubbo group、RAG 的 Qdrant collection 和对象存储前缀边界。注释不得暗改这些实际值。其中 Redis 库号从环境名派生不出来，由私有输入 `GITHUB_REDIS_DATABASE` 给，每个环境必填：模板里没有缺省，漏给时渲染失败；几个环境共用一个 Redis 实例时各用不同的号。
- RocketMQ 不建共享的 `rocketmq.yaml`：每个服务的账号不同，`rocketmq.name-server`、`rocketmq.producer.*` 或 `rocketmq.consumer.*` 与 `fleet.mq.topic.*`、`fleet.mq.group.*` 放各自的 `{service}-spring.yaml`，口令由私有 `GITHUB_ROCKETMQ_*` 渲染。键的写法见 [消息队列规范](MQ_SPEC.md)。
- `ai-memory.yaml`、`message.yaml`、`report.yaml` 的空映射已从当前模板与 imports 移除；`ai.yaml`、`ai-agent.yaml`、`mcp.yaml`、`rag.yaml`、`user.yaml` 的参数统一由对应 `{service}-spring.yaml` 提供。旧远端项须在消费者切换验证后清理，不能先删导致旧服务刷新缺配置。
- `catalog.json` 维护 dataId 描述、分类和消费者，`retired-dataids.json` 维护明确的旧项与替代清单；二者位于唯一模板目录的上层。Dubbo 自动 metadata/mapping 不属于人工配置，不在清理清单内。
- `ai-agent 0.3.0`、RAG Java `1.2.6`、`ai-memory 1.1.3` 起主干源码不再导入 `ai-model-secrets.yaml`，该项已退役删除，不得重新进入活跃模板或 catalog。Agent 的 Google api-key/model 沿用原私有占位符，可选 `ai.agent.google.base-url` 仅供原生 Developer 路由，代理基址与 scoped vkey 必须配套。
- main 提交或模板移出活跃目录不等于部署、Nacos 发布或密钥迁移。旧制品回滚先从 Git 外私有快照恢复已退役的 dataId，再恢复其旧 import；不能用当前模板渲染结果覆盖远端值。
- 只属于某一个服务的私有值（`${GITHUB_KEYCLOAK_*_CLIENT_SECRET}`、四个模型虚拟 key `${GITHUB_*_API_KEY}`）渲染时保留占位符，由服务进程的环境变量在运行期解析。除此以外，Nacos 里的值都能由模板加环境的私有输入文件完整渲染出来，不许有只存在于远端的值，详见分类索引。

## 4. import 顺序与消费者

各服务当前 import 清单及顺序以其三个 profile 文件为准。分类索引只说明谁导入，不要求按表格顺序重排。重复键覆盖、optional 与动态刷新语义均须单独评估，不能只用 YAML 可解析证明重排安全。

在同级 `utils` 中运行 `python3 ops/scripts/verify_configuration.py`，检查九个服务的 27 个 profile、21 个活跃 dataId、环境隔离和网关路径契约；活跃模板、catalog 和实际消费者必须严格相等，已退役的历史共享模型及存储项不能重新激活。新增或删除 import 时同步更新分类索引和受影响消费者。

## 5. 修改与发布

1. 先读 [注释与归类规范](NACOS_COMMENT_SPEC.md)，确认目标环境与排除清单。注释任务保持有效键、类型、值、占位符、列表/import 顺序不变。
2. 读取 Nacos 当前完整内容及 metadata，私有快照保存在 Git 外；远端不可达时只整理本地模板，不以旧渲染结果覆盖线上。
3. 比较整理前后的解析结果和有序列表，验证渲染保留注释与 Spring 引用。凭据特殊字符不能改变 YAML 结构。
4. 通过既有官方 SDK/CAS 发布流程更新所选环境的两个分组：`DEFAULT_GROUP` 与 `FLEET_SECURITY` 各渲染、各发布一次，命令、停在中间时的处置与回滚见 [配置分类索引](../../ops/nacos/README.md)；并发漂移时停止。发布后逐项读回内容及 metadata，核对服务健康，分别报告 Git、本地检查、实际配置发布和运行态结论。
5. 真正需要拆分或合并配置时另行验证完整迁移链：读回当前真实值并备份、逐键/类型/有序列表和有效覆盖结果比对、新旧并存、消费者切换、读回和运行验证后才清理旧项。原始导入不相邻、optional/刷新语义不同或有冲突时停止自动合并。回滚先恢复旧 dataId，再回退消费者 imports；不能把模板删除或配置并存称为运行验收。
6. 私有渲染使用新的空输出目录（`render_nacos.py` 遇到非当前模板的残留文件会直接报错），发布前将文件集合与 catalog 核对，避免已移除的旧文件残留后被再次发布。发布后用 `maintain_nacos_catalog.py --apply` 把配置描述同步为 catalog 的说明。所有参数和文件说明必须保留；配置描述不包含任何真实凭据。
7. 新服务按既有引导结构接入。需要通过网关访问时同步检查路由与后端 Controller 原生路径；需要 Swagger 聚合时再显式启用并验证对应文档入口，不因新增服务默认开放管理或文档端点。

个人 XXL-JOB 已退役，不再新增其依赖、配置类或 `xxl-job.yaml` 导入。调度选用 NAS 独立 Conductor OSS，通过 REST 接入；业务 Java 调度接口尚未实现；个人服务已统一 Java 21，需要时再评估 Conductor Java SDK，本轮不引入。
