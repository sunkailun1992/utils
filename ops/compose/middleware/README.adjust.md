# 装好以后要调整什么

哪些要你填、换 IP 或端口时改哪里、加可选分组和升级时跟着做什么，都在这一页。

**Nacos 里的中间件地址不用一个个改。** 它们都由服务器参数文件里的主机地址与端口算出来，改那一处再重跑，就会重新写进 Nacos。

下文的三个说法：

| 说法 | 指什么 |
|---|---|
| 服务器参数文件 | 这个目录的 `.env`。用[安装镜像](../../installer/README.md)或 `fresh_environment.py` 装的，是 `<工作目录>/middleware/.env` |
| 环境参数文件 | `env/<环境名>.env`。用那两种装的，是 `<工作目录>/env/<环境名>.env` |
| 重跑 | 装的时候那条命令，参数只留 `--work-dir`，再执行一次。分步装的没有这条命令，照[命令行工具与参数文件](README.tooling.md)的“换地址或端口”逐条执行 |

下文的“重启”是给自己起服务的人看的。9 个服务由安装命令起的（给过 `--images`），重跑时会把用到新值的自己重建，不用另外重启；只有在跑的灰度实例它不动，要自己点名重建，见[服务的编排](../services/README.md)。

## 要你填的

### 环境参数文件里

直接改文件，真实密钥别放命令行；改完重跑，再重启最后一列的服务。装完、重跑完，最后都会列出哪些还空着。

先看这几个，装完都是空的。开了分组 `ai` 的，第二到第四个由模型网关给，不用填；要填的换成[下一节](#服务器参数文件里)的 `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY`：

| 键 | 填什么 | 空着会怎样 | 重启 |
|---|---|---|---|
| `GITHUB_GOOGLE_API_KEY` | Google 的模型密钥，不经过模型网关 | Google 的模型用不了，别的照常。填了千问密钥的、开了分组 `ai` 的，后台没选过缺省模型时对话先用千问；只有 DeepSeek 密钥的，到后台把缺省模型改成它 | ai-agent、ai |
| `GITHUB_DEEPSEEK_API_KEY` | DeepSeek 的密钥 | DeepSeek 的模型用不了，别的照常 | ai-agent |
| `GITHUB_QWEN_API_KEY` | 通义千问的密钥 | 通义千问的模型用不了，别的照常 | ai-agent |
| `GITHUB_RAG_QWEN_API_KEY` | 嵌入模型的密钥，可以与上一个相同 | 知识库算不了向量，上传的文档进不了库，也检索不了 | rag |
| `GITHUB_MYBATIS_GRANT`、`GITHUB_MYBATIS_LICENSE` | mybatis-mate 的授权人与授权码 | 服务照常，它的增强能力不可用，现在没有代码用到 | gateway 以外的 8 个 |

这几个已经写好，情况变了要自己改。头两个有两种情况不用管：开了分组 `web` 的由它给；装的时候自动写上、你没有改过的，换了这台机器的地址，重跑时跟着换：

| 键 | 填什么 | 现在是什么 | 重启 |
|---|---|---|---|
| `GITHUB_GATEWAY_PUBLIC_URL` | 网关给外面用的地址，`http(s)://主机:端口`。登录回调、mcp 与 ai-agent 登记的调用地址由它拼出 | 第一次装时写成 `http://<这台机器>:7100`，分步装的是空的。用了域名、前面放了反向代理的要改 | 9 个 |
| `GITHUB_ADMIN_WEB_ORIGINS` | 管理台的浏览器来源，协议、主机、端口写全，多个用逗号分隔，不能用通配符 | 第一次装时与上一个相同，分步装的是空的。管理台在别的地址上就要改，不然它的请求会被网关拒绝 | gateway |
| `GITHUB_REDIS_DATABASE` | Redis 逻辑库号 | 主环境是 `0`。同一套中间件上的第二个环境必须给一个没用过的 | 9 个 |
| `GITHUB_FLEET_HTTP_ANONYMOUS_PROBES` | 存活、就绪探针不带客户端证书也放行，`true` 或 `false` | 第一次装时写成 `true`，分步装的是 `false`。服务跑在容器里就要 `true`，不然健康检查一直不过 | 不用 |

其余的有缺省值，用得到再改。开了分组 `ai` 的，千问、DeepSeek 与嵌入模型的模型 ID 和接口基址也由模型网关给；开了 `monitoring` 的，`GITHUB_ACTUATOR_TOKEN` 由它给；开了 `engine` 的，`GITHUB_RAG_ENGINE_URL` 与 `GITHUB_RAG_HYBRID_WRITE_ENABLED` 由它给；开了 `web` 的，上一张表的头两个由它给，都是管理后台的地址。这些改了会被盖掉：

| 键 | 是什么 | 缺省 | 重启 |
|---|---|---|---|
| `GITHUB_GOOGLE_CHAT_MODEL`、`GITHUB_DEEPSEEK_MODEL`、`GITHUB_QWEN_CHAT_MODEL` | 三家聊天模型的 ID | 模板里的模型 | ai-agent |
| `GITHUB_DEEPSEEK_BASE_URL`、`GITHUB_QWEN_BASE_URL`、`GITHUB_GOOGLE_BASE_URL` | 模型接口的基址，走自己的模型网关时改 | 官方入口（Google 的是空着） | ai-agent |
| `GITHUB_RAG_QWEN_BASE_URL` | 嵌入模型接口的基址，走自己的模型网关时改 | 官方入口 | rag |
| `GITHUB_RAG_ENGINE_URL` | RAG 引擎的根地址，不含路径。引擎在别的机器上才自己填 | 空，没有引擎：对话查不了知识库，PDF 与图片收不了，也没有知识图谱 | rag |
| `GITHUB_RAG_DEFAULT_KNOWLEDGE_BASE`、`GITHUB_RAG_HYBRID_WRITE_ENABLED` | 缺省知识库的编码；稠密与稀疏向量两种都写 | `general-knowledge`、`false` | rag |
| `GITHUB_AI_STORAGE_ALLOWED_ORIGINS` | 后台“文件存储”另外许填的 S3 兼容存储地址，协议、主机、端口写全，多个用逗号分隔 | 空。这套中间件自己的 RustFS 不用写；阿里云 OSS、腾讯 COS 不受它限制 | ai |
| `GITHUB_ACTUATOR_TOKEN` | 管理端点的运维令牌 | 空，关掉令牌入口 | 不用 |
| `GITHUB_SWAGGER_ENABLED` | 接口文档开关 | `false` | 9 个 |
| `GITHUB_CANARY_SERVICES`、`GITHUB_CANARY_USERS`、`GITHUB_CANARY_PERCENT` | 有灰度实例的服务、走灰度的登录名、其余登录用户走灰度的百分比，见 [Nacos 配置目录](../../nacos/README.md)「灰度的名单与比例改哪里」 | 空、空、`0`，没有灰度 | 不用 |

### 服务器参数文件里

装的时候由命令的参数给，以后直接改文件。口令、令牌都是随机生成的，不用填；要换的话见 [README.md](README.md)「换口令」。

| 键 | 填什么 | 要留意的 |
|---|---|---|
| `MW_ADVERTISE_HOST` | 服务和别的机器访问这台服务器用的主机名或 IPv4 地址（`--advertise-host`） | 以后可能换 IP 的，一开始就用主机名。主机名在容器里也要解析得到；用主机名的，下一行最好另填一个，原因见表后 |
| `MW_PUBLIC_HOST` | 浏览器用的域名（`--public-host`）：登录页、管理后台与对象存储的地址用它，服务之间照旧用上面那个 | 只写域名，不收 IP；空着就都用上面那个。填了它，自己起服务的，那边的 `.env` 要有 `FLEET_EXTRA_HOST=<域名>:host-gateway`，见[服务的编排](../services/README.md)的“第一次部署” |
| `MW_PUBLIC_HOST_ADDRESS` | OpenBao 与 Prometheus 的容器按那个域名连 Keycloak 时去哪个地址 | 空着就是这台机器自己。只有 `MW_BIND_ADDRESS` 写了具体地址的才要填，写同一个；上一行的 `host-gateway` 也换成它 |
| `MW_HOME_ENV` | 主环境的名字（`--env`） | 定了就不能改 |
| `MW_DATA_ROOT` | 数据放在哪个目录（`--data-root`） | 用安装镜像或 `fresh_environment.py` 装的固定是 `<工作目录>/data` |
| `MW_PROFILES` | 开哪些可选分组（`--profiles`） | 空着只装核心的，见下文“加一个可选分组” |
| `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY` | 通义千问（[阿里云百炼](https://help.aliyun.com/zh/model-studio/get-api-key)）与 [DeepSeek](https://api-docs.deepseek.com/) 的密钥，开了分组 `ai` 才用 | 空着也装得完，那一家的模型先不能用，装的时候会点名。填好重跑就补上，服务不用重启。知识库要千问的，没有它上传的文档进不了库 |
| `MW_QWEN_BASE_URL`、`MW_DEEPSEEK_BASE_URL` | 这两家的接口基址 | 缺省是官方的，千问的是中国内地那一个。密钥是别的地域开的，要一起改 |
| `MW_KEYCLOAK_IMAGE` | 预先构建好的 Keycloak 镜像 | 空着用官方镜像，新建容器后的第一次启动慢一些 |

Keycloak 的页面会让浏览器记住：它的主机名连同子域名只走 https，不分端口，这一条关不掉。所以 Grafana、Nacos 控制台、模型网关这些 http 的页面，用登录页的名字打不开，要用 IP 或者另一个名字：填了 `MW_PUBLIC_HOST` 的，用 `MW_ADVERTISE_HOST` 就行。一直用 IP 的不受影响。已经记住的浏览器，清掉这个名字的 HSTS 记录。

## Nacos 里的地址从哪里来

只写在共享地址表 `reuse-configuration.yaml` 一份里，别的配置都引用它。不要在 Nacos 控制台里直接改：下次重跑发现它与上次发布的不同，会停下来。

| 地址表里的键，都在 `custom.` 下 | 由什么来 | 要你改吗 |
|---|---|---|
| `infra-postgresql-host`、`infra-postgresql-port` | `MW_ADVERTISE_HOST`、`MW_POSTGRES_PORT` | 自动 |
| `infra-redis-host`、`infra-redis-port` | `MW_ADVERTISE_HOST`、`MW_REDIS_PORT` | 自动 |
| `infra-seata-host`、`infra-seata-port` | `MW_ADVERTISE_HOST`、`MW_SEATA_PORT` | 自动 |
| `infra-rocketmq-host`、`infra-rocketmq-port` | `MW_ADVERTISE_HOST`、`MW_ROCKETMQ_NAMESRV_PORT` | 自动 |
| `infra-qdrant-host`、`infra-qdrant-port` | `MW_ADVERTISE_HOST`、`MW_QDRANT_PORT` | 自动 |
| `keycloak-issuer-uri` | `MW_PUBLIC_HOST`（空着是 `MW_ADVERTISE_HOST`）、`MW_KEYCLOAK_PORT` 与环境名 | 自动 |
| `openbao-uri` | `MW_ADVERTISE_HOST`、`MW_OPENBAO_PORT` | 自动 |
| `dubbo-group` | 环境名 | 自动，换地址也不变 |
| `gateway-public-url` | 开了分组 `web`：`MW_PUBLIC_HOST`（空着是 `MW_ADVERTISE_HOST`）、`MW_WEB_PORT`；没开：环境参数文件的 `GITHUB_GATEWAY_PUBLIC_URL` | 开了是自动；没开的，没改过的跟着 `MW_ADVERTISE_HOST` 换，**用了域名、反向代理，或者分步装的，要自己改** |
| `admin-web-origins` | 同上，没开时是 `GITHUB_ADMIN_WEB_ORIGINS` | 同上 |
| `rag-engine-url` | 开了分组 `engine`：`MW_ADVERTISE_HOST`、`MW_RAG_ENGINE_PORT`；没开：环境参数文件的 `GITHUB_RAG_ENGINE_URL` | 开了是自动；没开的，引擎在别的机器上才填 |
| `rag-embedding-base-url` | 开了分组 `ai`：`MW_ADVERTISE_HOST`、`MW_LITELLM_PORT`；没开：环境参数文件的 `GITHUB_RAG_QWEN_BASE_URL` | 开了是自动；没开的，走别的模型网关才改 |
| `model-deepseek-base-url` | 同上，没开时是 `GITHUB_DEEPSEEK_BASE_URL` | 同上 |
| `model-qwen-base-url` | 同上，没开时是 `GITHUB_QWEN_BASE_URL` | 同上 |
| `model-google-base-url` | 环境参数文件的 `GITHUB_GOOGLE_BASE_URL` | 走别的入口才改 |

还有几个地址不在 Nacos 里，写在服务自己的环境变量里，也是自动算的：Nacos 的（`GITHUB_NACOS_SERVER_ADDR`）、RustFS 的（`GITHUB_RUSTFS_URL`）、后台模型目录读的模型网关（`GITHUB_AI_MODEL_CATALOG_URL`、`GITHUB_AI_MODEL_CONSOLE_URL`）和收链路的采集器（`GITHUB_OTLP_URL`）。开了分组 `engine` 的，RAG 引擎连图库、Qdrant、模型网关、Keycloak 与 OpenBao 的地址也一样，在它自己的三份环境变量里。管理后台的地址是环境参数文件的 `GITHUB_ADMIN_WEB_URL`，也是自动算的，核对它的时候用。

## 换 IP、端口或域名

1. 确认没有进行中的 Seata 全局事务：事务号里带着旧地址。
2. 改服务器参数文件：换这台机器的地址改 `MW_ADVERTISE_HOST`，换浏览器用的域名改 `MW_PUBLIC_HOST`（原来空着、现在要用域名的也是填它），换端口改 `MW_*_PORT`。
3. 没开分组 `web`，环境参数文件的 `GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS` 又是自己改过的，里面有旧地址就改成新的。没改过的不用管；分步装的不会跟着换，都要自己改。
4. 重跑。中间件按新值重建，Nacos 里的地址、登录回调、服务的环境变量都换成新的。
5. 自己起服务的，重启 9 个服务：`docker compose up --detach --wait --force-recreate`，带着 RAG 引擎的它也一起重建。灰度实例不在里面，在跑的要另外点名重建，见[服务的编排](../services/README.md)。

登录页的地址变了，已经签出去的登录令牌就全部失效，所有人要重新登录：换 `MW_PUBLIC_HOST`、换 `MW_KEYCLOAK_PORT`，或者没有公开域名时换 `MW_ADVERTISE_HOST`，都是。证书不用管：重跑时按新地址重签，签发它们的 CA 不变，服务和浏览器都不用重新信任。用着正式证书的，先放好签给新域名的那一张再重跑，见下文“换成正式证书”。

脚本改不到、要你自己改的：

| 在哪里 | 什么时候要改 | 怎么改 |
|---|---|---|
| 后台“文件存储”里登记过的 RustFS | 环境参数文件里的 `GITHUB_RUSTFS_URL` 变了：换了公开域名（没有的是主机地址）或 `MW_RUSTFS_PORT`，第一次用上公开域名也算 | 接口地址在后台改不了，在数据库里改，命令见下 |
| 9 个服务仓库的 `application-prod.yml`，Nacos 的缺省地址 | 它写的就是这台机器 | 9 个一起改，或者在开发机上用变量 `GITHUB_NACOS_SERVER_ADDR` 覆盖。只有开发机直接启动时用它，用 Compose 或 chart 部署的服务不看 |
| 自己起的服务，那边 `.env` 的 `FLEET_RAG_ENGINE_PUBLISH`、`FLEET_WEB_PUBLISH` | 改了 `MW_RAG_ENGINE_PORT`、`MW_WEB_PORT` | 写成同一个端口。没写过的依次是 18091、443 |
| 自己起的服务，那边 `.env` 的 `FLEET_EXTRA_HOST` | 换了公开域名 | 换成新的域名，在第 5 步之前 |
| 开发机上各服务的私有运行环境文件 | 里面有 `FLEET_SECURITY_IDENTITY_OPENBAO_URI` | 删掉或改掉，它会盖过 Nacos 里的 OpenBao 地址 |
| 防火墙、域名解析、反向代理 | 换了端口或主机名 | 浏览器要连得到三处：管理后台（`MW_WEB_PORT`；没开分组 `web` 的是网关，7100 或它前面的代理）、Keycloak（`MW_KEYCLOAK_PORT`）和 RustFS（`MW_RUSTFS_PORT`），公开域名要解析到这台机器；模型网关与 Grafana 的网页界面（`MW_LITELLM_PORT`、`MW_GRAFANA_PORT`）只给管理员在内网打开，Jaeger 的（`MW_JAEGER_PORT`）没有登录，更要拦住别人；其余端口只给服务用，不对外开 |

改登记过的 RustFS 地址，在服务器参数文件所在的目录里执行。库名是环境名把连字符换成下划线，再加 `_ai`；地址末尾不带斜杠：

```bash
docker compose exec -T postgres psql -U postgres -d "<库名>" -v ON_ERROR_STOP=1 \
  -v old="https://<旧主机>:<旧端口>" -v new="https://<新主机>:<新端口>" <<'SQL'
UPDATE ai_storage_configuration
   SET endpoint = :'new', config_revision = config_revision + 1, version = version + 1, update_time = CURRENT_TIMESTAMP
 WHERE scope = 'PLATFORM' AND is_deleted = false AND endpoint = :'old';
SQL
```

打印 `UPDATE 1` 是改到了，`UPDATE 0` 是旧地址对不上。然后重启 ai，凭据不用重输。这条照 ai 的代码写的，还没有实跑过。

## 加一个可选分组

把名字写进服务器参数文件的 `MW_PROFILES`，几个用逗号分隔，再重跑。分步装的跑 `python3 bootstrap.py up`，开了 `storage`、`monitoring`、`ai`、`engine` 或 `web` 的每个环境再跑一次 `env-file` 与 `service-env`，后四个的还要渲染并发布 `DEFAULT_GROUP`；`monitoring` 的另外登记证书代理 `prometheus`，再跑一次 `up`；`engine` 的另外登记证书代理 `rag-engine`；`engine` 与 `web` 的都再跑一次 Keycloak 的 `apply_env.py`。登记见 [TLS 与身份](README.identity.md)的“Terraform 与身份登记”。然后：

| 分组 | 还要你做什么 |
|---|---|
| `vector` | 不用。rag 连它的地址本来就在 Nacos 里 |
| `console` | 不用。怎么登录见 [README.md](README.md) 的 RocketMQ 控制台一节 |
| `graph` | 不用。它给 RAG 引擎存知识图谱 |
| `storage` | 重启 ai，再到后台“文件存储”里登记它；打开后台的电脑要信任 `public/bootstrap-ca.pem`。步骤见 [README.md](README.md) 的 RustFS 一节 |
| `monitoring` | 自己填过运维令牌的，**开之前**先处理；自己起服务的，要多叠一份编排，它们的日志、链路与指标才进得来。都在下面 |
| `kibana` | 不用。要和 `monitoring` 一起开 |
| `ai` | **开之前**先把自己填过的上游密钥抄走，开了以后重启 ai、ai-agent、rag；关掉也有几步。都在下面 |
| `engine` | 它的容器和 9 个服务在一起：由安装命令起服务的，重跑就一起起好；自己起的，重跑只备好参数、密钥与身份，容器**要你去起**，再重启 rag。以前传过文件的还有两步。要和 `vector`、`graph`、`ai` 一起开，机器要是 x86_64 的。都在下面 |
| `web` | 同上，自己起的，重跑只备好地址与证书，容器**要你去起**，再重启 9 个服务。打开它的电脑要信任它的证书。都在下面 |

**去掉一个分组**，9 个服务由安装命令起的：在 `<工作目录>/services` 里 `docker compose down`，再用 `bootstrap.py down` 停掉中间件，从 `MW_PROFILES` 里去掉它、重跑，剩下的重新起来，数据都留着。自己起服务的，照下面各段的“关”。两种都先看那一段里哪些值会清空、要重新填。用安装镜像装的，`bootstrap.py down` 与 `docker compose` 怎么跑见[安装镜像](../../installer/README.md)的“装好以后”。

**开 `monitoring`**：

1. 环境参数文件里自己填过 `GITHUB_ACTUATOR_TOKEN` 的，先抄到服务器参数文件的 `MW_ACTUATOR_TOKEN`，或者清空它、改用随机生成的那个。漏了，重跑会停下来点名，不会盖掉。
2. 用 root 重跑。Prometheus 抓服务要客户端证书，替它登记要 root；不用 root 的，Prometheus 先不起，照 [TLS 与身份](README.identity.md)单独登记。
3. 自己起服务的，叠上 `compose.monitoring.yaml`，见[服务的编排](../services/README.md)的“带上监控”。没叠的服务照常跑，只是查不到它的日志、链路与指标。
4. 打开 `http://<主机>:<MW_GRAFANA_PORT>`，账号 `admin`，口令是服务器参数文件的 `MW_GRAFANA_PASSWORD`。告警只在那里看得到，要通知到人，自己在它的 Alerting 页面加联系点。

**关 `monitoring`**：先从服务的 `.env` 里去掉 `COMPOSE_FILE` 那一行，重建服务；再用 `bootstrap.py down` 停掉中间件，从 `MW_PROFILES` 里去掉它（开着 `kibana` 的一起去掉）、重跑。运维令牌会清空，自己还要用的再填。

**开 `ai`**：千问、DeepSeek 与嵌入模型的密钥、接口基址、模型 ID 都换成模型网关给的。环境参数文件里自己填过的，先处理再重跑：

1. `GITHUB_QWEN_API_KEY`、`GITHUB_RAG_QWEN_API_KEY`、`GITHUB_DEEPSEEK_API_KEY` 里的上游密钥，抄到服务器参数文件的 `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY`。前两个不是同一把的只能留一把，另一把在环境参数文件里清空。
2. 改过 `GITHUB_QWEN_BASE_URL`、`GITHUB_RAG_QWEN_BASE_URL`、`GITHUB_DEEPSEEK_BASE_URL` 的，抄到 `MW_QWEN_BASE_URL`、`MW_DEEPSEEK_BASE_URL`。
3. 改过模型 ID 的记下来：开了以后固定用 `deepseek-v4-flash` 与 `qwen-plus`。

前两步漏了，重跑会停下来点名，不会盖掉；第三步不会停。重跑以后重启 ai、ai-agent、rag。

**关 `ai`**：先用 `bootstrap.py down` 停掉容器，再从 `MW_PROFILES` 里去掉它、重跑；不先停，它的容器会留着继续跑、占着端口。上面那几项会退回首次的值，重新填上游密钥，再重跑一次，重启 ai、ai-agent、rag。去掉分组的同时就填好也行：填了的会留着，并且点名。

**开 `engine`**：对话查知识库、收 PDF 与图片、知识图谱都靠 RAG 引擎。没有它，知识库只收得了 Word 与 Excel，而且收进去也查不到。

1. 内存另留约 3.75 GB。引擎与它的文字识别（OCR）只有 x86_64 的镜像，ARM 的机器上开不了，`MW_PROFILES` 也就不能写 `all`，要逐个写。
2. 连着别处的引擎、自己填过 `GITHUB_RAG_ENGINE_URL` 的：换成这台机器上的，就先在环境参数文件里清空它；不换，就别开这个分组。漏了，重跑会停下来点名，不会盖掉。
3. 用 root 重跑。引擎的入口要一张服务端证书，替它登记要 root；不用 root 的，照 [TLS 与身份](README.identity.md)单独登记 `rag-engine`。
4. 自己起服务的，重跑以后 rag 就只认这台机器上的引擎了，接着把它起起来：叠上 `compose.engine.yaml`，照[服务的编排](../services/README.md)的“带上 RAG 引擎”做，最后重启 rag、跑一遍核对。
5. 没有引擎时就传过文件的，重跑以后先别上传，由安装命令起服务的，最后的自检也会说 RAG 引擎这一项没过。到[服务的编排](../services/README.md)的“带上 RAG 引擎”，把 `sparse_index prepare` 跑完，新文件才传得进去。然后每个知识库再补一遍，命令也在那里；不补，这个知识库查不了。

**关 `engine`**：在服务那边执行 `docker compose rm --stop --force rag-engine-envoy rag-engine rag-ocr rag-engine-agent rag-engine-config`，再从 `.env` 的 `COMPOSE_FILE` 里去掉 `compose.engine.yaml`；然后从 `MW_PROFILES` 里去掉它、重跑，重启 rag。

**开 `web`**：浏览器从此只打开管理后台，走 https，登录与接口由它转给网关，网关自己的端口不再对外。9 个服务要和中间件在同一台机器上，后台的地址是照这台机器算的。

1. 环境参数文件里自己填过 `GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS` 的（装的时候自动写的不算），先清空它们：开了以后都是管理后台的地址。前面另有反向代理、还要接着用的，就别开这个分组。漏了，重跑会停下来点名，不会盖掉。
2. 想让浏览器用域名，现在就填服务器参数文件的 `MW_PUBLIC_HOST`：以后再填也行，只是所有人要重新登录，登记过的 RustFS 地址也要改。
3. 重跑。自己起服务的，再照[服务的编排](../services/README.md)的“带上管理后台”把它起起来、跑一遍核对，最后重启其余的服务。
4. 它的证书缺省由装的时候建的 CA 签，打开它的每台电脑要导入一次 `public/bootstrap-ca.pem`；不想导入，就照下面换成正式证书。

Grafana、Nacos 控制台这些 http 的页面照旧用 `MW_ADVERTISE_HOST` 打开，别用公开域名，原因见[服务器参数文件里](#服务器参数文件里)的表后。

**关 `web`**：在服务那边执行 `docker compose rm --stop --force admin-web`，再从 `.env` 里去掉 `FLEET_GATEWAY_PUBLISH` 和 `COMPOSE_FILE` 里的 `compose.web.yaml`。然后从 `MW_PROFILES` 里去掉它，重跑，再用 `docker compose up --detach --wait --force-recreate` 重建 9 个服务：只重启的话，网关还采信转来的来源地址，端口也还只开在本机。环境参数文件的 `GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS` 会换成网关自己的 `http://<这台机器>:7100`；要用别的地址，去掉分组的同时就写上，写了的会留着。分步装的不会替你写，不写就是空的，登录回调登记不了。

## 换成正式证书

登录页、对象存储与管理后台是浏览器连的，它们的证书缺省由装的时候建的 CA 签，每台电脑要导入一次 `public/bootstrap-ca.pem`。有域名的可以换成公共 CA 或公司 CA 签的，三处一起换：

1. 服务器参数文件的 `MW_PUBLIC_HOST` 写着证书里的那个域名。没写的先照“换 IP、端口或域名”换上。
2. 用 root 把三个文件放进数据目录的 `tls/public/`：`cert.pem` 是自己那张，后面接着中间证书（Let's Encrypt 的 `fullchain.pem` 就是）；`key.pem` 是没有口令的私钥；`ca.pem` 是这条链的根证书，只放一张，从发证的那家的网站下载（Let's Encrypt 的在[这里](https://letsencrypt.org/certificates/)），服务靠它信任这张证书。都要放文件本身，软链接在容器里打不开。
3. 重跑。放得不对会停下来说原因，正在用的不动。
4. 自己起服务的，接着重启 9 个服务，开着 `engine` 的连同 `rag-engine`：它们启动时才读信任的 CA，用公司 CA 的，重启完之前登录不了。服务的 `.env` 里 `FLEET_EXTRA_CA_FILE` 指着一份拷出来的，重启之前先用新的 `public/bootstrap-ca.pem` 换掉它。

续期不会自动做：到期之前把新的 `cert.pem`、`key.pem` 放进去，跑一次 `bootstrap.py up`（用安装镜像装的，怎么跑见[安装镜像](../../installer/README.md)的“装好以后”），登录页一分钟内换上，另外两处更快，都不用重启。开着 `monitoring` 的，剩不到 30 天时 Grafana 里会告警；过期了还没换，`up` 会提醒，别的照常做。换了一家 CA，就照上面四步再做一遍。

要换回自己签的，删掉那三个文件，重跑，再照第 4 步重启。浏览器已经记住这个域名只走 https，证书不受信任时连“继续前往”都不给：打开它的电脑先导入 `public/bootstrap-ca.pem`。

## 不能上网的服务器

上文的“重跑”照旧只带 `--work-dir`：换 IP、端口或域名，填密钥，换证书，都不用联网，存镜像的那个目录也不用再挂。只有这两件事要它，命令照[安装镜像](../../installer/README.md)的“不能上网的服务器”写：

| 要做的事 | 重跑时多带什么 |
|---|---|
| 加一个可选分组 | 挂上那个目录，加 `--images <目录>`：先前只导入了开着的分组要用的镜像。目录删了的，要用同一个版本的安装镜像重新存一份，9 个服务会跟着换成那时最新的 |
| 升级 | 在能上网的机器上，用新版本的安装镜像重新存一份，拷过来，先 `docker load` 里面的 `fleet-installer.tar`，再用它重跑，同样挂上、加 `--images <目录>`。不写 `--upgrade`，那要联网去查；9 个服务、RAG 引擎与管理后台会换成目录里的版本 |

分步装的，中间件的镜像用 `bootstrap.py images save` 与 `images load`，见[命令行工具与参数文件](README.tooling.md)。

## 每次升级要调整什么

最新的在最上面，编号是[安装镜像](../../installer/README.md)的版本；用仓库检出的，看检出里 `ops/installer/VERSION` 写到哪一版。

升级就是换上新的安装镜像或者更新仓库检出，然后重跑；分步装的换掉这个目录，跑 `init` 补上新增的键，再照[命令行工具与参数文件](README.tooling.md)“换地址或端口”的第 2 到第 5 步做一遍。参数文件里已有的值不动。配置变了的中间件会重建，那一会儿不可用。9 个服务、RAG 引擎与管理后台的版本不跟着变：由安装命令起的，重跑时加 `--upgrade` 才换成最新的；自己起的，自己换镜像。

### 1.6.3（2027-01-02）：响应写到一半出错，不再当成正常结束

- 接口的结果已经开始往外发才出错的，连接会断开、日志里记一条错误，调用方会报错；以前照常结束，调用方以为收全了。1.6.2 只有 ai 是这样，现在 8 个服务都是。平时没有变化，中间件也没有变。
- 自动补上的键：没有。
- 要你做的：没有必须做的。9 个服务由安装命令起的，重跑时加 `--upgrade`；自己起的，把 user、message、report、mcp、ai、ai-agent、ai-memory、rag 换成新镜像。先后不限，新旧能混着跑。
- 要重启的：上面这 8 个服务各重建一次，那一会儿用不了。网关与 RAG 引擎不用。

### 1.6.2（2027-01-02）：Jaeger 停一会儿，链路不丢

- Jaeger 停五分钟以内（升级、重启它，或者硬盘忙得一时不回应），这段时间的链路事后会补进去；以前过十几秒就丢。日志原来就会补。ai 换成 2.3.2：调用方自己中途断开的，不再多记一条告警；接口的结果输出到一半才出错的，连接会断开、日志里记一条错误，不再当成正常结束。对话里的出错提示不变。
- 自动补上的键：没有。
- 要你做的：没有必须做的。ai 由安装命令起的，重跑时加 `--upgrade`；自己起的，换成新镜像。
- 要重启的：开着 `monitoring` 的，采集器自己重建一次，要几秒钟；换了镜像的 ai 重建一次。

### 1.6.1（2027-01-01）：图谱页更快，Dubbo 3.3.8

- 打开知识图谱时，数据压缩以后再传，图谱大的知识库差别明显。服务之间的 Dubbo 升到 3.3.8。换的是 8 个服务与 RAG 引擎的镜像，中间件没有变。
- 自动补上的键：没有。
- 要你做的：9 个服务由安装命令起的，重跑时加 `--upgrade`；自己起的，把 user、message、report、mcp、ai、ai-agent、ai-memory、rag 与 `rag-engine` 换成新镜像。先后不限，新旧能混着跑。
- 要重启的：上面这 8 个服务和 RAG 引擎各重建一次，那一会儿用不了。网关不用。

### 1.6.0（2026-12-31）：一条命令装到能登录

- 安装命令可以一路装到能登录：`--images` 连 9 个服务、RAG 引擎与管理后台一起起，`--admin` 建第一个管理员，最后自检，每个组件真的用一遍。不能上网的服务器也能一条命令装。都见[安装镜像](../../installer/README.md)。拉镜像时网络断了，会隔一会儿自己接着拉；要用的端口被别的程序占着，会说出是哪一个。
- 自动补上的键：没有。以前自动写上、你没有改过的 `GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS`，从这一版起换了这台机器的地址会跟着换。
- 要你做的：9 个服务照旧自己起的，不用做什么。想交给它管，用 root 重跑一次，加上 `--images latest`；服务在别的机器上、在集群里的别加，会在这台上多起一套。它在 `<工作目录>/services/.env` 里加一段自己写的，你手写过的键仍以你的为准，不会跟着端口、域名、分组和镜像版本变；要它管的，先把那几行删掉，重跑时会点名还有哪几行。用 `FLEET_IMAGE_REGISTRY`、`FLEET_IMAGE_TAG` 写整套镜像的，那两行要先删掉，不删会停下来说明。
- 要重启的：交给它的，第一次会把 9 个服务各重建一遍；没交的不用。Keycloak 重建一次，那一会儿登录不了：它建表用的 Liquibase 以前每次启动都往外报使用情况，这一版起不报了。开着 `console` 的，RocketMQ 控制台重建一次：它的镜像自带一个账号，口令写死在公开的源码里，能打开它的管理接口，这一版起把那些接口关掉。开着 `storage`、`kibana` 的，RustFS、Kibana 也各重建一次：以前一个会去网上查新版本，一个会去厂商那里取插件目录，这一版起都不去了。

### 1.5.0（2026-12-31）：管理后台

- 多了可选分组 `web`：管理后台与它的 https 入口，和 9 个服务起在同一台机器上，网关不再对外。另外，浏览器可以单独用一个域名，证书也可以换成正式的，不开这个分组也能用。
- 自动补上的键：服务器参数文件里的 `MW_PUBLIC_HOST`、`MW_PUBLIC_HOST_ADDRESS`、`MW_WEB_PORT`，前两个空着，和以前一样；环境参数文件里的 `GITHUB_ADMIN_WEB_URL`，没开这个分组时是空的。
- 要你做的：`MW_PROFILES` 没写 `all` 的，不用做什么，想要它就照上文“开 `web`”做。写的是 `all` 的，**重跑之前**先定下来：重跑以后，登录回调与网关许的来源都换成管理后台的地址，所以要接着把它起起来，占端口 443（NAS 是 10443）；不想要就先把 `all` 换成现在用的几个分组。自己填过 `GITHUB_GATEWAY_PUBLIC_URL`、`GITHUB_ADMIN_WEB_ORIGINS` 的，重跑会停下来点名，不会盖掉。
- 要重启的：Keycloak 与 OpenBao 的容器会各重建一次，那一会儿登录不了，几分钟内自己恢复；开着监控的，Prometheus 也重建一次；开着 `storage` 的，RustFS 重启一次。开了 `web` 的，9 个服务重启一次；没开的不用。以前换过这台机器的地址、又开着 `storage` 的，RustFS 用的还是写着旧地址的证书，这次也一起换上。

### 1.4.0（2026-12-31）：RAG 引擎

- 多了可选分组 `engine`：RAG 引擎、文字识别（OCR）和它们的入口，与 9 个服务起在同一台机器上。以前要照 rag 仓库的说明另外部署，地址自己填。
- 自动补上的键：服务器参数文件里的 `MW_RAG_ENGINE_PORT`、`MW_KEYCLOAK_PROMETHEUS_SECRET`；环境参数文件里的 `GITHUB_RAG_OCR_KEY`、`GITHUB_NEO4J_URL`、`GITHUB_NEO4J_PASSWORD`、`GITHUB_RAG_ENGINE_MODEL_KEY`，后三个没开这个分组时是空的。
- 要你做的：`MW_PROFILES` 没写 `all` 的，不用做什么，想要它就照上文“开 `engine`”做。写的是 `all` 的，**重跑之前**先定下来：x86_64 的机器重跑以后，rag 会去连这台机器上的引擎，所以要接着把引擎起起来，以前传过文件的还要给集合加一栏，不加，新文件一份也传不进去，都照“开 `engine`”做；不想起就先把 `all` 换成现在用的几个分组。ARM 的机器必须换，不换会停下来说明。连着别处的引擎、自己填过 `GITHUB_RAG_ENGINE_URL` 的，重跑会停下来点名，不会盖掉。
- 要重启的：开了的是 rag。没开的不用。

### 1.3.0（2026-12-31）：监控

- 分组 `monitoring` 从一个日志库变成整套监控：多了采集器、Jaeger、Prometheus 与 Grafana，9 个服务的日志、链路与指标都能在 Grafana 里看。没开这个分组的不用管。
- 自动补上的键：服务器参数文件里 `MW_OTLP_PORT`、`MW_GRAFANA_PORT`、`MW_JAEGER_PORT` 三个端口，它们的内存，还有 `MW_GRAFANA_PASSWORD`、`MW_OTLP_TOKEN`、`MW_ACTUATOR_TOKEN`；环境参数文件里的 `GITHUB_OTLP_URL`、`GITHUB_OTLP_TOKEN`。
- 要你做的：没开 `monitoring` 的，不用做什么。`MW_PROFILES` 写着 `monitoring` 或 `all` 的，重跑就会多起六个容器，内存上限多约 3.7 GB，多占端口 4318、3000、16686（NAS 是 14318、13000、16686）；不想要的，先照上文“关 `monitoring`”去掉它，写的是 `all` 的换成现在用的几个分组。要用的，照上文“开 `monitoring`”做：手填过 `GITHUB_ACTUATOR_TOKEN` 的先处理，再给服务叠上 `compose.monitoring.yaml`。不能上网的机器，开着这一组的先重新 `images save`、`images load`：多了几个镜像，没导入的 `up` 会停下来点名。
- 要重启的：叠上 `compose.monitoring.yaml` 时 9 个服务会重建一次。没叠的不用重启，运维令牌发布以后就生效。

### 1.2.0（2026-12-30）：模型网关

- 多了可选分组 `ai`：千问、DeepSeek 与嵌入模型都经过自己的 LiteLLM，上游密钥只放在它那里。不开就不用管，这几家的地址与密钥照旧由你填。
- 自动补上的键：服务器参数文件里它的端口、内存、口令与访问密钥，两家上游的接口基址 `MW_QWEN_BASE_URL`、`MW_DEEPSEEK_BASE_URL`，还有等你填的 `MW_QWEN_API_KEY`、`MW_DEEPSEEK_API_KEY`；环境参数文件里的 `GITHUB_AI_MODEL_CATALOG_URL`、`GITHUB_AI_MODEL_CATALOG_KEY`、`GITHUB_AI_MODEL_CONSOLE_URL`。PostgreSQL 里多一个空库 `litellm`。
- 要你做的：不开这个分组，不用做什么。`MW_PROFILES` 写的是 `all` 的，重跑就会开它：多一个容器，内存上限 1.5 GB，占端口 4000（NAS 是 14000）；不想开，先把 `all` 换成现在用的几个分组。要开的，先照上文“加一个可选分组”里的“开 `ai`”做；自己给 ai 配过 `AI_MODELCONTROLPLANE_*` 的，重跑以后删掉手配的。以前给 `GITHUB_GOOGLE_API_KEY` 随便填过一个值的，现在可以清空：空着 ai-agent 也起得来。
- 要重启的：不开这个分组的不用；开了的是 ai、ai-agent、rag。

### 1.1.0（2026-12-30）：图库、对象存储、日志库

- 多了四个可选分组：`graph`、`storage`、`monitoring`、`kibana`。不开就不用管。
- 自动补上的键：服务器参数文件里这四组的端口、内存与口令；环境参数文件里的 `GITHUB_RUSTFS_URL`、`GITHUB_AI_STORAGE_ENCRYPTION_KEY`、`GITHUB_AI_STORAGE_ALLOWED_ORIGINS`。
- 要你做的：没有给 ai 手配过 `AI_STORAGE_KEK_B64` 的，不用做什么。手配过的（写在叠加进 `compose.override.yaml` 的文件里，或者自己加进了 Kubernetes 的 Secret），**重跑之前**先把在用的 `AI_STORAGE_KEK_B64`、`AI_STORAGE_ALLOWED_ORIGINS` 分别写进环境参数文件的 `GITHUB_AI_STORAGE_ENCRYPTION_KEY`、`GITHUB_AI_STORAGE_ALLOWED_ORIGINS`，重跑以后再删掉手配的。不先写回去，换上的是新生成的密钥，后台存过的存储凭据就解不开了。`AI_STORAGE_KEK_ID` 不是 `v1` 的，这个变量继续自己给。
- 要重启的：ai，它的环境变量多了这两项。不用后台“文件存储”的，可以等下次一起。

### 1.0.0（2026-12-30）：安装镜像、证书自动续签

- 多了安装镜像，只装了 Docker 的服务器也能一条命令装好；OpenBao 的监听证书由证书代理自己续签。
- 自动补上的键：服务器参数文件里的 `MW_OPENBAO_AGENT_MEMORY`。
- 要你做的：用 root 重跑一次，把证书代理登记上。之后不用再每周跑一次 `up`，为它设的定时任务可以撤掉。不用 root 的，照 [TLS 与身份](README.identity.md)的“Terraform 与身份登记”单独登记。
- 要重启的：不用。OpenBao 的容器会重建一次，自己解封。
