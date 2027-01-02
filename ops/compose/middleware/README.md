# 中间件（一台主机一套）

核心中间件的 Compose 部署文件：PostgreSQL、Redis、Nacos、RocketMQ、Seata、Keycloak、OpenBao，外加七个可选分组（Qdrant、RocketMQ 控制台、Neo4j、RustFS、监控、Kibana、模型网关 LiteLLM）；另外两个分组是 RAG 引擎与管理后台，它们的容器和 9 个服务在一起。NAS 与普通 Linux 共用一份 `compose.yaml`，差别只在每台机器自己的 `.env`。把这个目录拷到新机器上，`init` 生成参数，`up` 起来并等到全部健康；换 IP、换端口只改 `.env`。这个目录里没有地址、环境名和口令。9 个服务自己的编排在 [ops/compose/services](../services/README.md)。要从空机器一条命令装到能登录后台，用[安装镜像](../../installer/README.md)。

NAS 上现在跑的那一套（容器名 `orb-*`）不归这份编排管，不要在那台机器上用它重建。两边差在哪，见「与 NAS 现网对照」。

## 目录

| 路径 | 内容 |
|---|---|
| `compose.yaml` | 全部服务，镜像写成“仓库:版本@摘要” |
| `hosts/linux.env.example`、`hosts/nas.env.example` | 两种主机的参数样例，键相同、值不同；`init` 照它生成 `.env` |
| `init/` | 各一次性任务的脚本与配置模板，分目录放，只读绑进容器 |
| `bootstrap.py` | 操作入口：生成参数、启动并等健康、核对各组件、置备环境、导出与导入镜像 |
| `fleet_provision.py` | 按环境置备的逻辑，`bootstrap.py` 与 `ops/scripts/provision_env.py` 共用 |
| `images.lock`、`lock_images.py` | 镜像版本与多架构摘要，以及更新它们的脚本 |
| `README.adjust.md`、`README.tooling.md`、`README.identity.md` | 装好以后要调整什么；命令行工具与参数文件；TLS 与身份 |

运行后生成、不进 Git 的：`.env`（这台机器的参数与私有值，0600）、`env/<环境名>.env`（一个环境的参数，0600）、`images/`、`compose.images.yaml`。

## 从零到可用

前提：

- Docker Engine 与 Compose 2.3.0 以上，Python 3.8 以上（只用标准库）。
- 当前账号能直接运行 `docker`；要靠免密 sudo 的，在 `init` 之后把 `.env` 里的 `MW_DOCKER` 改成 `"sudo -n docker"`（nas 样例已经是这样）。
- 内存留得出来：核心服务的上限加起来，linux 样例约 9.25 GB，nas 样例约 7.25 GB；可选分组各要多少见「可选分组登记表」。
- 时钟准，令牌与证书都看时间；差 30 秒以上 `up` 会拒绝。
- 「端口」一节列的端口没有被占用，并且只对内网开放。

步骤（每一步都可以重复执行）：

1. **拷目录。** 在仓库里打包，拷到新机器上解开：

   ```bash
   git archive --format=tar.gz --output fleet-middleware.tgz HEAD ops/compose/middleware
   ```

   ```bash
   tar -xzf fleet-middleware.tgz && cd ops/compose/middleware && chmod -R a+rX init
   ```

   `git archive` 只带已提交的文件，不会带走本机的 `.env`、`env/` 和 macOS 的 `._*` 文件。用别的办法从 Mac 打包时要设 `COPYFILE_DISABLE=1`，并自己排除这几样。

2. **生成参数。** `--advertise-host` 是各服务访问这台机器用的主机名或 IPv4 地址，不会自动猜；`--env` 是这台机器的主环境名，定了以后不要改。

   ```bash
   python3 bootstrap.py init --host-type linux --advertise-host <主机名或地址> --env <环境名>
   ```

   NAS 写 `--host-type nas`，并且必须加 `--data-root <数据卷上的目录>`。浏览器要用域名打开的加 `--public-host <域名>`。要可选分组就加 `--profiles`，几个用逗号分隔，例如 `--profiles vector,graph`，`all` 是全部；有哪些见「可选分组登记表」。口令全部随机生成，只写进 `.env`；另存一份到密码管理器，搬数据、换口令时要用到当时的值。

3. **启动。** 等常驻服务全部健康、一次性任务全部成功才返回：

   ```bash
   python3 bootstrap.py up
   python3 bootstrap.py status
   ```

   再跑一次 `python3 bootstrap.py check`：健康检查只说明容器活着，`check` 给数据库、Redis、消息队列和开了的向量库、图库、对象存储、日志库各做一次真实的写、读、删。开了监控的，给采集器报一条日志与一条链路再查回来，数一数几个服务的指标与日志真的进来了；开了模型网关的，把登记了的模型各真调一次。并确认越权的、口令不对的都被拒绝。

   这台机器拉不到镜像时，先在拉得到的机器上运行 `python3 bootstrap.py images save --out <目录>`，把目录拷过来，运行 `python3 bootstrap.py images load --from <目录>`，再 `up`。

4. **置备一个环境。** 生成这个环境的参数文件，再建业务库与角色、RocketMQ 主题与账号、Nacos 命名空间与应用账号：

   ```bash
   python3 bootstrap.py env-file --env <环境名>
   python3 bootstrap.py provision --env <环境名>
   ```

   一台机器上放第二个环境时，给它另一个 Redis 逻辑库号：`env-file` 后面加 `--set GITHUB_REDIS_DATABASE=<库号>`。服务引导配置里已经写着这个环境的 Nacos 口令时，`provision` 之前先把参数文件的 `GITHUB_NACOS_PASSWORD` 改成它，见 [命令行工具与参数文件](README.tooling.md) 的“两份参数文件”。

5. **其余在仓库检出里做。** Keycloak 与 OpenBao 的配置由 Terraform 管（`ops/keycloak/apply_env.py`、`ops/openbao/apply_env.py`，用 `--middleware-dir` 指到这个目录）；Nacos 配置的渲染与发布见 [ops/nacos/README.md](../../nacos/README.md)。

全新的机器上如果有仓库检出，可以不走上面五步，用一条命令从零做到 Nacos 里有这个环境的全部配置、服务的环境变量与身份都备好；要连 9 个服务一起起，见[命令行工具与参数文件](README.tooling.md)的“第一次装”。它把本目录拷一份到工作目录里再执行，数据也放在工作目录下，所以不要和手工做的五步混用：

```bash
sudo python3 ops/scripts/fresh_environment.py --env <环境名> --host-type linux --advertise-host <主机名或地址> --work-dir <工作目录>
```

没起来时在本目录看是哪个服务、为什么（NAS 上命令前面加 `sudo -n`）：

```bash
docker compose ps -a
docker compose logs <服务名>
```

| 看到什么 | 怎么办 |
|---|---|
| `prepare` 退出 1 | 最后一行点名是哪个键、差什么，照着改 `.env` |
| `postgres-init`、`nacos-init`、`rocketmq-init` 说口令登录不上 | 数据目录是以前建的，`.env` 是新生成的。把 `.env` 里对应的口令改成当时的，或者换一个空的数据根 |
| `neo4j` 或 `elasticsearch` 一直不健康，日志里它自己却已经起来了 | 口令对不上：数据目录是以前建的，或者在组件里改过口令。把 `.env` 里的写成实际用的那个，再 `up` |
| `elasticsearch` 起来以后又变成不健康，日志里有 `disk watermark` | 它所在的分区用到了九成，大的分区是剩不到 150 GB，新索引放不下去。腾出空间，回到这条线以下就自己恢复 |
| 健康检查一直不过 | 先看内存够不够、磁盘是不是太慢；机械盘上把 `MW_START_TIMEOUT_SECONDS` 调大 |

命令的完整说明、退出码、出错看哪份日志、离线镜像、再加一个环境、换地址与换私有值的命令，都在 [命令行工具与参数文件](README.tooling.md)。哪些要你填、换 IP 或端口时动哪几处、加分组和升级时跟着做什么，见[装好以后要调整什么](README.adjust.md)。

## 参数文件

`.env` 里的键都以 `MW_` 开头，每个键的意思写在两份样例的注释里。

- 用 `init` 生成，不要手工复制样例：Compose 会把 `键= # 说明` 里的说明读成值。真复制了，`prepare` 会因为口令里有不允许的字符停下来。
- `.env` 已经存在时 `init` 不覆盖，只补新增的键。这时参数都可以省，给了又与 `.env` 不同就拒绝。
- 直接敲 `docker compose` 时，shell 里同名的 `MW_*` 变量会盖过 `.env`；`bootstrap.py` 调用前会清掉它们。可选分组也只有 `bootstrap.py` 会按 `MW_PROFILES` 带上，直接敲要自己加 `--profile`。
- 有两个分组不写进 `MW_PROFILES`，登记过证书代理才由 `bootstrap.py` 自动带上，没登记就不起：`identity` 里是续签监听证书的 `openbao-agent`；`monitoring-identity` 里是 `prometheus` 与替它取证书的 `prometheus-agent`，还要开着 `monitoring`。
- 分组 `engine` 与 `web` 写进 `MW_PROFILES`，这边只给它们备好参数、密钥与证书；容器由[服务的编排](../services/README.md)起，`up`、`status`、`down` 都不管它们。

### 端口

| 服务 | 键 | linux | nas | 谁来连 |
|---|---|---|---|---|
| PostgreSQL | `MW_POSTGRES_PORT` | 5432 | 5432 | 各服务 |
| Redis | `MW_REDIS_PORT` | 6379 | 6379 | 各服务 |
| Nacos | `MW_NACOS_PORT`、`MW_NACOS_GRPC_PORT` | 8848、9848 | 8848、9848 | 各服务、配置发布 |
| Nacos 控制台 | `MW_NACOS_CONSOLE_PORT` | 8080 | 18080 | 浏览器 |
| RocketMQ namesrv | `MW_ROCKETMQ_NAMESRV_PORT` | 9876 | 9876 | 收发消息的服务 |
| RocketMQ broker | `MW_ROCKETMQ_BROKER_PORT` | 10911 | 10911 | 收发消息的服务 |
| Seata | `MW_SEATA_PORT` | 7091 | 7091 | 各服务 |
| Keycloak | `MW_KEYCLOAK_PORT` | 8443 | 18443 | 各服务、浏览器 |
| OpenBao | `MW_OPENBAO_PORT` | 8200 | 18200 | 各服务、Terraform |
| Qdrant（可选） | `MW_QDRANT_PORT` | 6333 | 6333 | RAG 服务与引擎 |
| RocketMQ 控制台（可选） | `MW_ROCKETMQ_DASHBOARD_PORT` | 8082 | 18082 | 浏览器 |
| Neo4j（可选） | `MW_NEO4J_BOLT_PORT`、`MW_NEO4J_HTTP_PORT` | 7687、7474 | 7687、7474 | RAG 引擎、浏览器 |
| RustFS（可选） | `MW_RUSTFS_PORT` | 9000 | 18900 | ai、浏览器 |
| Elasticsearch（可选） | `MW_ELASTICSEARCH_PORT` | 9200 | 9200 | 写日志、查日志的组件 |
| 采集器（可选） | `MW_OTLP_PORT` | 4318 | 14318 | 各服务 |
| Grafana（可选） | `MW_GRAFANA_PORT` | 3000 | 13000 | 管理员的浏览器 |
| Jaeger（可选） | `MW_JAEGER_PORT` | 16686 | 16686 | 管理员的浏览器 |
| Kibana（可选） | `MW_KIBANA_PORT` | 5601 | 5601 | 浏览器 |
| LiteLLM（可选） | `MW_LITELLM_PORT` | 4000 | 14000 | ai、ai-agent、rag、RAG 引擎、管理员的浏览器 |
| RAG 引擎（可选，容器在服务那边） | `MW_RAG_ENGINE_PORT` | 18091 | 18091 | rag |
| 管理后台（可选，容器在服务那边） | `MW_WEB_PORT` | 443 | 10443 | 浏览器 |

- broker 与 Seata 的宿主端口、容器端口、监听端口三者同号：它们把“对外主机:监听端口”告诉客户端，客户端照着连。
- Nacos 客户端自己把主端口加 1000 去连 gRPC，所以 `MW_NACOS_GRPC_PORT` 固定等于 `MW_NACOS_PORT` 加 1000，由 `bootstrap.py` 算出写回，不要单独改。
- broker 的端口要在 1026 到 65000 之间，它还占用这个端口加 1 与减 2 的两个口（只在容器里）。
- `MW_RAG_ENGINE_PORT` 只用来算 rag 连哪里。端口由[服务的编排](../services/README.md)的 `FLEET_RAG_ENGINE_PUBLISH` 发布，改的时候两边写成一样。`MW_WEB_PORT` 也是，那边是 `FLEET_WEB_PUBLISH`。

### 改了之后要做什么

| 改的键 | 接着做什么 |
|---|---|
| `MW_ADVERTISE_HOST`、`MW_PUBLIC_HOST`、`MW_*_PORT` | 见「换 IP 或端口」 |
| 口令、令牌、密钥 | 见「换口令」 |
| `MW_*_MEMORY`、`MW_*_HEAP`、`MW_NEO4J_PAGECACHE`、`MW_REDIS_MAXMEMORY`、`MW_POSTGRES_MAX_CONNECTIONS`、`MW_LOG_RETENTION_DAYS`、`MW_BIND_ADDRESS`、`MW_TZ`、`MW_KEYCLOAK_IMAGE` | `up`，只重建改到的容器，期间那个中间件短暂不可用 |
| `MW_PROFILES` 加一个分组 | `up`；名字写错会停下来报错。服务那边要不要跟着动，见[装好以后要调整什么](README.adjust.md)的“加一个可选分组” |
| `MW_PROFILES` 去掉一个分组 | 先 `down`，再改，再 `up`。先改的话 Compose 看不见那个分组，它的容器会留着继续跑 |
| `MW_DATA_ROOT` | 先 `down`，把整个目录连同属主、权限搬过去，再改，再 `up`。服务的 `.env` 里指着旧目录的也跟着改（`FLEET_EXTRA_CA_FILE`、`FLEET_LOG_DIR`、`FLEET_WEB_TLS_DIR`、`FLEET_RAG_ENGINE_AGENT_DIR`、`FLEET_TRUST_BUNDLE_FILE`），重建服务；`FLEET_LOG_DIR` 漏了，服务照常跑，日志却进不了日志库 |
| `MW_PROJECT` | 先 `down`，再改，再 `up`；先改的话旧容器还占着端口。带上监控的服务，`.env` 里的 `FLEET_MIDDLEWARE_NETWORK` 也改成 `<MW_PROJECT>_default`，重建服务 |
| `MW_HOME_ENV` | 不能改：OpenBao 的信任域与首套 PKI 在第一次 `up` 时就按它定了 |
| `init/` 下的模板或脚本 | `down` 再 `up`：Compose 看不出绑进来的文件内容变了，不会重建容器 |

### 私有值

样例里标了 `# generate:<种类>` 的键由 `init` 随机填写：

| 种类 | 生成什么 | 哪些键 |
|---|---|---|
| `password` | 32 位字母数字 | 各个 `*_PASSWORD`、`MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET`、`MW_KEYCLOAK_PROMETHEUS_SECRET`、`MW_LITELLM_*_SECRET`、`MW_OTLP_TOKEN` 与 `MW_ACTUATOR_TOKEN` |
| `base64-32` | 32 个随机字节的标准 Base64 | `MW_NACOS_AUTH_TOKEN`；Nacos 要求它是 Base64，原文至少 32 字节 |
| `hex-32` | 32 个随机字节的十六进制 | `MW_NACOS_IDENTITY_KEY`、`MW_NACOS_IDENTITY_VALUE`、`MW_KIBANA_ENCRYPTION_SECRET` |

自己改口令时只用字母、数字和 `. _ ~ + / = -`，别的字符 `prepare` 不收：口令会原样写进配置文件、SQL 与 HTTP 表单，这些字符在哪里都不用转义。`MW_NEO4J_PASSWORD` 与 `MW_LITELLM_DB_PASSWORD` 另外不能有 `/`：前一个被镜像拿来分开账号与口令，后一个要写进连接串。图库与对象存储的口令至少 8 位，模型网关的五把访问密钥（下文的换口令表里列着）至少 13 位，`MW_KIBANA_ENCRYPTION_SECRET` 至少 32 位，短了 `prepare` 也会停下来。

上游模型的 `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY` 不是随机生成的，由你填，见[装好以后要调整什么](README.adjust.md)的“服务器参数文件里”。

## 各中间件怎么配

共同的约定：常驻服务都有健康检查（两个采集器由 `bootstrap.py` 从外面问）、内存上限和 `restart: unless-stopped`，机器重启后由 Docker 自己拉起来，不用再跑 `up`；停机 3 天以上的例外，见 [TLS 与身份](README.identity.md)的“出了问题”。一次性任务失败就停下来，不自动重启；每次 `up` 都会重跑，已经就绪时不改任何东西。`prepare` 排在最前面，核对参数、建数据目录并改成各镜像运行用户的属主、放好 Redis、RocketMQ、Kibana、模型网关与监控的配置，其余服务等它成功才启动（[启动顺序](https://docs.docker.com/compose/how-tos/startup-order/)）。数据都在 `${MW_DATA_ROOT}/<服务名>/` 下。没开的分组不起容器，它要的私有值 `init` 时也先生成好。

### PostgreSQL 18.7（`postgres`、`postgres-init`）

- 配置：18 起数据放在按大版本号分的子目录里，挂载点是 `/var/lib/postgresql`，不是以前的 `/var/lib/postgresql/data`。口令与初始化参数只在数据目录为空、第一次启动时生效。经网络来的连接一律要口令；容器里的本机套接字不要，`provision` 靠它执行建库 SQL。
- 初始化：`postgres-init` 给把数据存在这里的组件各建一个角色和同名库（`keycloak`、`openbao`、`litellm`；没开分组 `ai` 时 `litellm` 是空的），库只对自己的角色开放；角色用 `.env` 里的口令登录不上时，才把口令改过来。业务库按环境建，在 `provision` 里。
- 判健康：`pg_isready` 走 TCP。第一次初始化时的临时实例只开本机套接字，走 TCP 就不会提前判成健康。
- 出处：[官方镜像说明](https://hub.docker.com/_/postgres)、[镜像源码](https://github.com/docker-library/postgres)。

### Redis 7.4.7（`redis`）

- 配置：模板是 `init/redis/redis.conf.template`，口令写在渲染出来的配置文件里，不写在启动命令里。开 AOF，每秒落盘一次；内存到上限时让写入报错，不淘汰会话和锁。几个环境共用这个实例时各用一个逻辑库（环境参数文件里的 `GITHUB_REDIS_DATABASE`），一共 16 个。
- 初始化：不需要。
- 判健康：`redis-cli ping` 回 `PONG`；正在装载 AOF 时回的是 `LOADING`，不算健康。
- 出处：[官方镜像说明](https://hub.docker.com/_/redis)、[持久化](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)。

### Nacos 3.3.0（`nacos`、`nacos-init`）

- 配置：单机模式，数据用内嵌的 Derby。开鉴权后 `NACOS_AUTH_TOKEN`、`NACOS_AUTH_IDENTITY_KEY`、`NACOS_AUTH_IDENTITY_VALUE` 缺一个，镜像的启动脚本就直接退出。`JVM_XMN` 置空，由 JVM 自己分新生代：镜像缺省给 512m，小堆放不下。
- 初始化：2.4.0 起没有缺省口令。`nacos-init` 用 `POST /nacos/v3/auth/user/admin` 给管理员 `nacos` 设口令，已经设过就只核对能登录。口令留空时服务端会随机生成一个，所以脚本先挡住空值。命名空间与应用账号在 `provision` 里。
- 判健康：`GET /nacos/v3/admin/core/state/readiness`，开了鉴权也不用带凭据。
- 出处：[鉴权](https://nacos.io/en/docs/latest/manual/admin/auth/)、[镜像源码](https://github.com/nacos-group/nacos-docker/tree/v3.3.0)。

### RocketMQ 5.5.0（`rocketmq-namesrv`、`rocketmq-broker`、`rocketmq-init`）

- 配置：模板是 `init/rocketmq/broker.conf.template`。单 broker、异步刷盘、消息留 48 小时；不自动建主题，消费组可以自动建；开属性过滤（按 SQL92 订阅要用）；ACL 2.0 的认证与授权都开。`HEAP_OPTS` 会整段替换镜像缺省的堆参数，所以直接内存上限也写在里面。
- 初始化：broker 第一次启动时按 `initAuthenticationUser` 建超级用户 `fleet-admin`，账号已存在就跳过。`rocketmq-init` 只读不写，核对 broker 已按对外地址登记、管理员凭据可用。主题、消费组、应用账号与授权由 `provision` 在 broker 容器里执行 `init/rocketmq/apply.sh` 落下去：只写缺的或不同的，多出来的不删。`check` 另有一个专用的主题 `fleet-check`，没有应用账号用得了它。
- `mqadmin` 的两个坑：凭据只从 `<rocketmq.home.dir>/conf/tools.yml` 读，脚本临时写一份、用完删掉；执行中抛异常时它仍以 0 退出，所以脚本按成功时打印的文字判断。
- 判健康：没有 HTTP 健康接口，用 bash 的 `/dev/tcp` 连监听端口。
- 出处：[容器部署](https://rocketmq.apache.org/docs/quickStart/02quickstartWithDocker/)、[访问控制](https://rocketmq.apache.org/docs/bestPractice/06access/)、[镜像源码](https://github.com/apache/rocketmq-docker/tree/master/image-build)、[服务端源码](https://github.com/apache/rocketmq/tree/rocketmq-all-5.5.0)。

### Seata 2.7.0（`seata`）

- 配置：配置、注册与存储都用缺省的文件方式，会话存在 `seata/sessionStore`；各服务按固定地址直连，不经注册中心。2.7.0 的客户端协议与健康检查共用一个端口，官方缺省 8091，这里用 `SEATA_PORT` 改成 7091，与 Nacos 共享地址表的缺省值一致。`SEATA_IP` 与端口会写进全局事务号，必须就是各服务连它用的地址。
- 启动：镜像缺省命令把 Java 放到后台，再用 `tail -f` 挂住容器，Java 退出了容器还在，停止信号也到不了它。`init/seata/run.sh` 改成前台跑：停止信号转给 Java，Java 退出容器就退出。
- 判健康：`GET /health` 的响应体是 `ok`；不健康时也回 200，所以要看内容。这一版没有控制台口令要设。
- 镜像：2026-12-25 查 Docker Hub 时没有 `2.7.0` 这个标签，只能按摘要拉。引用写成“仓库:版本@摘要”时 Docker 只认摘要，版本号是给人看的。
- 出处：[容器部署](https://seata.apache.org/docs/ops/deploy-by-docker/)、[源码](https://github.com/apache/incubator-seata/tree/v2.7.0)。

### Keycloak 26.8.2 与 OpenBao 2.7.4（`tls-init`、`keycloak`、`openbao`、`openbao-init`、`openbao-agent`）

- 配置：Keycloak 用官方镜像的生产模式，库在 PostgreSQL，HTTPS 证书由 `tls-init` 建的引导 CA 签，也可以换成正式的。新建容器后第一次启动会先做一次构建，启动会慢一些；嫌慢就用 `MW_KEYCLOAK_IMAGE` 换成预构建的镜像。它建表用的 Liquibase 不往外报使用情况。OpenBao 也存在 PostgreSQL，静态封印，重启后自己解封；服务端配置第一次由模板生成，之后不覆盖。
- 初始化：`tls-init` 建引导 CA、主环境的身份根与中间 CA、封印密钥，把公开材料放进 `${MW_DATA_ROOT}/public/`。Keycloak 在空库里建引导管理客户端 `fleet-bootstrap`，域与客户端由 `ops/keycloak/apply_env.py` 建。`openbao-init` 初始化 OpenBao、核对审计已打开、把中间 CA 导进 PKI，再把监听证书换成 PKI 签的；策略与认证方式由 `ops/openbao/apply_env.py` 建。
- **监听证书续签**：OpenBao 的监听证书只有 30 天，过期以后服务续不了自己的证书，一天之内服务之间的调用会全断。登记过证书代理的主机由 `openbao-agent` 自己续；没登记的只在跑 `up` 时续签（剩不到 10 天就换），每周至少跑一次 `up`。怎么登记见 [TLS 与身份](README.identity.md) 的“Terraform 与身份登记”。
- 判健康：Keycloak 读管理端口 9000 的 `/health/ready`，镜像里没有 curl，用 bash 的 `/dev/tcp` 发请求。OpenBao 用 `bao status`：已解封、或还没初始化都算健康，初始化过却封着、连不上都不算；它不核对证书，证书过期从这里看不出来。
- 产出放哪、操作者要保管什么、两套 Terraform 怎么跑、身份怎么登记、出了问题怎么办、官方出处，都在 [TLS 与身份](README.identity.md)。

### Qdrant 1.20.0（`qdrant`，分组 `vector`）

- 配置：不向厂商上报使用统计；只发布 HTTP 端口。没有设 API key，只能放在受信的内网里。
- 判健康：`GET /readyz`。镜像里没有 curl，用 bash 的 `/dev/tcp` 发请求。
- 出处：[监控](https://qdrant.tech/documentation/guides/monitoring/)、[使用统计](https://qdrant.tech/documentation/guides/telemetry/)。

### RocketMQ 控制台 2.1.0（`rocketmq-dashboard`，分组 `console`）

- 配置：登录方式设成 `acl`，用 `fleet-admin` 与 `MW_ROCKETMQ_ADMIN_PASSWORD` 登录。缺省的文件方式在没有账号文件时会退回程序包自带的账号，不能用。关掉 VIP 通道：它改连 broker 监听端口减 2 的口，那个口没有发布。
- 判健康：首页有 HTTP 响应。
- 出处：[源码](https://github.com/apache/rocketmq-dashboard/tree/rocketmq-dashboard-2.1.0)。

### Neo4j 5.26.33 社区版（`neo4j`，分组 `graph`）

- 配置：RAG 引擎把知识图谱存在这里。APOC 插件在镜像里，启动时拷进插件目录，不联网；只放行引擎用到的 9 个过程与函数。堆与页缓存由 `MW_NEO4J_HEAP`、`MW_NEO4J_PAGECACHE` 定，图大了先加页缓存。不向厂商上报使用统计。
- 初始化：不需要。账号是 `neo4j`，口令 `MW_NEO4J_PASSWORD` 只在第一次建库时写进去。
- 判健康：登录进去查一句。
- 网页界面：打开 `http://<主机>:<MW_NEO4J_HTTP_PORT>`，连接地址写 `bolt://<主机>:<MW_NEO4J_BOLT_PORT>`。
- 出处：[Docker 镜像](https://neo4j.com/docs/operations-manual/5/docker/introduction/)、[插件](https://neo4j.com/docs/operations-manual/5/docker/plugins/)、[内存](https://neo4j.com/docs/operations-manual/5/performance/memory-configuration/)。

### RustFS 1.0.7（`rustfs`、`rustfs-init`，分组 `storage`）

- 配置：S3 兼容的对象存储，给后台的“文件存储”用。走 HTTPS，证书由 `tls-init` 用引导 CA 签；到期重签的它自己重读，名字变了的 `up` 会重启它一次。网页控制台关着。根账号 `fleet-root` 每次启动从 `.env` 取口令，只给初始化用，不给业务。
- 初始化：`rustfs-init` 建主环境的桶 `<主环境>-files`、只限这一个桶的策略，和应用账号 `<主环境>-ai`，它的口令是 `MW_RUSTFS_APP_PASSWORD`。
- 接进后台，只做一次：“文件存储”里点“新增存储”，供应商类型选 S3 兼容存储，接口地址写环境参数文件里的 `GITHUB_RUSTFS_URL`，存储桶与访问密钥就是上面那两个名字，私有密钥是 `MW_RUSTFS_APP_PASSWORD`，区域留空；保存后跑一次“读写探测”。这个地址 ai 已经许连，不用另外配。它保存以后在后台改不了：以后可能换 IP 的，先定下公开域名（`MW_PUBLIC_HOST`），或者把 `MW_ADVERTISE_HOST` 定成主机名，再登记；已经登记了的，改法见[装好以后要调整什么](README.adjust.md)的“换 IP、端口或域名”。先不要设成默认平台：浏览器直接上传还不支持 S3 兼容存储，见 [ops/rustfs](../../rustfs/README.md)。
- 文件由浏览器直接从它下载，所以打开后台的电脑也要信任 `public/bootstrap-ca.pem`，换成正式证书的不用。
- 判健康：`GET /health`。
- 出处：[官方文档](https://docs.rustfs.com/en)、[源码](https://github.com/rustfs/rustfs/tree/1.0.7)、[命令行工具 `rc`](https://github.com/rustfs/cli)。

### Elasticsearch 9.5.6（`elasticsearch`、`elasticsearch-init`，分组 `monitoring`）

- 配置：运行日志库，单节点，要登录，走明文 HTTP。不用内存映射，所以不必改宿主机的 `vm.max_map_count`。`MW_ELASTICSEARCH_HEAP` 不要超过内存上限的一半。管理账号是 `elastic`，口令 `MW_ELASTICSEARCH_PASSWORD`。
- 初始化：`elasticsearch-init` 建主环境的日志流 `<主环境，连字符换成下划线>_runtime_log`（字段与 [索引模板](../../observability/es/README.md)相同）、只能写的账号 `<主环境>-log-writer`、只能读的账号 `<主环境>-log-reader`，再设好 Kibana 连它用的内置账号的口令。
- 保留：超过 `MW_LOG_RETENTION_DAYS` 天的日志由它自己删。它按整个索引删，从那个索引不再写入时算起；保留 30 天时 7 天换一个索引，所以实际留 30 到 37 天。
- 判健康：能登录，并且集群状态不是 red。
- 出处：[用 Docker 安装](https://www.elastic.co/docs/deploy-manage/deploy/self-managed/install-elasticsearch-with-docker)、[数据流的生命周期](https://www.elastic.co/docs/manage-data/lifecycle/data-stream)、[多久换一个索引](https://github.com/elastic/elasticsearch/blob/v9.5.6/server/src/main/java/org/elasticsearch/action/admin/indices/rollover/RolloverConfiguration.java)。

### 采集器 0.165.0（`collector`、`log-agent`，分组 `monitoring`）

- 配置：OpenTelemetry Collector 跑两份。`collector` 收各服务报来的链路和 `log-agent` 送来的日志，上报要带令牌 `MW_OTLP_TOKEN`；它去掉日志正文和名单以外的字段，链路交给 Jaeger，日志存进 Elasticsearch，另外每分钟量一次 OpenBao、Keycloak 与 RustFS 的证书还剩多久。`log-agent` 读 `${MW_DATA_ROOT}/service-logs/` 里各服务写的 JSON 日志。
- 服务那边怎么接进来，见[服务的编排](../services/README.md)的“带上监控”。留得下哪些字段、为什么，见 [ops/observability](../../observability/README.md)：主体配置与那边是同一份，`*.local.yaml` 里是这套编排自己的几项。
- 判健康：镜像里只有程序自己，编排里写不了健康检查，`up` 与 `status` 借 `jaeger` 容器问它们的就绪端点。
- 出处：[配置](https://opentelemetry.io/docs/collector/configuration/)、[令牌](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/v0.165.0/extension/bearertokenauthextension)、[读日志文件](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/v0.165.0/receiver/filelogreceiver)、[量证书](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/v0.165.0/receiver/tlscheckreceiver)。

### Jaeger 2.23.0（`jaeger`，分组 `monitoring`）

- 配置：链路只留 24 小时，存在自己的数据目录里。网页界面是 `http://<主机>:<MW_JAEGER_PORT>`，**没有登录**，看得到每次调用经过哪些服务、花了多久，只给管理员在内网打开。
- 判健康：查服务列表的接口有应答。
- 出处：[源码](https://github.com/jaegertracing/jaeger/tree/v2.23.0/cmd/jaeger)、[Badger 存储](https://www.jaegertracing.io/docs/2.23/storage/badger/)。

### Prometheus 3.16.0（`prometheus`、`prometheus-agent`，开着分组 `monitoring` 又登记过证书代理才起）

- 配置：每 15 秒抓一次 9 个服务、采集器和证书剩余时间，开了分组 `ai` 的还抓模型网关，开了 `engine` 的还抓 RAG 引擎。指标留 7 天、最多 2 GB。它没有登录，所以不发布端口，在 Grafana 里看。
- 抓服务的管理端点，两样都要：客户端证书，由 `prometheus-agent` 从 OpenBao 取，24 小时一张，自己续；运维令牌 `MW_ACTUATOR_TOKEN`，服务从 Nacos 拿到同一个来核对。
- 抓 RAG 引擎也要两样：同一张客户端证书，和拿 `MW_KEYCLOAK_PROMETHEUS_SECRET` 向 Keycloak 现取的令牌。
- 目标写死成容器名，所以只抓得到同一台机器上、叠了 `compose.monitoring.yaml` 的服务与引擎。
- 判健康：`GET /-/ready`。
- 出处：[配置](https://github.com/prometheus/prometheus/blob/v3.16.0/docs/configuration/configuration.md)、[存储](https://prometheus.io/docs/prometheus/latest/storage/)。

### Grafana 13.3.1（`grafana`，分组 `monitoring`）

- 配置：日志、链路、指标都从这里看。打开 `http://<主机>:<MW_GRAFANA_PORT>`，账号 `admin`，口令是 `MW_GRAFANA_PASSWORD`。看板“个人 Java 微服务总览”、三个数据源和告警规则都由文件带进去，在网页上改不了；自己另加的看板存在 `grafana/data` 里。不联网装插件，不上报使用统计。
- 告警只在它的 Alerting 页面看得到，**不会通知谁**；要通知到人，自己在那里加联系点。9 个服务没有都起来、开了 `engine` 却没起引擎，或者没叠 `compose.monitoring.yaml` 的时候，“采集目标不可达”会一直响。
- 判健康：`GET /api/health`，连不上自己的库就不算健康。
- 出处：[用 Docker 配置](https://grafana.com/docs/grafana/latest/setup-grafana/configure-docker/)、[由文件带配置](https://grafana.com/docs/grafana/latest/administration/provisioning/)、[源码](https://github.com/grafana/grafana/tree/v13.3.1)。

### Kibana 9.5.6（`kibana`，分组 `kibana`）

- 配置：Elasticsearch 的网页界面，要和 `monitoring` 一起开，用 `elastic` 登录，走明文 HTTP。口令与加密密钥用镜像不认识的环境变量名给，由 `prepare` 放好的配置文件引用：镜像会把它认识的都转成命令行参数，这台机器上谁都看得到。不向厂商上报使用统计。
- 判健康：`GET /api/status`。
- 出处：[用 Docker 安装](https://www.elastic.co/docs/deploy-manage/deploy/self-managed/install-kibana-with-docker)、[加密密钥](https://www.elastic.co/docs/deploy-manage/security/secure-saved-objects)。

### LiteLLM 1.108.4（`litellm`、`litellm-init`，分组 `ai`）

- 配置：模型网关，走明文 HTTP。ai-agent、rag 与 RAG 引擎调千问、DeepSeek 都经过它，各用各的访问密钥；上游的密钥只有它有，加密存在它自己的库里。Google 的模型不经过它，由 ai-agent 直连。每次调用只记一行不带内容的日志，做法见 [ops/ai-gateway](../../ai-gateway/README.md)。
- 上游的密钥：由你填进 `.env` 的 `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY`，可以装好以后再填。没填的，那一家的模型先不登记，填好再 `up` 一次就补上，服务不用重启。登记过以后再清空，网关照用原来的；要停用一家，清空以后还要到网页界面上删掉它的模型与凭据。
- 初始化：`litellm-init` 登记上游凭据、五个模型（`deepseek-v4-flash`、`qwen-plus`、`qwen3.7-plus-2026-05-26`、`qwen3-rerank`、`text-embedding-v4`）与五把访问密钥。已有的不动：在网页界面上换过的上游密钥、改过的模型参数与限额，重跑不会盖掉；`.env` 里的改了，才把改了的那一项写进去。模型的名字别改，服务按名字调它：改了的，`up` 会提醒，`check` 算没过。
- 网页界面：打开 `http://<主机>:<MW_LITELLM_PORT>/ui`，账号是 `admin`，口令是 `MW_LITELLM_UI_PASSWORD`。
- `check` 真的调模型，每次会产生很少的一点上游费用。
- 同一台机器上的第二个环境共用这一套：访问密钥相同，每分钟的次数也合在一起算。
- 判健康：`GET /health/readiness`，连不上自己的库就不算健康；不看上游。第一次启动要先建表，慢一些。
- 出处：[部署](https://docs.litellm.ai/docs/proxy/deploy)、[访问密钥](https://docs.litellm.ai/docs/proxy/virtual_keys)、[源码](https://github.com/BerriAI/litellm/tree/v1.108.4)。

## 日常操作

### 换 IP 或端口

要动哪几处、哪些自动跟着变、哪些得自己改，见[装好以后要调整什么](README.adjust.md)的“换 IP、端口或域名”；分步装的逐条命令见[命令行工具与参数文件](README.tooling.md)的“换地址或端口”。

OpenBao 的监听证书不用换：它由主环境的 PKI 签，名字是 `openbao.<主环境>.internal` 与 `spiffe://<主环境>/openbao`，没有机器的地址。按新地址重签的只有四张引导证书（Keycloak、OpenBao、RustFS、管理后台），`up` 时由 `tls-init` 做；引导 CA 不变，各服务不用换信任。

### 换口令

先看口令存在哪里。前五个账号的口令在第一次初始化时写进了数据里，只改 `.env` 不会改到它们，必须先在中间件里改：

| 口令 | 做法 |
|---|---|
| PostgreSQL 超级用户 | `docker compose exec postgres psql -U postgres`，执行 `\password postgres`；再改 `.env`，`up` |
| Nacos 管理员 | 在控制台里改；再改 `.env`，`up`，由 `nacos-init` 核对能登录 |
| RocketMQ 管理员 | 执行下面的命令；再改 `.env`，`up`，由 `rocketmq-init` 核对能登录 |
| Neo4j | `docker compose exec neo4j cypher-shell -d system`，按提示登录后执行 `ALTER CURRENT USER SET PASSWORD FROM '<旧口令>' TO '<新口令>';`；再改 `.env`，`up`。开着 `engine` 的，接着每个环境 `env-file`、`service-env`，再到服务那边跑一次 `up`，引擎会重建 |
| Grafana 的 `admin` | `docker compose exec grafana grafana cli admin reset-admin-password --password-from-stdin`，输入新口令后回车；再改 `.env`，`up`，`check` 用它登录 |
| Elasticsearch 的 `elastic` | 改 `.env`，`up`。在 Kibana 里改过它的，从那以后以改过的为准：先在 Kibana 里换，再把 `.env` 写成一样的 |
| RustFS 的两个账号、日志库的只写与只读账号、Kibana 连日志库的账号 | 改 `.env`，`up`，由各自的初始化任务改过去。换了 `MW_RUSTFS_APP_PASSWORD`，还要在后台“文件存储”里替换凭据 |
| `MW_KIBANA_ENCRYPTION_SECRET` | 改 `.env`，`up`。Kibana 要重新登录，存在它里面的连接凭据要重填 |
| 模型网关的五把访问密钥：`MW_LITELLM_AGENT_SECRET`（ai-agent）、`MW_LITELLM_RAG_VECTOR_SECRET`（rag）、`MW_LITELLM_RAG_ENGINE_SECRET`（RAG 引擎）、`MW_LITELLM_CATALOG_SECRET`（ai）、`MW_LITELLM_METRICS_SECRET`（抓指标的） | 改 `.env`，`up`，旧的当场作废；接着每个环境 `env-file`、`service-env`，重启括号里用它的那个 |
| 模型网关的 `MW_LITELLM_MASTER_SECRET`、`MW_LITELLM_UI_PASSWORD` | 改 `.env`，`up` |
| 往采集器上报的令牌 `MW_OTLP_TOKEN` | 改 `.env`，`up`；接着每个环境 `env-file`、`service-env`，再对带着监控的服务跑一次 `up`。没做完的那一会儿报不进链路，日志不受影响 |
| 抓指标用的运维令牌 `MW_ACTUATOR_TOKEN` | 改 `.env`，`up`；接着每个环境 `env-file`，渲染并发布 `DEFAULT_GROUP`，服务不用重启。没发布完的那一会儿抓不到指标 |
| 抓 RAG 引擎的指标用的 `MW_KEYCLOAK_PROMETHEUS_SECRET` | 改 `.env`，`up`；接着每个环境 `env-file`、Keycloak 的 `apply_env.py`，几步连着做。没做完的那一会儿抓不到引擎的指标 |
| `MW_LITELLM_SALT_SECRET` | 平时别换：存在库里的上游密钥用它加密，换了就解不开。非换不可就重来一遍：`docker compose stop litellm`，用 `docker compose exec postgres psql -U postgres` 执行 `DROP DATABASE litellm;`，再改 `.env`，`up`，由 `litellm-init` 重新登记；网页界面上改过的和用量记录都没有了 |
| Keycloak、OpenBao、模型网关的库口令 | 改 `.env`，`up`；`postgres-init` 把新口令写到角色上 |
| Redis 口令、Nacos 令牌与服务端身份 | 改 `.env`，`up` |

RocketMQ 管理员的口令用旧凭据改。看到 `update user to … success` 才算成功，然后马上改 `.env` 并 `up`，因为 broker 内部调用用的也是这个口令：

```bash
docker compose exec rocketmq-broker bash -c '
  . /fleet-init/rocketmq/lib.sh
  read -rsp "新口令：" password && echo
  mqadmin updateUser -b "127.0.0.1:$ROCKETMQ_BROKER_PORT" -u "$ROCKETMQ_ADMIN_USERNAME" "--password=$password"'
```

Redis 与 Nacos 管理员的口令也写在各环境的参数文件里，改完再运行一次 `env-file`；Redis 的还要重新发布 Nacos 配置并重启服务。这一节的步骤是照官方文档与源码写的，还没有实跑过。

Keycloak 引导客户端的密钥（`MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET`）也只在空库里建一次，要先在 Keycloak 里换、再改 `.env`，步骤见 [TLS 与身份](README.identity.md) 的“换私有值”。

### 灰度消费组

收消息的服务起、停灰度实例时要看积压、设起点，先后顺序见 [灰度规范](../../../docs/ai-coding/CANARY_SPEC.md)「消息」，这里只给命令。现在收消息的只有 message：正常消费组是 `<环境名>-message-user-account-created`，灰度消费组后面多一个 `-canary-gray`，主题是 `<环境名>-user-account-created`；`python3 ops/scripts/provision_env.py names --env <环境名>` 会列出全名。

看积压。末行 `Consume Diff Total: 0` 才是处理完了；不要加 `-t <主题>`，加了就看不到重投用的 `%RETRY%` 主题：

```bash
docker compose exec rocketmq-broker bash -c '
  . /fleet-init/rocketmq/lib.sh
  mqadmin consumerProgress -g "<消费组>"'
```

把灰度消费组的起点设到最新。只在 message 不在 `GITHUB_CANARY_SERVICES` 里、灰度实例也没在跑的时候做，否则会跳过还没处理的消息。每个队列列出一行位点才算设上：

```bash
docker compose exec rocketmq-broker bash -c '
  . /fleet-init/rocketmq/lib.sh
  mqadmin resetOffsetByTime -g "<灰度消费组>" -t "<主题>" -s now'
```

看死信有多少条：重投到头也没处理成的消息都在这里，正常实例已经跳过它们，不会再有人处理。报 `No topic route info` 就是一条都没有过；有这个主题时，各队列的 Max Offset 加起来就是累计条数。起灰度实例之前记一次，停之前再看，多出来的要查明原因、人工补上：

```bash
docker compose exec rocketmq-broker bash -c '
  . /fleet-init/rocketmq/lib.sh
  mqadmin topicStatus -t "%DLQ%<灰度消费组>"'
```

灰度消费组由 `provision` 和别的消费组一起建。utils 2.7.0 之前置备的环境没有它，重跑一次 `python3 bootstrap.py provision --env <环境名>` 就会补上。换了灰度标签也要重跑：组名里的标签取自 `fleet_provision.py` 的 `CANARY_TAG`，与 `canary.yaml` 的 `tag` 一起改。

### 停用与重来

`python3 bootstrap.py down` 只停容器，不删数据。服务叠了 `compose.monitoring.yaml` 的，接在中间件的网络里，要先停服务，不然那个网络删不掉。要从头再来，`down` 之后删掉 `MW_DATA_ROOT` 指的目录再 `up`；删掉的数据找不回来，删之前核对路径。

### 升级镜像

在仓库里改 `compose.yaml` 的版本号，运行 `python3 lock_images.py` 更新摘要与 `images.lock`，跑过测试并提交，再到目标机器上换目录、`up`。同一个镜像在几个服务里用到时要一起改。PostgreSQL 换大版本时数据目录不能直接用，按官方的升级办法另做。

### 搬数据

新机器先走完「从零到可用」的第 1 到 4 步，赶在 9 个服务第一次启动之前搬：它们启动时会自己建表，之后就不能往里还原了。库名与角色名用 `ops/scripts/provision_env.py names --env <环境名>` 查。

| 中间件 | 做法 |
|---|---|
| PostgreSQL | 旧机器上逐库 `pg_dump -Fc`；新机器上 `pg_restore --no-owner --role=<角色> -d <库>`，要求目标库还是空的（[pg_restore](https://www.postgresql.org/docs/18/app-pgrestore.html)）。两边大版本与 CPU 架构都相同时，也可以两边都停机，把整个数据目录拷过去（[文件级备份](https://www.postgresql.org/docs/18/backup-file.html)），`.env` 里的超级用户口令写旧机器的。搬 ai 的库时，环境参数文件的 `GITHUB_AI_STORAGE_ENCRYPTION_KEY` 也要写旧环境的，不然存在里面的存储凭据解不开 |
| Redis | 一般不搬：里面是会话、限流计数和锁，切换后用户重新登录即可。一定要搬时，旧实例如果只有 RDB，先在旧实例上 `CONFIG SET appendonly yes`，等 `INFO persistence` 显示 AOF 重写完成并且成功，再停机拷目录；直接拿 RDB 给开了 AOF 的实例用会丢数据 |
| Nacos | 不搬：配置由仓库模板重新渲染、发布，账号由 `nacos-init` 与 `provision` 重建 |
| RocketMQ | 不搬：先停发送方，等消费完再切；主题与账号由 `provision` 重建 |
| Seata | 不搬：切换前确认没有进行中的全局事务 |
| Qdrant | 逐个集合建快照、下载，在新机器上用 `POST /collections/<集合>/snapshots/upload?priority=snapshot` 上传；新机器的版本要与旧的同一个小版本，或者只高一个小版本（[快照](https://qdrant.tech/documentation/concepts/snapshots/)） |
| Neo4j | 两边版本相同时，都停掉，把 `neo4j/data` 整个拷过去；账号也在里面，`.env` 里的口令写旧机器的。要换版本就用官方的[导出与导入](https://neo4j.com/docs/operations-manual/5/backup-restore/offline-backup/) |
| RustFS | 都停掉，把 `rustfs/data` 整个拷过去，桶与账号都在里面。应用账号的口令会改成新机器 `.env` 里的，要在后台“文件存储”里替换凭据；想沿用旧的，就先把旧口令写进新机器的 `.env`。地址变了的，登记过的接口地址也要改，见[装好以后要调整什么](README.adjust.md)的“换 IP、端口或域名” |
| Elasticsearch、Kibana、Jaeger、Prometheus | 不搬：里面是运行日志、链路与指标，过期就删 |
| Grafana | 不搬：看板、数据源与告警规则都由文件带进去。自己另加过看板的，先在网页上导出，到新机器上再导入 |
| LiteLLM | 一般不搬：模型、上游凭据与访问密钥由 `litellm-init` 照新机器的 `.env` 登记。要带走用量记录和网页界面上改过的，就停掉 `litellm`，把库 `litellm` 删掉重建成空的，照 PostgreSQL 那一行还原，再 `up`；`.env` 的 `MW_LITELLM_SALT_SECRET` 写旧机器的，数据根的 `litellm/init` 也拷过来 |
| Keycloak、OpenBao | 数据在 PostgreSQL 的 `keycloak`、`openbao` 两个库里，但新机器第一次 `up` 时已经建了表，不能直接还原。OpenBao 的库是加密的，必须连同封印密钥一起搬；登记过的证书代理凭据在数据根的 `agents/`，也跟着搬 |

目录拷过来以后属主不用管，`prepare` 看到不对会整棵改过来。

Keycloak 与 OpenBao 要赶在新机器第一次 `up` 之前搬，已经 `up` 过的先清掉这两个库与两个目录，步骤见 [TLS 与身份](README.identity.md) 的“搬迁与恢复”。数据根的 `tls/` 与 `openbao/` 不归 `prepare` 管，要连同数字属主与权限一起搬。

## NAS 与 Linux 的差别

| 项 | linux | nas |
|---|---|---|
| 调 Docker | `docker` | `sudo -n docker`：登录账号不在 docker 组里，免密 sudo 只放行 docker |
| 数据根 | 缺省 `/srv/fleet-mw` | 没有缺省，各家的卷路径不同，`init` 时用 `--data-root` 给 |
| 端口 | 组件的标准端口 | Nacos 控制台、Keycloak、OpenBao、RocketMQ 控制台、RustFS 挪到 18000 段，LiteLLM、采集器、Grafana 挪到 14000、14318、13000，免得和 NAS 自己的界面撞；与现网相同 |
| 内存 | 较宽 | 较紧，参考现网 |
| `up` 的等待上限 | 600 秒 | 1200 秒：机械盘上几个 JVM 一起启动很慢 |
| 镜像 | 直接拉 | 可能连不上镜像仓库，用 `images save`、`images load` |
| 绑进容器的文件 | 按普通的 Unix 权限 | 只认主组，附加组不生效 |

最后一条是对两种主机都用同一种做法的原因：只绑目录、不绑单个文件；配置由 `prepare` 以 root 渲染，再改成运行用户的属主。

## 与 NAS 现网对照

按 2026-12-25 对现网的一次只读盘点写（从 `neo4j` 往后是 2026-12-30 盘点的），“这里”指用 nas 样例起的这份编排。盘点只看结构与键名，没有看值；镜像自带的环境变量不列。

| 服务（现网容器） | 镜像 | 宿主端口→容器端口 | 内存上限 | 健康检查 |
|---|---|---|---|---|
| `postgres`（`orb-postgres`） | 一致：官方 `postgres`，大版本 18 | 一致：5432→5432。现网只绑一个指定地址，这里由 `MW_BIND_ADDRESS` 定 | 一致：1024m。现网另限 CPU 与进程数，这里没有 | 一致：`pg_isready` |
| `redis`（`orb-redis`） | 不同：现网 `redis/redis-stack:7.4.0-v8`，这里 `redis:7.4.7`。Redis 本身都是 7.4.7，少了四个模块与 RedisInsight 网页 | 6379→6379 一致。现网还有 16379→8001（RedisInsight） | 现网不限，这里 512m | 现网没有 |
| `nacos`（`orb-nacos`） | 一致：`nacos/nacos-server:v3.3.0` | 8848、9848、18080→8080 一致。现网还发布 9849，那是集群节点之间用的，单机用不到 | 现网不限，这里 1280m | 现网没有 |
| `rocketmq-namesrv`（`orb-rocketmq-namesrv`） | 一致：`apache/rocketmq:5.5.0` | 一致：9876→9876 | 一致：512m | 现网没有 |
| `rocketmq-broker`（`orb-rocketmq-broker`） | 一致：同上 | 一致：10911→10911 | 一致：1536m | 现网没有 |
| `seata`（`orb-seata`） | 一致：`apache/seata-server:2.7.0` | 7091→7091 一致。现网还映射 8091，但 2.7.0 只听一个端口，那个口连不上 | 现网不限，这里 768m | 现网没有 |
| `keycloak`（`orb-keycloak`） | 版本一致：26.8.2。现网是自己构建的 optimized 镜像，这里缺省用官方镜像，要换就填 `MW_KEYCLOAK_IMAGE` | 一致：18443→8443 | 一致：1280m | 两边都有 |
| `openbao`（`orb-openbao`） | 一致：`openbao/openbao:2.7.4`（盘点时两边都是 2.7.3，之后一起升的） | 18200→8200 一致。现网还有 18210→8210，是给浏览器用的网页界面 | 一致：512m | 两边都有 |
| `qdrant`（`orb-qdrant`） | 一致：`qdrant/qdrant:v1.20.0` | 6333→6333 一致。现网还发布 6334（gRPC），共享地址表里只用 HTTP 端口 | 现网不限，这里 1024m | 现网没有 |
| `rocketmq-dashboard`（`orb-rocketmq-dashboard`） | 一致：`apacherocketmq/rocketmq-dashboard:2.1.0` | 一致：18082→8082 | 一致：768m | 现网没有 |
| `neo4j`（`orb-neo4j`） | 一致：`neo4j:5.26.33-community` | 一致：7474、7687 | 一致：2048m。现网另限 CPU 与进程数，这里没有 | 两边都有 |
| `rustfs`（`orb-rustfs`） | 一致：`rustfs/rustfs:1.0.7` | 一致：18900→9000 | 一致：512m | 两边都有 |
| `elasticsearch`（`orb-elasticsearch`） | 版本一致：9.5.6 | 9200→9200 一致。现网还发布 9300，那是集群节点之间用的，单机用不到 | 一致：2048m，堆 1 GB | 两边都有 |
| `collector`（`orb-otel-collector`） | 一致：`otel/opentelemetry-collector-contrib:0.165.0` | 14318→4318 一致。现网还有一个口收 Conductor 的日志 | 一致：384m。现网另限 CPU，这里没有 | 现网没有 |
| `jaeger`（`orb-jaeger`） | 一致：`jaegertracing/jaeger:2.23.0` | 一致：16686→16686 | 一致：1536m。现网另限 CPU，这里没有 | 现网没有 |
| `prometheus`（`orb-prometheus`） | 一致：`prom/prometheus:v3.16.0` | 一致：都不发布 | 一致：768m。现网另限 CPU，这里没有 | 现网没有 |
| `grafana`（`orb-grafana`） | 一致：`grafana/grafana:13.3.1` | 一致：13000→3000 | 现网 512m，这里 768m：演练里刚装好、还没人看，就用到 353–487 MiB。现网另限 CPU，这里没有 | 现网没有 |
| `kibana`（`orb-kibana`，平时停着） | 版本一致：9.5.6 | 一致：5601→5601 | 一致：2048m | 现网没有 |
| `litellm`（`orb-litellm`） | 一致：`ghcr.io/berriai/litellm-non_root:v1.108.4` | 一致：14000→4000 | 一致：1536m。现网另限 CPU，这里没有 | 两边都有 |

| 服务 | 容器内挂载点 | 环境变量键 |
|---|---|---|
| `postgres` | 一致：`/var/lib/postgresql` | 两边都有 `POSTGRES_USER`、`POSTGRES_DB`、`POSTGRES_PASSWORD`、`POSTGRES_INITDB_ARGS`、`TZ`。只在现网：`POSTGRES_HOST_AUTH_METHOD`，以及 7 个业务库口令 `FLEET_PG_*_PASSWORD`（这里业务库由 `provision` 建，口令不进这个容器） |
| `redis` | `/data` 一致。这里多 `/usr/local/etc/redis`（只读，渲染好的配置） | 只在现网：`REDIS_ARGS` 与四个模块的 `REDISEARCH_ARGS`、`REDISJSON_ARGS`、`REDISTIMESERIES_ARGS`、`REDISBLOOM_ARGS`。只在这里：`REDISCLI_AUTH`、`TZ` |
| `nacos` | 一致：`/home/nacos/data` | 两边都有 `MODE`、`NACOS_AUTH_ENABLE`、`NACOS_AUTH_TOKEN`、`NACOS_AUTH_IDENTITY_KEY`、`NACOS_AUTH_IDENTITY_VALUE`、`JVM_XMS`、`JVM_XMX`、`JVM_XMN`。只在这里：`TZ` |
| `rocketmq-namesrv` | 一致：`/home/rocketmq/logs` | 两边都有 `HEAP_OPTS`、`TZ`。只在现网：`JAVA_OPT_EXT` |
| `rocketmq-broker` | `/home/rocketmq/config`（只读）、`/home/rocketmq/logs`、`/home/rocketmq/store` 一致。这里多 `/fleet-init/rocketmq`（只读，`provision` 用的脚本） | 两边都有 `HEAP_OPTS`、`TZ`。只在现网：`JAVA_OPT_EXT`。只在这里：`NAMESRV_ADDR`、`ROCKETMQ_ADMIN_USERNAME`、`ROCKETMQ_ADMIN_PASSWORD`、`ROCKETMQ_BROKER_PORT`、`ROCKETMQ_ADVERTISE_HOST` |
| `seata` | 不同：现网挂 `/seata-server/config`（只读，观测用的配置），会话不落到容器外；这里挂 `/seata-server/sessionStore` 与 `/fleet-init/seata`（只读） | 两边都有 `SEATA_IP`、`JVM_XMS`、`JVM_XMX`、`TZ`。只在这里：`SEATA_PORT`、`SEATA_STORE_FILE_DIR`、`JVM_MaxDirectMemorySize` |
| `keycloak` | 一致：`/opt/keycloak/conf/tls`（只读） | 两边都有 `KC_DB_URL_HOST`、`KC_DB_URL_DATABASE`、`KC_DB_USERNAME`、`KC_DB_PASSWORD`、`KC_DB_POOL_MAX_SIZE`、`KC_HOSTNAME`、`KC_HTTP_ENABLED`、`KC_HTTPS_CERTIFICATE_FILE`、`KC_HTTPS_CERTIFICATE_KEY_FILE`、`KC_HTTP_MANAGEMENT_SCHEME`、`TZ`。只在现网：`KC_HOSTNAME_BACKCHANNEL_DYNAMIC`。只在这里：`KC_DB`、`KC_HEALTH_ENABLED`（两个都是构建选项，现网在构建镜像时给）、`KC_BOOTSTRAP_ADMIN_CLIENT_ID`、`KC_BOOTSTRAP_ADMIN_CLIENT_SECRET` |
| `openbao` | `/openbao/audit` 与只读的 `/openbao/config`、`/openbao/plugins`、`/openbao/seal`、`/openbao/tls` 一致。只在现网：只读的 `/openbao/tls-ui`（给浏览器的证书） | 两边都有 `BAO_ADDR`、`BAO_CACERT`、`BAO_TLS_SERVER_NAME`、`BAO_PG_CONNECTION_URL`、`SKIP_CHOWN`、`TZ`。只在这里：`PGPASSWORD`（库口令单独给，不进连接串） |
| `qdrant` | 一致：`/qdrant/storage` | 两边都有 `TZ`。只在这里：`QDRANT__TELEMETRY_DISABLED` |
| `rocketmq-dashboard` | `/data` 一致。`/tmp` 在现网是匿名卷，这里是内存盘 | 两边都有 `JAVA_OPTS`、`TZ`。只在这里：七个 `ROCKETMQ_CONFIG_*` |
| `neo4j` | `/data`、`/logs` 一致。这里多 `/fleet-init/neo4j`（只读，核对用的脚本） | 两边都有 `NEO4J_AUTH`、`NEO4J_PLUGINS`、两个 APOC 名单、三个内存设置、两个对外地址。只在现网：`NEO4J_server_default__listen__address`。只在这里：`NEO4J_dbms_usage__report_enabled`、`TZ` |
| `rustfs` | 一致：`/data`、`/opt/tls`（只读） | 两边都有 `RUSTFS_ACCESS_KEY`、`RUSTFS_SECRET_KEY`、`RUSTFS_TLS_PATH`、`RUSTFS_CONSOLE_ENABLE`、`RUSTFS_OBS_LOG_DIRECTORY`。只在这里：`RUSTFS_TLS_RELOAD_ENABLE`、`TZ` |
| `elasticsearch` | 一致：`/usr/share/elasticsearch/data` | 两边都有 `discovery.type`、`node.name`、`bootstrap.memory_lock`、`node.store.allow_mmap`、四个 `xpack.security.*`、`ELASTIC_PASSWORD`、`ES_JAVA_OPTS`。只在现网：`cluster.name`。只在这里：`TZ` |
| `collector` | 不同：现网的配置在 `/etc/fleet`（只读），另挂 Conductor 的日志；这里是 `/etc/otelcol` 与 `/run/secrets`（都只读） | 只在这里：`GITHUB_ES_URL`、`LOG_WRITER`、`LOG_WRITER_PASSWORD`、三个 `CERT_*_ADDR`、`MW_PROFILES`、`FLEET_OTLP_TOKEN`、`FLEET_CONFIG_REVISION`、`TZ` |
| `jaeger` | `/tmp` 一致，链路存在里面。配置在现网是 `/etc/fleet`，这里是 `/etc/jaeger/config`（都只读） | 两边都有 `GOMEMLIMIT`。只在这里：`FLEET_CONFIG_REVISION`、`TZ` |
| `prometheus` | `/prometheus`、`/etc/prometheus/certs`（只读）一致。配置在现网是 `/etc/fleet`，这里是 `/etc/prometheus/config` 与 `/run/secrets`（都只读） | 只在这里：`TZ` |
| `grafana` | `/var/lib/grafana` 与内存盘 `/tmp` 一致。配置在现网是 `/etc/fleet`，这里是 `/etc/fleet/provisioning` 与 `/etc/fleet/dashboards`（都只读） | 两边都有 `GF_PATHS_PROVISIONING`、`GF_SECURITY_ADMIN_PASSWORD`、`GF_USERS_ALLOW_SIGN_UP`、`GF_AUTH_ANONYMOUS_ENABLED`、两个 `GF_ANALYTICS_*`、`GF_FEATURE_TOGGLES_ENABLE`。只在这里：`GF_SERVER_ROOT_URL`、`GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES`、`GF_PLUGINS_PREINSTALL_DISABLED`、`GITHUB_ES_URL`、`LOG_READER`、`LOG_READER_PASSWORD`、`FLEET_CONFIG_REVISION`、`TZ` |
| `kibana` | `/usr/share/kibana/data` 一致。这里多 `/fleet-config`（只读，渲染好的配置） | 两边都有 `ELASTICSEARCH_HOSTS`、`ELASTICSEARCH_USERNAME`、`NODE_OPTIONS`、`SERVER_HOST`。只在现网：`ELASTICSEARCH_PASSWORD`、`I18N_LOCALE`。只在这里：两个 `FLEET_KIBANA_*`、`I18N_DEFAULTLOCALE`、`SERVER_PUBLICBASEURL`、`SERVER_SHUTDOWNTIMEOUT`、`TELEMETRY_OPTIN`、`NEWSFEED_ENABLED`、`TZ` |
| `litellm` | 不同：现网没有挂目录；这里挂 `/etc/litellm`（只读，`prepare` 放好的配置与日志器） | 两边都有 `DATABASE_URL`、`LITELLM_MASTER_KEY`、`LITELLM_SALT_KEY`、`UI_USERNAME`、`UI_PASSWORD`、`LITELLM_MODE`、`LITELLM_LOG`、`LITELLM_LOCAL_MODEL_COST_MAP`、`LITELLM_TELEMETRY_DISABLED`、`CHECKPOINT_DISABLE`、三个 `LITELLM_OTEL_*`、`OTEL_SERVICE_NAME`、`OTEL_ENVIRONMENT_NAME`、`OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT`。只在现网：`OTEL_EXPORTER`、`OTEL_PROPAGATORS` 等。只在这里：`TZ` |

其它不同：

- 现网容器名固定为 `orb-*`，数据多在命名卷里；这里不写死容器名，数据都是 `MW_DATA_ROOT` 下的目录。
- 现网 Redis、Nacos、Seata、Qdrant 的重启策略是 `always`，这里一律 `unless-stopped`。
- 现网 `orb-rocketmq-prepare` 准备数据卷，这里并进 `prepare`；现网 `orb-rocketmq-init` 写入主题、账号和授权，这里由 `provision` 做，`rocketmq-init` 只核对。
- 现网 Nacos 里有一个给 Seata 服务端用的账号（`seata-server`，只对 public 命名空间的 `SEATA_GROUP` 读写）；这里 Seata 不连 Nacos，没有这个账号。
- 现网 OpenBao 的库名带环境名，这里固定叫 `openbao`；续签监听证书的 `orb-openbao-agent` 一直在，这里的 `openbao-agent` 登记过才起。
- 现网的运行日志写进一个普通索引，没有保留期；这里是带保留期的数据流，另有一个只写、一个只读的账号。
- 现网的监控由 [ops/observability](../../observability/README.md) 那一套来，服务跑在别的机器上：抓取目标写的是那台机器的地址，日志由那边的采集进程送过来。这里的服务在同一台机器上，抓取目标写容器名，日志由 `log-agent` 读。替 Prometheus 取证书的，现网叫 `orb-prometheus-openbao-agent`，这里叫 `prometheus-agent`。
- 现网 RustFS 的证书是 mkcert 签的，桶与账号由维护者在 Mac 上跑脚本建；这里都由一次性任务做。
- 现网模型网关里的模型与访问密钥是逐个登记的，比这里多几个模型；日志里的服务名是 `orb-litellm`，这里是 `litellm`。
- 现网的 RAG 引擎由 rag 仓库的 `engine/compose.nas.yaml` 起，入口与证书代理的配置事先渲染好、放在那台机器上；这里由[服务的编排](../services/README.md)起，这些配置由引擎镜像自己写出来。

## 可选分组登记表

写进 `.env` 的 `MW_PROFILES` 再 `up`，几个用逗号分隔，`all` 是全部，不用先准备什么。前七个的容器在本目录，最后两个的在[服务的编排](../services/README.md)那边，和 9 个服务一起起。开了以后还要做什么，见[装好以后要调整什么](README.adjust.md)的“加一个可选分组”：

| 分组 | 是什么 | 内存上限 |
|---|---|---|
| `vector` | Qdrant，向量库 | linux 样例 2 GB，nas 样例 1 GB |
| `console` | RocketMQ 的网页控制台 | 0.75 GB |
| `graph` | Neo4j，RAG 的图库 | 2 GB |
| `storage` | RustFS，对象存储 | 0.5 GB |
| `monitoring` | 整套监控：日志库 Elasticsearch、采集器、Jaeger、Prometheus、Grafana | 5.7 GB |
| `kibana` | Elasticsearch 的网页界面，要和 `monitoring` 一起开 | 2 GB |
| `ai` | LiteLLM，模型网关，千问与 DeepSeek 都经过它 | 1.5 GB |
| `engine` | RAG 引擎、它的文字识别（OCR）与入口，要和 `vector`、`graph`、`ai` 一起开。只有 x86_64 的镜像，所以 ARM 的机器写不了 `all` | 3.75 GB |
| `web` | 管理后台，浏览器的 https 入口，登录与接口由它转给网关 | 0.13 GB |

上限不是预留，刚装好时用不到那么多。连 9 个服务一起起，在流水线那种 16 GB、x86_64 的机器上量到的：

| 开着的分组 | 容器一共 | 整台机器 |
|---|---|---|
| `vector`、`graph`、`storage`、`ai`、`engine`、`web` | 10.3–10.7 GB | 约 12 GB |
| `console`、`storage`、`monitoring`、`kibana`、`web` | 13.1 GB | 14.1 GB |

所以 16 GB 的机器别写 `all`，挑用得到的。全开没有在一台机器上量过，照上面两行推算，整台要 17 GB 左右，准备 24 GB 以上的。带上监控，9 个服务自己也多用约 1 GB。这些都是没有人在用时的数，识别大文件、抽图谱时 RAG 引擎与 OCR 还要多用多少没有量过。

核心服务与前七个分组，由 `.github/workflows/middleware-rehearsal.yml` 在全新的机器上从零跑一遍，再跑一遍核对没有变更，图库、对象存储与日志库还各做一次真实读写；监控除了自己报一条日志与一条链路，还真起了一个服务（user），把它的链路、日志与指标都查回来，再停掉日志库与 Jaeger 一会儿，看这时写的日志、报的链路事后一条不少地补进去。模型网关在那里接的是一个假的上游：登记、转发、各把访问密钥的权限都是真的走过的，真的千问与 DeepSeek 没有在流水线里调过，填好密钥以后跑一次 `check` 才知道。

RAG 引擎在 x86_64 的那台机器上，照[服务的编排](../services/README.md)和 rag 一起起一遍：核对只有 rag 进得去，认一张图片里的字，查一次空知识库的图谱，把一个没有引擎时那样的集合照说明补好，再把引擎自己的链路、日志与指标都查回来；重启 Docker 以后再核对一遍。真的用它是在另一个任务里：传一份表格，解析、向量化与图谱都做完，检索命中该命中的那一行，图谱里看得到表格里的设备，对话答得出表格里的那句话。上游同样是假的，真的模型效果怎样看不出来；PDF 与图片没有传过。

管理后台在两台机器上都和网关一起真起一遍：从对外的口打开页面与每个子应用、调一次没登录的接口、走到登录页，用的是一个哪里都解析不到的域名；再另建一个 CA 当正式的，照[装好以后要调整什么](README.adjust.md)换上、拿走各一次，放错了的要在动容器之前停下；重启 Docker 以后再核对一遍。登录在另一个任务里走：一条命令把 9 个服务、RAG 引擎与它一起装好，用第一个管理员登录进去、改掉临时口令，换过端口以后再登录一次；里面的页面没有逐个打开。那个任务断着网也从头装一遍，监控、Kibana 这几组同样在断着网的时候起过、核对过，安装镜像与容器一次都没有往外连过。

现网还有 Conductor（见 [运维说明](../../../docs/conductor-operations.md)）等几个容器，9 个服务的配置里没有连它们的键，所以不在这份编排里，也没有登记。

## 已知边界

- **只能放在内网。** 除 Keycloak、OpenBao、RustFS 与管理后台外都是明文协议。Docker 发布的端口不经过 ufw 这类防火墙的规则（[说明](https://docs.docker.com/engine/network/packet-filtering-firewalls/)），要靠 `MW_BIND_ADDRESS` 只绑内网网卡，或者在 `DOCKER-USER` 链里限制来源（[做法](https://docs.docker.com/engine/network/firewall-iptables/)）。
- **单机，没有副本，也没有自动备份。** RocketMQ 异步刷盘，Redis 每秒落盘一次，断电会丢最近的一小段。备份要另外安排。
- **共用实例上的第二个环境还用不了 OpenBao。** 监听证书由主环境的 PKI 签，别的环境的服务只信自己的身份根，验不过这张证书。这一轮没有解决。
- **桶、日志流和它们的账号只给主环境建，监控只看主环境，RAG 引擎也只认主环境的服务。** 同一台机器上的第二个环境要用对象存储或日志库，得自己另建。
- **监控还看不到这些。** 跑在集群里的服务，只有链路报得进来，日志与指标收不到；灰度实例的指标没有抓；用 Compose 起的服务，链路里没有写版本（日志里有）。
- **日志库停得久了，会缺一段日志。** 它停着的时候服务照常写，采集器攒着、隔几秒再试：五分钟以内回来的，会自己补齐；更久的可能缺一段，原样还在各服务自己的 JSON 日志里（`<数据根>/service-logs/`，留三天）。链路也一样：Jaeger 五分钟以内回来的会自己补齐，更久的缺一段，别处没有留。
- **对外地址只支持主机名与 IPv4。** 主机名要在容器里也解析得到，只写在宿主机 hosts 文件里的不行；公开域名不用，容器里另外指到了这台机器。同一台机器上的容器也用这个地址连中间件，宿主防火墙拦了从容器网桥来的连接就会失败。
- **没有加 SELinux 标签。** 开着强制模式的发行版要自己给数据根与 `init/` 打容器可读写的标签。没有在 rootless Docker 与 Podman 上试过。
- **RocketMQ 收不到停止信号。** 官方启动脚本不把信号转给 Java，`down` 时等 10 秒后被强制结束，下次启动会走一遍恢复。
- **数据所在的分区用到九成，broker 就拒绝写入。** 这是 RocketMQ 的缺省保护，算的是整个分区，不只是它自己的数据。Elasticsearch 也有：用到 90%（大的分区是剩不到 150 GB），新索引放不下去，它变成不健康；用到 95%（剩不到 100 GB），整个写不进去。腾出空间、回到 90% 以下以后自己恢复。
- **建 RocketMQ 账号时，口令会短暂出现在 broker 容器的进程参数里；Neo4j 每次启动时也有一两秒。** 官方工具只收命令行参数；能看到这台机器全部进程的人看得到它。

## 测试

在仓库根目录运行，需要 ruby（解析 YAML）、bash 与 OpenSSL 3（macOS 自带的是 LibreSSL，先装 Homebrew 的 `openssl@3`；一个 openssl 都没有时，用到它的那几份会跳过），不需要 Docker：

```bash
python3 -m unittest discover -s ops/tests
```

- `test_middleware_compose.py`：编排的结构。服务齐全、有健康检查与上限、镜像带摘要、不绑单个文件、不带私有值与地址、两份样例的键与编排对得上。
- `test_middleware_init_scripts.py`：用替身命令跑 `init/` 下的真脚本。第二次执行不改任何东西、出错时停下来说清原因、口令不进输出。SQL 与官方工具的真实行为要靠从零实跑验证。
- `test_middleware_store_scripts.py`：图库、对象存储与日志库的初始化和核对脚本，同样用替身命令：先后的请求、该拒绝的没被拒绝时要报出来、探针用完要删掉。
- `test_middleware_ai_gateway.py`、`test_safe_logger.py`：模型网关的登记与核对脚本，对着一个照 LiteLLM 规则办事的假网关跑，上游是演练用的假模型服务 `fake_model_api.py`；网关日志器只许输出固定的几个字段。
- `test_middleware_monitoring.py`：监控的配置与 `ops/observability` 的原件只差点名的几处，按开着的分组取舍，核对脚本该拦的都拦得住。
- `test_adjustments.py`：加了地址、要人填的键或可选分组，或者安装镜像换了版本号，却没有写进 `README.adjust.md`，在这里报。
- `test_identity_compose.py`、`test_tls_init.py`、`test_openbao_init.py`、`test_openbao_serve.py`：身份那五个服务的编排、初始化脚本与 OpenBao 的启动脚本。证书真用 openssl 签发和校验，`bao` 用替身。
