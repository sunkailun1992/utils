# 命令行工具与参数文件

七条命令，都可以重复执行：已经做好的不动，只补差的。除了明说要交给管道的两处，输出只有名字、状态、键名与路径，没有口令。

| 命令 | 在哪里跑 | 做什么 |
|---|---|---|
| `bootstrap.py` | 服务器上，拷过来的这个目录里 | 生成参数文件，起停与核对中间件，给每个环境建库、建消息账号、建 Nacos 命名空间。只要 Python 3.8 以上与 Docker（带 Compose 插件，2.3.0 以上） |
| [安装镜像](../../installer/README.md) `fleet-installer` | 只装了 Docker 的服务器上 | 与下一行做的事一样，要用的工具都在镜像里 |
| `ops/scripts/fresh_environment.py` | 服务器上的仓库检出里，用 root | 从空机器到“Nacos 里有这个环境的全部配置、各服务的环境变量与身份都备好”，把下面各步串成一条。加上 `--images`，9 个服务也一起起好 |
| `ops/scripts/self_check.py` | 同上 | 每个组件真的用一遍，再列出开着的端口、内存与还要你调整的。上一行的最后一步就是它，也可以单独跑，参数是 `--env`、`--env-file`、`--work-dir` |
| `ops/scripts/provision_env.py` | 仓库检出里 | 只置备一个环境，中间件可以是任意一套；也负责裁出各服务进程的环境变量 |
| `ops/openbao/enroll_service.py` | 仓库检出里，用 root | 给 OpenBao 的证书代理、直接跑在服务器上的服务登记身份，写好它们登录用的凭据。服务跑在集群里时只登记代理 |
| `lock_images.py` | 仓库检出里，能上网 | 升级镜像版本时更新 `compose.yaml` 里的摘要与 `images.lock` |

## 第一次装

只装了 Docker 的服务器用[安装镜像](../../installer/README.md)，一条命令做完，参数与下面的相同。

服务器上有仓库检出时也是一条命令。要有 Docker、Java 17 以上、ruby、terraform 1.14 以上。工作目录在仓库外：

```bash
sudo python3 ops/scripts/fresh_environment.py --env "<环境名>" --host-type linux \
  --advertise-host "<主机>" --work-dir /srv/fleet-work
```

用 root 是为了登记身份：凭据要归容器里的用户。不用 root 也能跑，先建好工作目录并归自己所有（`sudo install -d -m 0700 -o "$(id -un)" /srv/fleet-work`）；登记那步会跳过，之后按 [TLS 与身份](README.identity.md) 的“Terraform 与身份登记”单独做。第一次用哪个用户跑，以后也用哪个：工作目录里的文件归它。

`--advertise-host` 是服务和别的机器访问这台服务器用的主机名或 IPv4 地址，容器里也要连得上，所以不收 `localhost`。服务引导配置里已经写着这个环境的 Nacos 口令时，再加 `--set GITHUB_NACOS_PASSWORD=<那个口令>`（它随仓库公开，写在命令行里没关系），原因见“两份参数文件”。浏览器要用域名打开的，加 `--public-host "<域名>"`：登录页、管理后台与对象存储的地址用它，服务之间照旧用 `--advertise-host`。域名还没解析过来也能先装；直接跑脚本的，这台服务器自己要解析得到它，解析不到会停下来，在 `/etc/hosts` 里指到自己就行，用安装镜像的不用。要开可选分组就加 `--profiles`，写法同下面的 `init`。哪一步失败就停在哪一步，修好后重跑；重跑只要 `--work-dir`，别的参数以 `middleware/.env` 为准，给了又不同会停下。开着 OpenBao 的 Kubernetes 认证时，那几个参数每次还要给，漏了也会停下来说明。

再加上 `--images latest --admin "<登录名>"`，就连 9 个服务、RAG 引擎与管理后台一起起好，并且建第一个管理员；第一次就带上，或者以后重跑时再带都行，怎么写见[安装镜像](../../installer/README.md)的“装”。它们要用 root，不能和 OpenBao 的 Kubernetes 认证一起用。直接跑脚本的，还要告诉它镜像在哪个仓库，例如以后再带：

```bash
sudo FLEET_IMAGE_REGISTRY="ghcr.io/<属主>" python3 ops/scripts/fresh_environment.py --work-dir /srv/fleet-work \
  --images latest --admin "<登录名>"
```

跑完以后工作目录里有这些：

- `middleware/` 是这个目录的副本，日常操作在那里跑 `bootstrap.py`；`data/` 是数据根目录。
- `services/` 是[服务编排](../services/README.md)的副本，`service-env/compose/` 与 `identity/` 是起服务要的环境变量与凭据。
- `tf/` 是 Terraform 状态，`published/` 是最近一次发布的配置，两个都要保留。
- `images.env` 记着 9 个服务、RAG 引擎与管理后台各用哪个镜像，`admin/` 里是第一个管理员的临时口令；给过 `--images`、`--admin` 才有。镜像还没定下就停了的，`images.request` 记着 `--images` 给的是什么，重跑时照它，定下以后自己删掉。

服务器上只放这个目录时：

```bash
python3 bootstrap.py init --host-type linux --advertise-host "<主机>" --env "<环境名>" --data-root /srv/fleet-mw
python3 bootstrap.py up
python3 bootstrap.py env-file --env "<环境名>"
python3 bootstrap.py provision --env "<环境名>"
```

做完这四步，中间件、业务库、消息账号与 Nacos 命名空间都有了，还差 Keycloak 域、OpenBao 策略与 Nacos 配置：在仓库检出里跑“换地址或端口”第 4、5 步的命令，另外把 `FLEET_SECURITY` 分组也渲染、发布一次。其中两条 `apply_env.py` 要读数据根目录，得在这台服务器上跑。

第一次给的 `--env` 是这台机器的主环境，OpenBao 的信任域与身份根跟它走，定了就不再换。

## bootstrap.py

| 子命令 | 说明 |
|---|---|
| `init --host-type {linux,nas} --advertise-host <主机> --env <主环境> [--public-host <域名>] [--data-root <目录>] [--profiles <分组,…>]` | 从 `hosts/<类型>.env.example` 生成 `.env`，私有值随机生成。文件已经在时，参数都可以省，只补样例里新增的键和被清空的私有值；给了参数又与已有的值不同就拒绝，不改。不需要 Docker |
| `up [--timeout 秒] [--skip-identity]` | 先核对参数、备好证书，有一样不对就停下，不动正在跑的；再启动，等到常驻服务全部通过健康检查、一次性任务全部以 0 退出。下载镜像不算在时限里；中途断了会隔一会儿接着拉，三次都不成才停。改了 `.env` 以后也是跑它，配置变了的容器会重建。该登记还没登记的证书代理，最后会点名并说少了什么：没有 `openbao` 的，OpenBao 的监听证书只在这时续签，每周至少跑一次；没有 `prometheus` 的，Prometheus 不会起；没有 `rag-engine` 的，RAG 引擎的入口没有证书，rag 连不上它。登记过的代理缺省都带上；它们的凭据失效、要重新登记时，先加 `--skip-identity` 把别的起来 |
| `status [--json]` | 每个服务的状态、实际镜像与 `images.lock` 是否一致、与 Docker 主机的时钟差；还没登记的证书代理也点名，只提醒，不算问题。只读 |
| `check` | 给数据库、Redis、消息队列各做一次真实的写、读、删，开了向量库、图库、对象存储、日志库的也是，开了控制台的登录进去看一眼；用过的探针当场删掉，只有消息队列留着一个专用的主题 `fleet-check`。开了监控的，再给采集器报一条日志与一条链路、查回来，看 Prometheus 与 Grafana 的三个数据源通不通，最后说 9 个服务里几个抓得到指标、几个最近一小时有日志进库，开了 `engine` 的还说 RAG 引擎抓不抓得到（只说出来，不算没过）；开了模型网关的，把登记了的模型各真调一次，会花很少的一点上游费用，还没填密钥的只列出来，不算没过。再确认越权的、口令不对的都被拒绝。Nacos、Keycloak 与 OpenBao 不在里面：装的时候每一步都真的写过、读回过。要先 `up` |
| `env-file --env <环境> [--out <文件>] [--set 键=值]` | 生成或刷新一个环境的参数文件，缺省 `env/<环境>.env`。不需要 Docker |
| `provision --env <环境> [--env-file <文件>] [--dry-run]` | 建库与角色、RocketMQ 主题与账号、Nacos 命名空间与应用账号。已有的不动，口令改成参数文件里的 |
| `images list`、`images save`、`images load` | 离线镜像，见下文 |
| `down` | 停掉并移除容器，数据目录不动 |

调 Docker 的命令取自 `.env` 的 `MW_DOCKER`；给了环境变量 `FLEET_DOCKER` 就用它，不看 `.env`。

退出码：

| 码 | 意思 |
|---|---|
| 0 | 成功 |
| 1 | `provision`、`images`、`down` 执行到一半失败，或者 `check` 有一项没有通过 |
| 2 | 参数或参数文件有问题 |
| 3 | 前置检查不过：Docker 或 Compose 用不了、Compose 低于 2.3.0、时钟差到 30 秒、端口关系不对、离线镜像与 `compose.yaml` 不是一个版本、开了这台机器没有镜像的分组 |
| 4 | 有服务没起来或不健康；`up` 在动容器之前发现参数、证书不对，也是它 |
| 5 | 实际镜像与 `images.lock` 不一致，只在 `status` |

停下来以后看这几份日志，都是 0600，别贴进仓库：

| 停在哪里 | 日志 |
|---|---|
| `up` | 这个目录的 `last-up-failure.log`，没起来的服务各 200 行 |
| `check` | 这个目录的 `last-check-failure.log` |
| `provision` 的 PostgreSQL、RocketMQ | 这个目录的 `last-provision-failure.log` |
| 起 9 个服务、RAG 引擎与管理后台 | `<工作目录>/services/last-up-failure.log`，没起来的各 200 行 |
| 配置 Keycloak、OpenBao | 状态目录里的 `terraform.log` |
| 发布或核对 Nacos 配置 | 环境参数文件旁边的 `last-nacos-sync.log` |

## 两份参数文件

| 文件 | 几份 | 键 | 谁读 |
|---|---|---|---|
| 这个目录的 `.env` | 每台中间件主机一份 | `MW_*`，全部列在 `hosts/*.env.example` | Compose、`bootstrap.py`、两条 `apply_env.py` |
| `<环境>.env` | 每个环境一份 | `GITHUB_*`，分三类，见下 | `bootstrap.py provision`、`provision_env.py`、`render_nacos.py`、`sync_nacos.py`、两条 `apply_env.py` |

都是 0600，不进 Git。服务进程不直接读它们：各服务要的变量由 `provision_env.py service-env` 裁出来，Nacos 管理员账号不在里面。

环境参数文件的键分三类，逐键表在 `fleet_provision.py`，`ops/nacos` 的模板用到的占位符都在表里（有用例核对）。

**派生键**：每次执行 `env-file` 都按 `.env` 刷新，手改会被盖掉。表里的“公开域名”是 `MW_PUBLIC_HOST`，空着就是 `MW_ADVERTISE_HOST`。

| 键 | 来自 `.env` 的 |
|---|---|
| `GITHUB_NACOS_SERVER_ADDR` | `MW_ADVERTISE_HOST`:`MW_NACOS_PORT`，不带协议 |
| `GITHUB_NACOS_NAMESPACE` | 就是环境名 |
| `GITHUB_NACOS_ADMIN_USERNAME`、`GITHUB_NACOS_ADMIN_PASSWORD` | 固定 `nacos`、`MW_NACOS_ADMIN_PASSWORD`；只给运维脚本 |
| `GITHUB_POSTGRESQL_HOST`、`GITHUB_POSTGRESQL_PORT` | `MW_ADVERTISE_HOST`、`MW_POSTGRES_PORT` |
| `GITHUB_REDIS_HOST`、`GITHUB_REDIS_PORT`、`GITHUB_REDIS_PASSWORD` | `MW_ADVERTISE_HOST`、`MW_REDIS_PORT`、`MW_REDIS_PASSWORD` |
| `GITHUB_SEATA_HOST`、`GITHUB_SEATA_PORT` | `MW_ADVERTISE_HOST`、`MW_SEATA_PORT` |
| `GITHUB_ROCKETMQ_HOST`、`GITHUB_ROCKETMQ_PORT` | `MW_ADVERTISE_HOST`、`MW_ROCKETMQ_NAMESRV_PORT` |
| `GITHUB_QDRANT_HOST`、`GITHUB_QDRANT_PORT` | `MW_ADVERTISE_HOST`、`MW_QDRANT_PORT`；没启用 Qdrant 时也要有值，模板要用它拼地址 |
| `GITHUB_KEYCLOAK_ISSUER_URI` | `https://<公开域名>:<MW_KEYCLOAK_PORT>/realms/<环境名>` |
| `GITHUB_OPENBAO_URI` | `https://<MW_ADVERTISE_HOST>:<MW_OPENBAO_PORT>` |
| `GITHUB_RUSTFS_URL` | `https://<公开域名>:<MW_RUSTFS_PORT>`；`MW_PROFILES` 里没有 `storage` 时是空的。ai 只许连允许过的 S3 兼容存储，这个地址会自动加进去 |
| `GITHUB_AI_MODEL_CATALOG_URL`、`GITHUB_AI_MODEL_CONSOLE_URL`、`GITHUB_AI_MODEL_CATALOG_KEY` | `http://<MW_ADVERTISE_HOST>:<MW_LITELLM_PORT>`、前一个加 `/ui`、`sk-` 加 `MW_LITELLM_CATALOG_SECRET`；`MW_PROFILES` 里没有 `ai` 时都是空的。后台的模型目录从这里读，只进 ai 的进程环境 |
| `GITHUB_OTLP_URL`、`GITHUB_OTLP_TOKEN` | `http://<MW_ADVERTISE_HOST>:<MW_OTLP_PORT>`、`MW_OTLP_TOKEN`；`MW_PROFILES` 里没有 `monitoring` 时都是空的。服务往这里报链路，`service-env` 把它们单独写进 `monitoring.env`，Kubernetes 的是 Secret `fleet-otel` |
| `GITHUB_NEO4J_URL`、`GITHUB_NEO4J_PASSWORD`、`GITHUB_RAG_ENGINE_MODEL_KEY` | `bolt://<MW_ADVERTISE_HOST>:<MW_NEO4J_BOLT_PORT>`、`MW_NEO4J_PASSWORD`、`sk-` 加 `MW_LITELLM_RAG_ENGINE_SECRET`；`MW_PROFILES` 里没有 `engine` 时都是空的。只给 RAG 引擎，`service-env` 把它们写进 `rag-engine.env` |
| `GITHUB_ADMIN_WEB_URL` | `https://<公开域名>:<MW_WEB_PORT>`，全小写，443 不写；`MW_PROFILES` 里没有 `web` 时是空的。不进服务，核对管理后台时用 |

**环境自己的账号与私有值**：首次生成，之后保留。清空一个私有值再跑一次 `env-file`，就重新生成。

| 键 | 首次写入 | 说明 |
|---|---|---|
| `GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` | `<环境名>-app`、随机 | 应用账号，读写本命名空间，对 `FLEET_SECURITY` 分组只读。服务引导配置里带着这个环境的缺省口令时，要改成那个值，见表后 |
| `GITHUB_POSTGRESQL_<服务>_USERNAME`、`GITHUB_POSTGRESQL_<服务>_PASSWORD` | `<环境名>_<服务>`（连字符换成下划线）、随机 | gateway 以外的 8 个服务各一对，角色与库同名，只能连自己的库 |
| `GITHUB_ROCKETMQ_USER_ACCESS_KEY`、`GITHUB_ROCKETMQ_USER_SECRET_KEY` | `<环境名>-user`、随机 | user 的消息账号，只许发送 |
| `GITHUB_ROCKETMQ_MESSAGE_ACCESS_KEY`、`GITHUB_ROCKETMQ_MESSAGE_SECRET_KEY` | `<环境名>-message`、随机 | message 的消息账号，只许订阅 |
| `GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET`、`GITHUB_KEYCLOAK_AI_CLIENT_SECRET`、`GITHUB_KEYCLOAK_RAG_CLIENT_SECRET`、`GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET` | 随机 | Keycloak 客户端密钥，依次只进 gateway、ai、rag、user 的进程环境，不进 Nacos |
| `GITHUB_KEYCLOAK_PROMETHEUS_CLIENT_SECRET`、`GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET` | 随机 | 只给 Terraform，不进服务。开了分组 `engine` 的，前一个由 `MW_KEYCLOAK_PROMETHEUS_SECRET` 给，每次刷新 |
| `GITHUB_PERSONAL_CANARY_SIGNING_KEY` | 随机，32 字节 | 灰度凭据的签名密钥，网关和各服务共用一把（进 `canary.yaml`）；没在用灰度也要有，渲染 `DEFAULT_GROUP` 时必须给 |
| `GITHUB_AI_STORAGE_ENCRYPTION_KEY` | 随机，32 字节 | 后台“文件存储”拿它加密存进数据库的存储凭据，只进 ai 的进程环境，不进 Nacos。换掉它，存过的凭据就解不开了；从别的环境搬 ai 的数据库时要一起带过来 |
| `GITHUB_RAG_OCR_KEY` | 随机 | RAG 引擎调它的文字识别（OCR）用的密钥，只进它们两个的进程环境 |

各服务的引导配置（`application-prod.yml`）给 Nacos 的地址、命名空间、账号、口令带缺省值，开发机上不给变量直接启动用的就是它们，指的是哪个环境见 [环境配置入口规范](../../../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)。建的正是那个环境时，`GITHUB_NACOS_PASSWORD` 不能用随机生成的：`env-file` 之后、`provision` 之前改成引导配置里的口令；已经建好的，改完再跑一次 `provision`。用 Compose 或 chart 部署的服务不看缺省值，这四项由 `service-env` 的产物显式给。

**外部输入**：首次写空值或缺省值，之后保留，直接在文件里改。例外是开了分组 `ai` 的：千问、DeepSeek 与嵌入模型的地址、密钥和模型名（`GITHUB_DEEPSEEK_*`、`GITHUB_QWEN_*`、`GITHUB_RAG_QWEN_*` 八个）由模型网关给，和派生键一样每次刷新，手改会被盖掉，也不收 `--set`；分组关掉以后退回首次的值，重新由你填。开了 `monitoring` 的，`GITHUB_ACTUATOR_TOKEN` 也是这样，由 `MW_ACTUATOR_TOKEN` 给；开了 `engine` 的，`GITHUB_RAG_ENGINE_URL` 与 `GITHUB_RAG_HYBRID_WRITE_ENABLED` 也是；开了 `web` 的，`GITHUB_GATEWAY_PUBLIC_URL` 与 `GITHUB_ADMIN_WEB_ORIGINS` 也是，都等于 `GITHUB_ADMIN_WEB_URL`。开、关它们之前要先做什么，见[装好以后要调整什么](README.adjust.md)的“加一个可选分组”。`env-file` 每次都会列出还空着、要你填的。每个键填什么、空着会怎样、改完重启谁，见同一页的“要你填的”。

真实密钥直接写进文件，不用 `--set`：命令行参数会留在 shell 历史和进程列表里。

## 再加一个环境

同一套中间件可以放几个环境，靠名字分开，各有各的命名空间、库、主题、账号与 Keycloak 域。名字怎么派生：`python3 ops/scripts/provision_env.py names --env "<环境名>"`。服务引导配置里已经写着新环境的 Nacos 口令时，下面生成参数文件的那条命令再加 `--set GITHUB_NACOS_PASSWORD=<那个口令>`。

```bash
python3 bootstrap.py env-file --env "<第二个环境>" --set GITHUB_REDIS_DATABASE=<没用过的号>
python3 bootstrap.py provision --env "<第二个环境>"
```

OpenBao 只签主环境的服务身份，第二个环境的服务还不能用这一台的 OpenBao 取证，这是已知的缺口。开着分组 `web` 的，算给它的管理后台地址又和第一个环境的相同，登录会回到第一个那里：一套中间件只放得下一个环境的后台。

中间件不归这个目录管时（例如用另一份编排起的），换成 `provision_env.py`，主机、端口与管理员账号从已有环境的参数文件抄，逐条执行：

```bash
python3 ops/scripts/provision_env.py init-env-file --env "<新环境>" --out "<参数文件>" \
  --share-infra-from "<已有环境的参数文件>" --set GITHUB_REDIS_DATABASE=<没用过的号>
python3 ops/scripts/provision_env.py nacos --env "<新环境>" --env-file "<参数文件>" --dry-run   # 看过再去掉 --dry-run
python3 ops/scripts/provision_env.py postgres --env "<新环境>" --env-file "<参数文件>" \
  | psql -v ON_ERROR_STOP=1 -U postgres -d postgres
python3 ops/scripts/provision_env.py rocketmq --env "<新环境>" --env-file "<参数文件>" \
  | docker exec -i "<broker 容器>" sh -c 'cd "$ROCKETMQ_HOME/bin" && exec sh'
```

已有环境开着分组 `ai` 的，模型网关给它的八个键（`GITHUB_DEEPSEEK_*`、`GITHUB_QWEN_*`、`GITHUB_RAG_QWEN_*`）不会抄过来，要自己从它的参数文件抄。

后两条的输出含口令，只能交给管道或重定向到 0600 的文件，直接打到终端会被拒绝。

RocketMQ 那条管道有三个前提：

- 管理员账号写在 broker 容器的 `$ROCKETMQ_HOME/conf/tools.yml` 里。镜像自带的那份只是样例；别的编排可能把管理员凭据放在别处（例如挂载进来的配置目录），这时这条管道用不上管理员账号。
- broker 容器的内存上限里还留得出 1 GB：镜像自带的 `mqadmin` 脚本每条命令都按 1 GB 堆起一个 JVM。
- 命令里的 NameServer 地址取自参数文件，集群名缺省是 `DefaultCluster`。从 broker 容器里连不上那个地址，或者集群名不同，就给 `docker exec` 加 `-e NAMESRV=<地址>`、`-e CLUSTER=<集群名>`。

执行完逐条看打回来的输出（这个命令行工具出错也可能以 0 退出），再用 `listAcl`、`listUser` 读回。`listUser` 的第二列是明文口令，只取第一列看账号名。

前两个前提有一个不满足，就改在 broker 容器里执行本目录的 `init/rocketmq/apply.sh`（`bootstrap.py provision` 用的同一份）：

- 输入是同一份期望状态的文字形式，由 `fleet_provision.rocketmq_lines(<环境名>, <参数表>)` 给出，参数表用同一个模块的 `read_environment(<参数文件>, <环境名>)` 读。每行一条 `topic`、`group`、`user`、`acl`，格式见 `apply.sh` 的文件头。`user` 行带口令，同样只交给标准输入或 0600 的文件。
- `apply.sh` 与 `lib.sh` 放进容器里的同一个目录（0700 的临时目录，用完删；可以打成 tar 从标准输入交给容器里的 `tar -x`）。执行时带上路径：`sh <目录>/apply.sh`，它按自己的路径找 `lib.sh`。
- 环境变量：`NAMESRV_ADDR` 是从 broker 容器里连 NameServer 的地址；`ROCKETMQ_BROKER_PORT` 是 broker 在容器里的监听端口（脚本固定连 `127.0.0.1`；参数文件里的 `GITHUB_ROCKETMQ_PORT` 是 NameServer 的端口，不是这个）；`ROCKETMQ_ADMIN_USERNAME`、`ROCKETMQ_ADMIN_PASSWORD` 是管理员账号，在容器里取（例如从挂载进来的 `tools.yml`）、在容器里导出，不用 `docker exec -e` 写在宿主的命令行上。`ROCKETMQ_HOME` 镜像里已有。
- 它每条命令只用 128 MB 堆，可以重复执行：缺的新建，口令或授权不同的改成一致；已有主题与消费组的参数不比也不改，多出来的账号、主题、授权不删。逐项报 `created`、`updated`、`unchanged`、`failed`，末行是合计。退出码是 0、合计又等于期望状态的条数（一个环境 7 条）才算做完：输入是空的它也以 0 退出。

两种做法建出的消费组不一样：`apply.sh` 带 `-m true -d true`（从最小位点消费、广播消费两个开关，与 broker 自动建的组相同），管道那条不带。写账号的那几秒，两种做法都会让口令出现在进程列表的 `java` 参数上。

## 离线镜像

服务器不能上网时，在能上网、装了 Docker 的机器上存成包：

```bash
python3 bootstrap.py images save --out "<目录>" --platform linux/amd64
```

把那个目录和这个目录都拷到服务器，`init` 之后导入，再照常 `up`：

```bash
python3 bootstrap.py images load --from "<目录>"
```

- 存包按锁定的摘要拉取，`--platform` 是服务器的平台，不给就按跑命令这台机器的。存下来的包和导入前的包按同一套规则对着 `images.lock` 核对，对不上的不导入：
  - 包里的两份说明都看。经典存储的 `docker load` 读 `manifest.json`，containerd 镜像存储（Docker 29 起全新安装的缺省）读 `index.json`；只看前一份，包就能让它指着锁定的镜像、让 `index.json` 指着别的。
  - 每份清单、索引与镜像配置的摘要按包里的内容重算。一个包只能有一个镜像、挂一个名字；`index.json` 里别的平台只能是 `images.lock` 登记过的。
  - 构建证明不算镜像。Docker 28 起 containerd 镜像存储带 `--platform` 存包时，会把镜像的构建证明跟在它后面放进 `index.json`。它得指着这个包里的镜像清单、自己不带名字、也不是能在哪个平台上跑的镜像，否则照镜像核对。
  - 同一个位置出现两份文件、或者路径上有链接的包不认：解开以后是哪一份由 Docker 定，核对的那一份就不算数。
- 导入后再读一次标签下的镜像：各层的摘要、平台，以及入口、命令、环境变量、用户、工作目录、健康检查这些定下“跑什么”的配置，要与包里核对过的那份一样。对不上就以 1 退出，并撤掉 `compose.images.yaml` 与 `images/loaded.json`，`up` 不会按标签用它；这时先 `docker image rm <镜像>`，重新存一份包再导入。
- 导入后多一份 `compose.images.yaml`，让 Compose 按版本标签用已导入的镜像、不去拉取；`images/loaded.json` 记下导入后的镜像 ID，`status` 靠它核对。
- 两种镜像存储之间可以互相导入。`.github/workflows/middleware-rehearsal.yml` 的 `offline-images` 任务每次用真的 Docker 把四种组合各走一遍：存包、清掉本机镜像、导入、`up`、`status`。
- 升级了镜像版本，或者新版多了服务，都要重新存、重新导入；没做的话 `up` 与 `status` 都以 3 退出，不会悄悄去网上拉。要改回在线拉取，删掉 `compose.images.yaml`。
- 这里只管中间件。9 个服务也要带过去的，照[安装镜像](../../installer/README.md)的“不能上网的服务器”做，中间件的包也在它存的目录里；自己起服务的，它们的镜像怎么带见[服务的编排](../services/README.md)的“选镜像”。在仓库检出里直接跑 `fresh_environment.py` 的，第一次还要下载 Gradle、Nacos SDK 与 Terraform 的 provider，完全不能上网的话要先备好带过来：SDK 的 jar 用环境变量 `FLEET_NACOS_CLASSPATH` 指过去（可以写 `<目录>/*`），就用不到 Gradle；provider 用 `TF_CLI_CONFIG_FILE` 指到本地的镜像目录。

## 换地址或端口

哪些要改、哪些自动跟着变，先看[装好以后要调整什么](README.adjust.md)的“换 IP、端口或域名”；这里是分步装的逐条命令。

1. 改 `.env` 的 `MW_ADVERTISE_HOST`、`MW_PUBLIC_HOST` 或 `MW_*_PORT`，只改这一处。Nacos 的 gRPC 端口固定是主端口加 1000，`up` 会算好写回。
2. `python3 bootstrap.py up`。配置变了的容器重建，Keycloak 的服务器证书按新地址重签。
3. 每个环境跑一次 `python3 bootstrap.py env-file --env "<环境名>"`，派生键跟着刷新。没开分组 `web` 的，`GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS` 不会跟着变，含旧地址的话自己改。
4. 在仓库检出里，每个环境依次执行（OpenBao 那条只对主环境）：

   ```bash
   python3 ops/keycloak/apply_env.py --env "<环境名>" --env-file "<参数文件>" \
     --middleware-dir "<这个目录>" --state-dir "<Keycloak 状态目录>"
   python3 ops/openbao/apply_env.py --env "<环境名>" --env-file "<参数文件>" \
     --middleware-dir "<这个目录>" --state-dir "<OpenBao 状态目录>"
   python3 ops/scripts/render_nacos.py --env "<环境名>" --env-file "<参数文件>" --output "<渲染目录>/DEFAULT_GROUP"
   python3 ops/scripts/sync_nacos.py --env "<环境名>" --env-file "<参数文件>" --directory "<渲染目录>/DEFAULT_GROUP" \
     --publish --previous "<上次发布的那份>/DEFAULT_GROUP"
   ```

   `--previous` 是上次发布成功的渲染结果：远端与它不同，说明有人改过，就不会覆盖。第一次发布不用给。给了公开域名的，跑第一条的机器要解析得到它，见 [TLS 与身份](README.identity.md)的“Terraform 与身份登记”。
5. 重新裁出服务的环境变量，再重启 9 个服务。用 Compose 跑服务时是 `docker compose up --detach --wait --force-recreate`，灰度实例不在里面，在跑的要另外点名重建（见 [服务的编排](../services/README.md)）：

   ```bash
   python3 ops/scripts/provision_env.py service-env --env "<环境名>" --env-file "<参数文件>" \
     --format compose --trust-bundle "<数据根目录>/public/trust-bundle.pem" \
     --extra-ca "<数据根目录>/public/bootstrap-ca.pem" --out "<服务环境变量目录>"
   ```

6. 服务引导配置里的 Nacos 缺省地址指的就是这台机器时，9 个服务一起改成新地址，或者在开发机上用 `GITHUB_NACOS_SERVER_ADDR` 覆盖。
7. 后台“文件存储”里登记过这套 RustFS 的，接口地址另外改，命令在上面说的那一节。

公开域名（没有的是 `MW_ADVERTISE_HOST`）或 `MW_KEYCLOAK_PORT` 换了，Keycloak 的签发地址就变了，已经签出去的令牌全部失效，用户要重新登录。

用 `fresh_environment.py` 搭的环境，改 `<工作目录>/middleware/.env`，再只带 `--work-dir` 重跑就行。装的时候自动写的网关地址与管理台来源会跟着换，自己改过的先在 `<工作目录>/env/<环境名>.env` 里改好。9 个服务由它起的一起换上，自己起的要重启。

## 换私有值

环境参数文件里的随机值：清空它，跑 `env-file` 重新生成，再做表里的步骤。用 `fresh_environment.py` 搭的环境，清空之后只带 `--work-dir` 重跑：9 个服务由它起的，用到新值的自己重建；自己起的，照最后一列重启。要重启的服务有灰度实例在跑时，灰度实例也要重启，它用的是同一份值。

| 换什么 | 生成之后还要做 | 重启哪些服务 |
|---|---|---|
| `GITHUB_NACOS_PASSWORD` | `provision`、`service-env`；服务引导配置里带着这个环境的缺省口令时，9 个服务的缺省值也一起改 | 9 个 |
| `GITHUB_POSTGRESQL_<服务>_PASSWORD` | `provision`、渲染并发布 `DEFAULT_GROUP` | 那一个。`provision` 做完旧口令就建不了新连接，几步连着做 |
| `GITHUB_ROCKETMQ_USER_SECRET_KEY`、`GITHUB_ROCKETMQ_MESSAGE_SECRET_KEY` | 同上 | user 或 message，也要连着做 |
| `GITHUB_KEYCLOAK_{GATEWAY,AI,RAG,USER_ADMIN}_CLIENT_SECRET` | Keycloak 的 `apply_env.py`、`service-env` | 依次是 gateway、ai、rag、user |
| `GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET` | Keycloak 与 OpenBao 的 `apply_env.py` | 不用 |
| `GITHUB_KEYCLOAK_PROMETHEUS_CLIENT_SECRET` | Keycloak 的 `apply_env.py`。开了分组 `engine` 的不在这里换，见下一张表 | 不用 |
| `GITHUB_PERSONAL_CANARY_SIGNING_KEY` | 渲染并发布 `DEFAULT_GROUP`，立刻换上；那一刻还在路上的灰度请求会被拒一次 | 不用 |
| `GITHUB_AI_STORAGE_ENCRYPTION_KEY` | `service-env`。之后在后台“文件存储”里把每个存储的凭据重新输一遍；没有泄露就别换 | ai |
| `GITHUB_RAG_OCR_KEY` | `service-env` | RAG 引擎与 OCR，到服务那边跑一次 `up` 就会重建 |
| 模型密钥 | 直接改文件，再 `service-env`。开了分组 `ai` 的，除了 Google 的都不在这里改，见下一张表 | ai-agent；`GITHUB_RAG_QWEN_API_KEY` 是 rag；`GITHUB_GOOGLE_API_KEY` 是 ai-agent 与 ai |
| `GITHUB_AI_STORAGE_ALLOWED_ORIGINS` | 直接改文件，再 `service-env` | ai |
| 其余外部输入 | 直接改文件，再渲染并发布它所在的分组 | 用到它的服务 |

`.env` 里的私有值，清空以后用原来的参数再跑一次 `init` 会重新生成：

| 换什么 | 生成之后还要做 | 重启哪些服务 |
|---|---|---|
| `MW_REDIS_PASSWORD` | `up`、每个环境 `env-file`、渲染并发布 `DEFAULT_GROUP` | 每个环境的 9 个 |
| `MW_NACOS_AUTH_TOKEN` | `up`。已经登录的令牌全部失效 | 每个环境的 9 个 |
| `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY` | 这两个不会生成，直接把新的写进去，再 `up` | 不用 |
| `MW_LITELLM_AGENT_SECRET`、`MW_LITELLM_RAG_VECTOR_SECRET`、`MW_LITELLM_RAG_ENGINE_SECRET`、`MW_LITELLM_CATALOG_SECRET` | `up`、每个环境 `env-file`、`service-env`。`up` 一做完旧的就作废，几步连着做 | 依次是 ai-agent、rag、RAG 引擎、ai |
| `MW_OTLP_TOKEN` | `up`、每个环境 `env-file`、`service-env` | 带着监控的服务与 RAG 引擎，再对它们跑一次 `up` 就会重建 |
| `MW_ACTUATOR_TOKEN` | `up`、每个环境 `env-file`、渲染并发布 `DEFAULT_GROUP`，几步连着做 | 不用 |
| `MW_KEYCLOAK_PROMETHEUS_SECRET` | `up`、每个环境 `env-file`、Keycloak 的 `apply_env.py`，几步连着做 | 不用 |
| 其余 | 有的只在第一次建数据时写进组件，例如 Nacos 管理员口令、Keycloak 引导客户端的密钥，之后改 `.env` 不会跟着变，要先在组件里改。各组件的做法见 [README.md](README.md) | 不用。`MW_NACOS_ADMIN_PASSWORD` 换完，每个环境再跑一次 `env-file` |

## 升级镜像

改 `compose.yaml` 里的版本号，在能上网的机器上跑一次 `python3 lock_images.py`，两个文件一起提交；`--check` 只比对，不写文件。同一个版本号被重新构建过、要跟过去时，先删掉那一行的 `@sha256:…` 再跑。`apache/seata-server:2.7.0` 在镜像仓库里没有版本标签，只能靠已经登记的摘要去取，那一行的摘要不要删。

## 要留意的

- 发布到一半失败时，先用原来的参数重跑到成功，再改别的参数。否则远端有几份既不是旧快照、也不是新的候选，会被当成有人改过而拒绝覆盖。
- ai 的模型控制面变量（`AI_MODELCONTROLPLANE_*`）只在开了分组 `ai` 时由 `service-env` 给。用别处的模型网关时自己加到 ai 的进程环境，三个一起给：只给一部分，ai 起不来。
- `GITHUB_GOOGLE_API_KEY` 空着时，`service-env` 给 ai-agent 写一个用不了的占位值 `not-configured`：它没有值就起不来。这时 `GITHUB_QWEN_API_KEY` 又有值的（开了分组 `ai` 就一直有值，哪怕还没填千问的上游密钥），另外给 ai 写 `AI_AGENTCLIENT_DEFAULTPROVIDER=qwen`，新装好的环境第一次对话就用千问；在后台选过缺省模型的，以选过的为准。
- 给 `hosts/*.env.example` 加私有值时，值留空，行尾写 `# generate:<种类>`。种类只有三种：`password`（32 位字母数字）、`base64-32`（32 个随机字节的标准 Base64）、`hex-32`（32 个随机字节的十六进制），写别的 `init` 会报错。两份样例都要加，已经部署的机器再跑一次 `init` 就会补上。
