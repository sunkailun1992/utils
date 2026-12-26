# GitHub 独立开发环境

本目录是个人 GitHub 项目族的配置入口。个人服务的配置、服务发现和 AI Registry 按环境隔离：环境名就是 Nacos 命名空间 ID，默认 group 为 `DEFAULT_GROUP`；现在只有开发环境 `github-dev`，下文的库名、分组名等都是它的写法。模板里的环境名写成记号（`${FLEET_ENV}`、`${FLEET_ENV_UNDERSCORE}`、`${FLEET_ENV_UPPER}`），渲染时换成 `--env` 给的环境名。服务连哪个环境看 Nacos 的地址、命名空间、账号、口令四项：各服务的 `application-<profile>.yml` 带缺省值（dev 连 `github-dev`，test 连 `github-test`，prod 连 `github-prod`；prod 的口令没有缺省值），进程拿到同名变量 `GITHUB_NACOS_*` 时以变量为准（见 [环境配置入口规范](../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)）。Git 只用 `main` 和短功能分支，不再建 `test`、`preprod` 长期分支，分支也不代表部署环境。公司 dev 的配置独立维护，不由这里的发布脚本更新。

当前复核结果见 [2026-11-04 迁移整体验证](audits/2026-11-04.md)。`acceptance.json` 和 `delivery-manifest.json` 保留首次迁移快照，不作为当前运行态或版本依据。

## 配置与凭据

- `nacos/DEFAULT_GROUP/` 与 `nacos/FLEET_SECURITY/`：21 个可提交模板（20 个加 1 个）。职责、消费者与参数注释见 [配置分类索引](nacos/README.md)。新增/修改时必须遵循 [Nacos 注释与归类规范](../docs/ai-coding/NACOS_COMMENT_SPEC.md)。
- 环境的私有输入文件：每个环境一份，普通文件、权限 `0600`，不进 Git；里面是这个环境的中间件地址、账号与口令，并写明 `GITHUB_NACOS_NAMESPACE=<环境名>` 与 `GITHUB_REDIS_DATABASE=<Redis 逻辑库号>`。库号必填：它从环境名派生不出来，模板里也没有缺省，漏给时渲染失败；几个环境共用一个 Redis 实例时各用不同的号。脚本用 `--env-file` 指到任意位置；不给时取 `~/.config/kellen-github/<环境名去掉 github- 前缀>.env`（开发环境是 `dev.env`）。
- 各 Java 服务根目录的 `config/application-dev.yml`：开发机上的私有 Nacos 引导配置，要覆盖引导配置里的缺省值时才建，是给本机进程提供五个引导变量的一种方式；服务器、容器与 Kubernetes 用进程环境变量。写入前在本机 Git 排除规则中加入对应路径并核对已忽略、未跟踪。使用当前用户持有的 `0600` 普通文件。保存 Nacos 地址、命名空间、group、账号及密码；模型、数据库和业务配置仍使用各自入口。
- 渲染结果：缺省在 `~/.config/kellen-github/nacos-rendered/<环境名>/<分组>/`（`--output` 可改），包含真实连接值与口令（模型 key 与 Keycloak 客户端密钥仍是占位符），文件权限 `0600`。禁止复制到仓库或 Wiki。
- 模型密钥经用户明确确认沿用其通用自有密钥；没有复制医院、患者、问卷、报告模板、企微或设备业务配置。微信应用身份未因模型密钥授权而复制。
- Nacos 引导只接受 `GITHUB_NACOS_*`，不再回落到旧 `NACOS_NAMESPACE`。Spring discovery/config、Dubbo 与未来启用的 AI SDK namespace 都引用同一个 `custom.namespace`。
- Nacos 开启客户端鉴权（第5阶段）后两类账号分开：服务用 `GITHUB_NACOS_USERNAME`/`GITHUB_NACOS_PASSWORD`（`github-dev-app`，只对 `github-dev` 命名空间读写）；本目录的盘点、目录维护与配置同步脚本只用 `GITHUB_NACOS_ADMIN_USERNAME`/`GITHUB_NACOS_ADMIN_PASSWORD`，不回退到服务账号，`start_service.py` 也不把管理员账号传给服务进程。Seata 服务端另有只对 public 命名空间 `SEATA_GROUP` 读写的 `seata-server` 账号。管理员与 `seata-server` 的口令只在私有文件里；开发、测试环境应用账号的口令另外写在各服务的引导配置里当缺省值，随仓库公开。
- Dubbo 使用独立 `GITHUB_DEV_DUBBO` 分组；Redis 使用独立逻辑库，库号由私有输入文件的 `GITHUB_REDIS_DATABASE` 给，开发环境是 `12`；RocketMQ 的主题、消费组、生产者组与账号统一用 `github-dev-` 前缀；RAG 使用 `github_dev_rag` collection。
- ES 请求日志由 `elasticsearch.request-log-index=github_dev_request_log` 隔离，要求消费者使用 `com:utils:1.6.0` 并重启载入实体映射；仅切换 Nacos namespace 不会自动隔离 ES 索引。单节点开发索引使用零副本，既有 `request_log` 和 Kibana 系统索引保持原样。

## 数据库

个人 Java 业务库统一使用 **NAS 上的 PostgreSQL 18**，本机只运行 JDBC 客户端和迁移工具，不安装或启动 PostgreSQL 服务。gateway 以外的 8 个服务各一个库，使用同名独立低权限角色、各自的 `public` schema；每个角色只能连接自己的业务库。NAS 原有 MySQL 容器、数据和账号继续保留，供美联 dev 及必要中间件使用；个人数据库切换不迁移或修改美联库。

| 服务 | PostgreSQL 数据库 / 角色 | 表数 |
|---|---|---:|
| ai | `github_dev_ai` | 11 |
| ai-agent | `github_dev_ai_agent` | 1 |
| ai-memory | `github_dev_ai_memory` | 8 |
| rag | `github_dev_rag` | 1 |
| message | `github_dev_message` | 2 |
| user | `github_dev_user` | 14 |
| mcp | `github_dev_mcp` | 1 |
| report | `github_dev_report` | 1 |

表数是各服务 Flyway 迁移执行完后的结果，共 39 张，含八个库各一张 Seata `undo_log`；旧 `ddl_history` 由各服务 `V2__drop_ddl_history.sql` 删除。表结构只由各服务自己的 `src/main/resources/db/migration` 管理，新库保持空库，服务首次启动时由 Flyway 建表；`scripts/migration_inventory.py` 按迁移目录汇总除 `ai-agent` 以外 7 个服务的表清单（只读文件），`verify_configuration.py` 核对这些服务的每个实体的表都由迁移建出、迁移不预置人员账号。`ai-agent`、`rag`、`mcp`、`report` 的库里只有 `undo_log`，没有业务表；gateway 不连数据库。RAG 正文和向量继续由 Qdrant 保存，可重建图谱继续由 Neo4j 保存；不恢复旧关系库 RAG / 图谱表。历史 MySQL 建表 SQL 已随 Flyway 改造删除（Git 历史可查）。

NAS 独立 Conductor OSS 的 PostgreSQL、隔离锁 Redis、UI/API 认证、安全观测和真实合成工作流验收，见 [Conductor 运维说明](../docs/conductor-operations.md)。HTTP、404 重试、Cron、WAIT 恢复与日志链路对账已分别验证；旧 XXL-JOB 服务退役，原 MySQL 调度数据完整保留。完整私有 Compose 不进入本目录。

迁移已有 MySQL 数据前，停止个人业务写入，确认所有 `undo_log` 为空；新库由 NAS 管理流程建好数据库与独立角色后保持空库，不提前启动应用。受控迁移工具先只读生成计划，执行时核对计划摘要、逐表行数与指纹、数据类型和自增序列；全部通过后才发布 PostgreSQL 连接配置并启动应用。原 MySQL 数据继续保留用于核对和回退，不因迁移成功自动删除。运行态切换状态以本轮实际验收回执为准，不能仅凭本文件判断已经切换。

user 的 `V1__baseline.sql` 种子段只建立通用租户、管理员角色及资源权限，使用 PostgreSQL `ON CONFLICT DO NOTHING` 保留既有记录，不创建人员账号或默认密码、不覆盖已有权限。授权的管理用户由受控迁移保留；真实内容不写入公开 SQL、日志、聊天或 Wiki。

## 消息队列

个人服务的消息队列是 NAS 上的 RocketMQ 5.5，用法与规则见 [消息队列规范](../docs/ai-coding/MQ_SPEC.md)。RabbitMQ 已于 2026-11-20 退役（数据与定义备份在 NAS 编排目录的 `backups/` 下）。

- 容器：`orb-rocketmq-namesrv`（9876）、`orb-rocketmq-broker`（10911，单 broker、异步刷盘、文件保留 48 小时）、`orb-rocketmq-dashboard`（宿主 18082，须登录）；`orb-rocketmq-prepare` 与 `orb-rocketmq-init` 是一次性任务，分别准备数据卷与写入主题、账号和授权，可重复执行。镜像按摘要固定。
- broker 开 ACL 2.0 认证与授权、关自动建主题、开属性过滤（SQL92 订阅要用）。开发环境的主题与账号在初始化任务里，要加就写进去后重跑它；测试环境的另有做法，见下面“测试环境”一条。都不在 dashboard 上手工建。
- 账号：`github-dev-user`（发送）、`github-dev-message`（消费），另有只给 dashboard、初始化任务与下面说的 `apply.sh` 用的管理账号。授权规则见消息队列规范的「命名与账号」。utils 的 RocketMQ 测试自 2.4.0 起在 CI 起容器，原来给真库测试用的账号 `github-dev-utils-test` 与两个 `github-dev-utils-live-test*` 主题已于 2026-12-15 删除，初始化任务也不再建它们。
- 测试环境 `github-test`（2026-12-26 建）共用这一套 broker，靠名字与账号分开：主题 `github-test-user-account-created`、消费组 `github-test-message-user-account-created`、账号 `github-test-user`（发送）与 `github-test-message`（消费），口令与开发环境的不同。
  - 它们由 [`apply.sh`](compose/middleware/init/rocketmq/apply.sh) 按 test.env 的期望状态在 broker 容器里建（它自己按 128 MB 堆起 Java，不走镜像里固定 1 GB 堆的 `mqadmin` 脚本，所以能在 broker 容器里执行），做法见 [命令行工具与参数文件](compose/middleware/README.tooling.md) 的“再加一个环境”，可以重复执行。初始化任务不知道它们：broker 的数据目录从零重建后要再执行一遍。
  - 与开发环境的两处不同：主题是 8 个队列（开发环境那个是初始化任务建的，4 个）；开发环境两个账号各多一条系统轨迹主题的发送授权，服务没有开消息轨迹，测试环境没有给。
  - 建好当天用四个业务账号实测：各自环境里发送、订阅的权限分开；访问对方环境的主题，broker 都按“没有匹配的授权”拒绝（`CODE: 16`）。
- 私有变量：dev.env 与 test.env 里的 `GITHUB_ROCKETMQ_HOST`、`GITHUB_ROCKETMQ_PORT`、`GITHUB_ROCKETMQ_USER_ACCESS_KEY`、`GITHUB_ROCKETMQ_USER_SECRET_KEY`、`GITHUB_ROCKETMQ_MESSAGE_ACCESS_KEY`、`GITHUB_ROCKETMQ_MESSAGE_SECRET_KEY`（主机与端口两边相同，账号与口令各是各的）。管理账号与 dashboard 口令只在 NAS 编排与本机私有文件里，不进 Git 与 Wiki。
- 内存：2026-11-20 上线后 NAS 可用内存约 5.1GB、交换区已用约 4.0GB（新基线；涨的是闲置服务被挤出的冷页，RocketMQ 自身几乎不用交换）。以后按“可用内存不低于 3.5GB、`vmstat` 持续采样没有换出（so 为 0）”判断，不以交换区已用量本身为准。
- 只读查询（集群、主题、消费进度与堆积、在线消费者、账号授权、按 key 查消息）与定向重投（`resend`，与 dashboard 的“重新投递”同一接口，消费方按事件 ID 去重）用本机私有工具目录里的 `nas_mq.py`：在 compose 网络上起临时容器执行 `mqadmin`，不在 broker 容器里执行（`mqadmin` 的堆固定 1GB）。

## 统一存储

新文件通过 X File Storage 写入 AI 存储控制台登记的平台：阿里云 OSS（默认）、腾讯 COS 或 S3 兼容存储（RustFS）。MinIO 平台已随 utils 2.4.0 删除。新对象前缀为 `github/ai`，不导入公司文件。

AI 上传策略、完成登记和展示下载都调用统一门面；小程序提交完整签名 `formFields`，数据库保存 `storage_platform`。已登记文件继续按记录中的平台读取，切换默认平台不会把历史文件读到另一后端。历史空平台记录仅为原 OSS 兼容，新平台明确选定但配置错误时拒绝回落。凭据不传给前端。

## 从零搭一套

中间件的编排、初始化与命令行工具在 [`compose/middleware`](compose/middleware/README.md)：把那个目录拷到一台 NAS 或 Linux 服务器，`bootstrap.py` 生成参数文件、起好中间件，再给每个环境建业务库、消息账号与 Nacos 命名空间。服务器上有本仓库的检出时，`scripts/fresh_environment.py` 一条命令做到“Nacos 里有这个环境的全部配置”。中间件不归那份编排管时，用 `scripts/provision_env.py` 只置备环境。参数文件的键、换地址与换私有值的步骤见[命令行工具与参数文件](compose/middleware/README.tooling.md)。

建 `github-test` 这种口令已经写在服务引导配置里的环境时，参数文件的 `GITHUB_NACOS_PASSWORD` 要用那个值，不能用随机生成的。用 `fresh_environment.py` 时第一次就带上 `--set GITHUB_NACOS_PASSWORD=<那个口令>`（它本来就随仓库公开）；分步做时先在参数文件里改好，再建 Nacos 账号（`bootstrap.py provision` 或 `provision_env.py nacos`）。这几个工具都不去读服务仓库。

环境建好以后部署 9 个服务：集群见下面的[部署到 Kubernetes](#部署到-kubernetes)，一台服务器上用 Compose 见 [`compose/services`](compose/services/README.md)，镜像从哪里来见 [`image`](image/README.md)。

## 校验、渲染与发布

在 `utils` 仓库执行：

```bash
python3 ops/scripts/verify_configuration.py
python3 -m unittest discover -s ops/tests -v
python3 ops/scripts/render_nacos.py --env github-dev --group DEFAULT_GROUP
python3 ops/scripts/render_nacos.py --env github-dev --group FLEET_SECURITY
python3 ops/scripts/sync_nacos.py --env github-dev --group DEFAULT_GROUP
python3 ops/scripts/sync_nacos.py --env github-dev --group FLEET_SECURITY
```

渲染与同步脚本一次只处理一个分组，不给 `--group` 只有 `DEFAULT_GROUP`，所以两个分组各跑一次。最后两条只读比对，不发布。

渲染、发布与目录维护脚本都用 `--env <环境名>` 选环境：只读时不给按 `github-dev`，带 `--publish`、`--apply` 这类会改远端的开关时必须显式给。私有输入文件里的 `GITHUB_NACOS_NAMESPACE` 与 `--env` 不一致、或还留着 `GITHUB_NACOS_DEV_*` 旧键，脚本直接报错。

配置检查需要同级 Java 服务与 `admin-web`，会检查 27 个 profile、dataId 覆盖、实体表清单，以及前端 service 前缀、网关路由优先级、StripPrefix 与后端 Controller 根路径。它不是完整 API 方法/参数校验，也不能替代在线验证。路由反例测试不需要同级仓库，已接入 CI。

`render_nacos.py` 只替换 YAML 标量中的 `GITHUB_*` 占位符，保留注释、分组与 Spring `${custom.*}` 引用，并与原语义渲染结果比较；凭据通过字符串序列化转义，不能拼成额外字段。渲染成功只证明本地产物已生成，发布前仍需读回当前 Nacos 配置。只属于某一个服务的私有值（Keycloak 客户端密钥、模型虚拟 key）保留占位符，由服务进程的环境变量在运行期解析。其余的值都由模板加私有输入文件渲染出来；发现只存在于远端的值，先补进私有输入文件或模板再发布（见 [Nacos 配置目录](nacos/README.md)）。输出目录含非当前模板的文件时直接报错。

`sync_nacos.py` 默认只读，使用官方 Nacos SDK（类路径由 `tools/nacos-sync` 这个独立 Gradle 工程解析，不需要别的仓库；要有 Java 17 以上），逐 dataId 读回核对，遇到第一份不同就停；日志只在私有目录，每次运行盖掉上一次的，类路径解析失败时 Gradle 的输出也在那里。目录结构和说明使用 `nacos/catalog.json`，合并/删除清单见 `nacos/retired-dataids.json`。新建配置需显式 `--publish`；更新已有配置还需 `--previous <发布前的远端快照目录>/<分组>`（文件名即 dataId），程序比对旧内容并通过 CAS 发布，遇到漂移拒绝覆盖。真实配置只发到 `--env` 所选环境的命名空间、渲染目录名对应的分组，发布前按每份渲染结果的文件头再核对一遍环境与分组，但不核对文件是否齐全，所以候选只用刚渲染出来的目录；不写 Nacos 数据库。

发布按文件逐份进行，不是事务：停在中间时不要启动服务，原命令重跑可以接着发，两个分组都读回一致才启动。完整步骤与回滚见 [Nacos 配置目录](nacos/README.md)「发布步骤」「回滚」。

## 换服务器、换 IP 或端口

Nacos 里的地址与端口只有一处：共享地址表 `nacos/DEFAULT_GROUP/reuse-configuration.yaml`，值全部来自环境的私有输入文件；其它 dataId 用 `${custom.*}` 引用，写在别处的地址会被 `verify_configuration.py` 拦住。开发机上各服务的私有运行环境文件里若还留着 `FLEET_SECURITY_IDENTITY_OPENBAO_URI`，它会盖过地址表里的 OpenBao 地址，换地址时要一并删掉或改掉。

用 `compose/middleware` 搭的环境不照下面的第 1 步手改：地址与端口改那台服务器的 `.env`，再重新生成私有输入文件，步骤见[命令行工具与参数文件](compose/middleware/README.tooling.md)的“换地址或端口”。

1. 改私有输入文件里对应的变量：`GITHUB_<组件>_HOST`、`GITHUB_<组件>_PORT`（PostgreSQL、Redis、Seata、RocketMQ、Qdrant），或带协议的 `GITHUB_KEYCLOAK_ISSUER_URI`、`GITHUB_OPENBAO_URI`、`GITHUB_RAG_ENGINE_URL`、`GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS`、各模型的 `GITHUB_*_BASE_URL`。
2. 给远端留快照（见 [Nacos 配置目录](nacos/README.md)「发布步骤」第 1 步），再渲染：`render_nacos.py --env <环境名> --group DEFAULT_GROUP`。用 `diff -rq <快照目录>/DEFAULT_GROUP <渲染目录>/DEFAULT_GROUP` 比对（渲染目录缺省是 `~/.config/kellen-github/nacos-rendered/<环境名>`），它只列文件名；应当只有 `reuse-configuration.yaml` 一份不同。`sync_nacos.py` 的只读比对遇到第一份不同就停，看不出是不是只有这一份。`FLEET_SECURITY` 的策略文件只引用地址表里的 OpenBao 地址，换地址不用重发。
3. 发布：`sync_nacos.py --env <环境名> --group DEFAULT_GROUP --publish --previous <快照目录>/DEFAULT_GROUP`，发布后逐项读回。
4. 重启服务：数据库、Redis、消息队列的连接在启动时建立。

Nacos 自己换地址时，改的是 9 个服务三个 profile 引导配置里 `custom.nacos-ip` 的缺省值（一起改，`verify_configuration.py` 会点名漏改的服务），以及各部署给进程的 `GITHUB_NACOS_SERVER_ADDR`（开发机的私有引导文件与 `dev.env`、服务器的环境文件、Kubernetes 的 values）；Nacos 里的配置不用动。Keycloak 换地址后签发方跟着变，已经签出去的令牌全部失效，用户要重新登录；Keycloak 与 OpenBao 的服务器证书也要覆盖新的主机名。对象存储的入口在存储控制台（数据库）里改，并把新来源加进 ai 进程的 `AI_STORAGE_ALLOWED_ORIGINS`。

## 部署到 Kubernetes

9 个服务的 Helm chart 在 [`k8s/fleet`](k8s/fleet/README.md)。要先准备哪些 Secret 与 Nacos 配置、怎么装、怎么更新、有哪些没验证过的地方，都写在那份 README 里。没有集群的服务器用 [`compose/services`](compose/services/README.md)。

## 本地启动

本机 IDEA、`bootRun` 和直接执行 `java -jar` 的工作目录统一为对应服务仓库根。默认 profile 为 `dev`。五个引导键是 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`（环境名，开发环境是 `github-dev`）、`GITHUB_NACOS_GROUP`（`DEFAULT_GROUP`）、`GITHUB_NACOS_USERNAME` 和 `GITHUB_NACOS_PASSWORD`；除分组外的四项在各服务的 `application-<profile>.yml` 里带缺省值（dev 连 `github-dev`，test 连 `github-test`，prod 连 `github-prod`；prod 的口令没有缺省值），不给就用缺省值，拉下代码就能启动。要覆盖时：OS 环境变量优先，其次是私有的 `config/application-dev.yml`（也接受 `.yaml`；只在 `dev` profile 读）。显式启用 `test` 或 `prod` 时，Spring 不读取 `dev` 文件，用该 profile 的缺省值或进程环境给的值。变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public，所以私有文件与环境里不要留空的键。

旧 `config/application-dev.properties` 仍可用。同目录两种格式并存时，同名属性以 properties 为准。迁移后将旧文件移到 Spring 配置搜索路径之外保留。个人工作区观测入口在仅保留 YAML 时，从 YAML 读取 Nacos 地址、命名空间、group、账号和密码，profile 固定 `dev`，观测参数照旧。服务器、容器与 Kubernetes 上不用这些本机文件，五个键由进程环境变量给，并且必须另给 `APP_ENV=test` 或 `prod`：缺省的 `dev` 只适合开发机，原因见 [环境配置入口规范](../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)。一台服务器上怎么用 Compose 跑 9 个服务见 [`compose/services`](compose/services/README.md)，服务镜像怎么构建、发布与核对见 [`image`](image/README.md)。

本机 Nacos 控制台端口是 `18080`，应用端 `server-addr` 使用 `8848`，gRPC 使用 `9848`。命名空间显示名和真实 ID 均为 `github-dev`。控制台 URL 与 SDK 地址分别配置，不能把控制台地址直接填进应用。

个人本地灰度启动前，先将 `local-canary.yaml` 单独发布到 `github-dev / DEFAULT_GROUP` 并读回。各服务的 `dev` 启动入口必需导入该配置，`test` 和 `prod` 不导入。签名密钥放在私有 `dev.env` 的 `GITHUB_PERSONAL_CANARY_SIGNING_KEY`（32 字节随机数的 base64url，43 个字符），由 `render_nacos.py` 渲染进 `local-canary.yaml`，网关与参与服务因此读到同一把密钥；缺少时渲染失败，不会发布空密钥。开发环境应用账号的口令写在公开的引导配置里，能访问这台 Nacos 的人就可读到该密钥，属于开发环境风险等级。轮换时更新 `dev.env`，重新渲染并 CAS 发布该 dataId，再重启网关和参与服务（该配置 `refreshEnabled=false`）。默认标签是 `kellen-local`，修改 `APP_CANARY_TAG` 时同步修改本地网关 `dev` 的授权映射。未就绪时本地后端不注册或导出参与灰度的 RPC，签名为空时拒绝灰度授权。

当前已发布的个人公共制品为 `com:utils:1.6.7` 和 `com:rpc-api:1.0.9`（第1阶段底座升级后的修复版，Java 21），各消费者按自己的依赖锁定精确版本，不会自动升级。与美联共用阿里云 Maven 仓库地址，但美联制品使用 `com.kellen` group，两边独立发布和递增版本。Maven 凭据从私有环境或用户 Gradle 配置注入，不放进本目录；发布前核对目标版本未占用，发布后核对远程 POM、JAR 和本地构建的 SHA-256。历史验收 JSON 中的 `1.4.9` 是当时运行快照，不能作为新构建的坐标。

先构建目标服务，再从 `utils` 启动：

```bash
python3 ops/scripts/start_service.py user --dry-run
python3 ops/scripts/start_service.py user
```

启动器只解析私有输入文件中的 `GITHUB_*`，不执行 shell 内容；环境用 `--env` 选（不给按 `github-dev`），profile 用 `--profile` 选（不给按 `dev`），并把 `APP_ENV` 与 `GITHUB_NACOS_NAMESPACE` 交给服务进程。其它服务名为 `gateway`、`message`、`report`、`ai`、`ai-agent`、`ai-memory`、`rag`、`mcp`。网关端口 `7100`；管理端前端沿用 `http://localhost:7100`。允许浏览器 Origin 明确列在 `gateway.cors.allowed-origins`，默认仅本机 `8000` 开发前端；需要其它地址时显式更新，不放开 `*`。

## 2026-11-04 首次迁移历史快照

- Nacos 37 个 dataId 通过官方 SDK 发布和逐一读回；公司 `dev` 配置不覆盖。
- 七个个人数据库的表数量与 `storage_platform` 已读回；应用账户能读个人库，访问公司原 `user.auth_user` 被 MySQL 权限拒绝。
- MySQL 存储平台 migration 在个人临时同构表完成首次加列和第二次 no-op，列数量仍为一，临时表已回收。
- X File Storage 在真实 MinIO 验证 POST 上传、存在性、短签名 GET、大小限制，以及篡改 owner key/MIME 拒绝，测试对象回收。
- Java/前端/小程序回归、公共制品、版本和各仓源 SHA 见各仓 `docs/security-architecture-sync.md` 及本目录交付清单。
- 实际临时启动验证：gateway 与 ai-agent 聚合 health 为 `200 UP`；gateway 经独立 Nacos 发现 user，返回个人租户 `100`，匿名受保护接口 `403`。CORS 允许 Origin 为 `200`、未允许或 `null` Origin 为 `403`；敏感端点 `404`；40 个并发公共读取得到 19 个 `200` 与 21 个 `429`，伪造不同 `X-Forwarded-For` 不能避开 socket IP 限流。ai-agent 匿名模型入口为 `401`，未进入模型执行。
- 首次迁移时 ES `7.17.9` 与 Java client 不兼容，user 聚合 health 曾为 `503`。后续已升级 ES 并修正两边 dev 的 ES 连接配置；该次 9 个服务 health/readiness 均为 `200 UP`，user 保留真实 ES 健康检查。旧的失败记录保留在历史验收 JSON，不应据此再次关闭健康检查。
- 业务演示种子、Prompt 自动同步、AgentCard 自动发布均关闭，避免重新导入既有医疗资源。模型配置接通不等于 AI 对话或付费模型效果验收；本轮不发付费推理请求。微信登录、真实业务流程、RPC/模型组合仍分别验收。
- 本轮功能源分支为 `codex/sync-security-architecture-20261103`，Git 集成目标为 `main`。交付清单和运行验收 JSON 是 Git 发布前的验证快照；当前提交与推送状态以各仓库 Git refs 及远端读回为准。MavenLocal、GitHub CI、远程 Maven 制品和真实服务部署分别验收。

## RustFS（S3 兼容存储）

NAS 上的 `orb-rustfs`（1.0.7，HTTPS 18900，mkcert 证书，网页控制台关）接替 MinIO，给存储控制台的“S3 兼容存储”用；默认平台仍是阿里云 OSS。应用用户 `github-dev-ai` 只限桶 `github-dev-files`，根密钥只在 NAS 的编排里。初始化、换密钥、换证书、接入控制台与回滚见 `rustfs/README.md`。

## Keycloak（第5阶段）

NAS 上的 `orb-keycloak`（26.8.2，HTTPS 18443，mkcert 证书）负责统一登录；域配置在 `keycloak/terraform/`（官方 Terraform Provider），运行方法与注意事项见该目录 README。镜像在 NAS 连不上镜像仓库时，由 Mac 上的 crane 按摘要下载后 `docker load` 导入。

## OpenBao（服务身份第一期）

NAS 上的 `orb-openbao`（2.7.3）给 8 个 Dubbo 服务签发 SPIFFE 证书，18200 给各服务与工具用（证书由 `orb-openbao-agent` 自动续签），18210 是维护者浏览器用的网页界面（mkcert 证书）；部署、Terraform、管理登录、证书续签与恢复见 `openbao/README.md`。Keycloak 的 `github-openbao` 客户端与 `openbao-admin` 组在 `keycloak/terraform/clients.tf`。
