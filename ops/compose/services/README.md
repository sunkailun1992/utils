# 在服务器上用 Compose 跑 9 个服务

在一台 Linux 服务器上把 gateway、user、message、report、mcp、ai、ai-agent、ai-memory、rag 各跑一个副本。服务的引导配置随 [镜像](../../image/README.md) 带着连 Nacos 的缺省值（见 [环境配置入口规范](../../../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)），这里不靠它：连哪个环境、用哪个账号都显式给，漏给了容器就不启动应用，免得悄悄连到缺省的那个环境。中间件由 [`../middleware`](../middleware/README.md) 负责，可以在同一台机器，也可以在别的机器；集群里部署用 [`ops/k8s/fleet`](../../k8s/fleet/README.md) 的 chart。

服务器上只需要 Docker Engine、`docker compose`（v2 或更新的大版本）和三样东西：这个目录里的 `compose.yaml`、服务的环境变量文件、服务身份目录。后两样用下面的命令在有仓库检出的机器上生成，不在同一台就拷过去。

## 由安装命令起的

和中间件放在同一台机器上的，[安装命令](../../installer/README.md)写了 `--images` 就会连它们一起起好，“第一次部署”和三节“带上……”里的步骤都不用做。以后换端口、加分组、升级，是改工作目录里的参数文件再重跑，见[装好以后要调整什么](../middleware/README.adjust.md)。和自己起的不同的是这几处：

- 目录是 `<工作目录>/services`，用 root 在那里敲 `docker compose`。
- 那里的 `.env` 有一段由它写，从 `# >>> fleet-installer` 到 `# <<< fleet-installer`，每次重跑都重写。要改其中一项，写在这一段外面，同名的以外面的为准。
- 镜像记在 `<工作目录>/images.env`。升级一个服务是改那里的一行再重跑，不是改 `.env`。以前用 `FLEET_IMAGE_REGISTRY`、`FLEET_IMAGE_TAG` 写整套镜像的，把那两行删掉再交给它，不删会停下来说明。
- Nacos 的配置或者信任的 CA 变了，重跑时它把 9 个服务各重建一遍。灰度实例它不动，还在用旧配置的会点名，照“换私有值之后要重启谁”点名重建。
- 没有引擎时就传过文件的，开了 `engine` 以后，“带上 RAG 引擎”里 `sparse_index` 那两步还是要你做。

## 开始之前

- 中间件已经起来，这个环境已经置备好：库、消息队列的主题与账号、Nacos 的命名空间与账号、Keycloak、OpenBao，两个分组的 Nacos 配置都已发布。全新的机器用 `ops/scripts/fresh_environment.py` 一次做完。
- 环境参数文件里的地址从容器里连得上，不能是 `localhost`：容器里那是它自己。
- 发布策略文件时，这个环境的 `GITHUB_FLEET_HTTP_ANONYMOUS_PROBES` 是 `true`。没开的话，健康检查一直得到 403，第一个服务就等不到健康。它只放行存活与就绪两个探针路径，别的路径照样要客户端证书。
- 服务器的时钟是准的。证书与令牌都按时间校验，差得多了服务起不来。

## 第一次部署

下面用 `/srv/fleet` 当存放目录，换成别的绝对路径也行。先建好并归部署的人所有：`sudo install -d -o "$(id -un)" /srv/fleet`。前两步在 utils 仓库根目录执行。

用 root 跑过 `fresh_environment.py` 的服务器不用做前三步，东西都在它的工作目录里（那个目录只有 root 进得去，下面的命令也用 root 跑）：`services/` 是这个目录的副本，第 4 步的 `.env` 写在那里；后三个路径依次是 `<工作目录>/service-env/compose`、`<工作目录>/identity`、`<工作目录>/data/public/bootstrap-ca.pem`。

1. 裁出每个服务的环境变量文件，得到 `common.env` 与 9 个 `<服务>.env`，中间件开着监控的还有一个 `monitoring.env`，开着 `engine` 的还有三份 `rag-*.env`，里面都有口令。

   ```bash
   python3 ops/scripts/provision_env.py service-env --env "<环境名>" --env-file "<环境参数文件>" \
     --format compose --bootstrap approle \
     --trust-bundle "<中间件数据根>/public/trust-bundle.pem" --out /srv/fleet/service-env
   ```

2. 登记服务身份。容器里的用户是 10001，写成别的属主服务读不到，所以要用 root 跑：

   ```bash
   sudo python3 ops/openbao/enroll_service.py --trust-domain "<环境名>" \
     --service gateway user message report mcp ai ai-agent ai-memory rag \
     --identity-root /srv/fleet/identity --owner 10001:10001 \
     --addr "https://<OpenBao 主机>:<端口>" \
     --ca-file "<中间件数据根>/public/trust-bundle.pem" --token-file "<管理员令牌文件>"
   ```

   可以重复跑：还能用的凭据不换，只补没有的、已经失效的。要把这个目录拷到别的机器时，用 root 的 `rsync -a` 或 `tar -p`：服务会核对权限，目录必须是 0700、凭据必须是 0600。

3. 放好 JVM 要额外信任的 CA，一般就是 Keycloak 服务器证书的签发者，中间件把它导出在 `<中间件数据根>/public/bootstrap-ca.pem`。中间件就在这台机器上的，第 4 步直接写那个路径，以后换了证书不用再拷；在别的机器上的，拷一份过来，权限设成 0644，10001 要读得到，那边换了证书就重新拷。Keycloak 用的是公共 CA 时也要给一个文件，放那家 CA 的根证书即可；空文件会让容器起不来。

4. 在 `compose.yaml` 旁边写 `.env`（值里没有口令，也不进仓库）：

   ```dotenv
   FLEET_IMAGE_REGISTRY=<仓库前缀>
   FLEET_IMAGE_TAG=<标签>
   FLEET_SERVICE_ENV_DIR=/srv/fleet/service-env
   FLEET_IDENTITY_ROOT=/srv/fleet/identity
   FLEET_EXTRA_CA_FILE=<中间件数据根>/public/bootstrap-ca.pem
   ```

   中间件给了公开域名（`MW_PUBLIC_HOST`）的再加一行 `FLEET_EXTRA_HOST=<公开域名>:host-gateway`：服务按这个名字连 Keycloak 与对象存储，这样就走这台机器自己，不等域名解析，也不绕外网。中间件在别的机器上，或者它的 `MW_BIND_ADDRESS` 写了具体地址的，把 `host-gateway` 换成那个地址。

5. 启动：

   ```bash
   docker compose config --quiet
   docker compose up --detach --wait --wait-timeout 600
   docker compose ps
   ```

   第一条只核对参数给齐了没有。第二条按依赖顺序起，前一批健康了才起下一批，网关也健康了才返回；某个服务一直不健康，或者反复重启满 10 分钟，命令会报错停下，看它的日志，改好后重跑同一条。不给 `--wait-timeout` 的话，遇上反复重启的服务会一直等下去。

shell 里的同名变量优先于 `.env`。

## 选镜像

`FLEET_IMAGE_REGISTRY` 与 `FLEET_IMAGE_TAG` 是 9 个服务共用的前缀与标签，适合同一次构建出来的一套镜像。GHCR 上的 9 个镜像各有各的版本，没有公共的标签，按摘要逐个指定，写进 `.env`：

```dotenv
FLEET_USER_IMAGE=ghcr.io/<属主>/user@sha256:<摘要>
FLEET_AI_AGENT_IMAGE=ghcr.io/<属主>/ai-agent@sha256:<摘要>
```

变量名是服务名转大写、连字符换成下划线。给了的服务用它，没给的仍按前缀加标签；9 个都给了，那两项就可以不写。摘要从哪里查、部署前怎么核对来源证明见 [服务镜像](../../image/README.md)。仓库是私有的时先 `docker login`。

服务器连不到镜像仓库的，由安装命令起的见[安装镜像](../../installer/README.md)的“不能上网的服务器”；自己起的，在能联网的机器上按摘要拉下来（架构与服务器不同要加 `--platform`），`docker tag` 成同一个前缀与标签，`docker save` 成文件带过去 `docker load`，`.env` 里写这个前缀与标签。这时不要按摘要引用：有的镜像存储在导入后不保留仓库摘要。带 RAG 引擎的还要多带四个：`rag-engine` 与 `rag-ocr` 照样 tag 成这个前缀与标签，不用另写变量；入口用的 Envoy 与证书代理用的 OpenBao，引用写在 `compose.engine.yaml` 里，导进去以后用 `FLEET_RAG_ENGINE_ENVOY_IMAGE`、`FLEET_RAG_ENGINE_AGENT_IMAGE` 按标签指过去。带管理后台的多带一个 `admin-web`，同样 tag 成这个前缀与标签。

## 带上监控

中间件开了分组 `monitoring` 的，再叠一份 `compose.monitoring.yaml`，服务的日志、链路与指标才进得了监控；没叠的照常跑，只是那边查不到。在 `.env` 里加两行，再跑一次“第一次部署”第 5 步的 `up`，9 个容器会重建：

```dotenv
COMPOSE_FILE=compose.yaml:compose.monitoring.yaml
FLEET_LOG_DIR=<中间件数据根>/service-logs
```

- 有 `compose.override.yaml` 的，把它接在 `COMPOSE_FILE` 最后：写了这一行，Compose 就不再自动叠它。
- 服务改接进中间件的网络，Prometheus 才抓得到没有发布的管理端口。所以中间件要在同一台机器上，先于服务起来；它的 `MW_PROJECT` 改过的，把 `FLEET_MIDDLEWARE_NETWORK` 写成 `<MW_PROJECT>_default`。
- 每个容器另写一份给采集容器读的 JSON 日志，每个最多占约 50 MB。进得了日志库的有时间、级别、链路号、一句写法固定的摘要，以及请求与响应里筛过的内容：只留分页、结果码这类公共字段，别的都删掉，规则见 [fleet-observability](../../../fleet-observability/README.md) 的“HTTP合同”；调模型只记用了哪个提示词、多少字，不记内容。它们留 30 天多一点，拿着 Grafana 口令的人都看得到。日志原文不在里面，照旧用 `docker compose logs` 看。
- 在哪里看、告警怎么通知到人，见[中间件说明](../middleware/README.md)的 Grafana 一节。

## 带上 RAG 引擎

中间件开了分组 `engine` 的，再叠一份 `compose.engine.yaml`，在同一台机器上起 RAG 引擎、它的文字识别（OCR）和入口。对话查知识库、收 PDF 与图片、知识图谱都靠它。只有 x86_64 的镜像，内存上限一共约 3.75 GB。

1. 在 `.env` 里加这几行。还要监控的，`COMPOSE_FILE` 最后再接上 `:compose.monitoring.yaml`；有 `compose.override.yaml` 的也接在最后，写了这一行，Compose 就不再自动叠它。摘要的查法见“选镜像”：

   ```dotenv
   COMPOSE_FILE=compose.yaml:compose.engine.yaml
   FLEET_RAG_ENGINE_IMAGE=ghcr.io/<属主>/rag-engine@sha256:<摘要>
   FLEET_RAG_OCR_IMAGE=ghcr.io/<属主>/rag-ocr@sha256:<摘要>
   FLEET_RAG_ENGINE_AGENT_DIR=<中间件数据根>/agents/rag-engine
   FLEET_TRUST_BUNDLE_FILE=<中间件数据根>/public/trust-bundle.pem
   ```

2. 再跑一次“第一次部署”第 5 步的 `up`。没有引擎时就传过文件的（Word 与 Excel 收得进去），起来以后马上跑这一条，给已有的集合加上稀疏向量那一栏。没跑之前，新文件一份也传不进去；这期间失败的，跑完到页面上点重试：

   ```bash
   docker compose exec rag-engine python -m rag_engine.sparse_index prepare --apply
   ```

3. rag 是没有引擎时就在跑的，`docker compose restart rag`，它才会去连。
4. 核对。照 rag 走的路连一次，看别的服务是不是进不去、图片里的字认不认得出、图库查不查得到、上一条要不要跑；不写数据，不调模型：

   ```bash
   sudo python3 ops/scripts/check_engine.py --env "<环境名>" --env-file "<环境参数文件>" \
     --identity-root /srv/fleet/identity --public "<中间件数据根>/public"
   ```

   没有仓库检出的，用安装镜像跑同一个程序，后面的参数一样：

   ```bash
   docker run --rm --network host -v "<工作目录>:<工作目录>:ro" --entrypoint python3 \
     "ghcr.io/<属主>/fleet-installer:<版本>" /opt/fleet/ops/scripts/check_engine.py --env "<环境名>" …
   ```

5. 没有引擎时就传过文件的，每个知识库再补一遍，这一会儿别上传。不补的话，这个知识库查不了：

   ```bash
   docker compose exec rag-engine python -m rag_engine.sparse_index backfill \
     --tenant "<租户编号>" --knowledge-base "<知识库编码>" --apply --writers-paused
   ```

   要知识图谱的，再到后台的知识图谱页点“重新构建图谱”。

- 入口是 `rag-engine-envoy`，发布在 18091：它看调用方的证书，只放 rag 进去，监控只拿得到指标。引擎与 OCR 没有发布端口。
- `docker compose ps` 里 `rag-engine` 不健康，多半是图库连不上：检索与解析照常能用，图谱用不了，它自己会一直重试。
- 引擎与 rag 各有各的版本，升级前先看 rag 仓库的 `engine/README.md`。升级引擎是改 `FLEET_RAG_ENGINE_IMAGE`，再跑不带服务名的 `up`：入口与证书代理的配置由引擎镜像写出来，只点名 `rag-engine` 的话，它们还是旧的。

## 带上管理后台

中间件开了分组 `web` 的，再叠一份 `compose.web.yaml`，在同一台机器上起管理后台。它是一个 nginx：给页面，把登录与接口转给网关。浏览器只打开它，走 https。内存上限 128 MB，x86_64 与 ARM 都有镜像。

1. 在 `.env` 里加这几行。还要 RAG 引擎、监控的，`COMPOSE_FILE` 后面接着写；有 `compose.override.yaml` 的也接在最后，写了这一行，Compose 就不再自动叠它。摘要的查法见“选镜像”：

   ```dotenv
   COMPOSE_FILE=compose.yaml:compose.web.yaml
   FLEET_ADMIN_WEB_IMAGE=ghcr.io/<属主>/admin-web@sha256:<摘要>
   FLEET_WEB_TLS_DIR=<中间件数据根>/tls/web
   FLEET_GATEWAY_PUBLISH=127.0.0.1:7100
   ```

   最后一行不能漏：叠上它以后，网关采信转来的来源地址，7100 还对外开着的话，绕过后台就能冒充任何来源。中间件的 `MW_WEB_PORT` 不是 443 的（NAS 缺省是 10443），再加一行 `FLEET_WEB_PUBLISH=<那个端口>`。

2. 再跑一次“第一次部署”第 5 步的 `up`，然后 `docker compose restart` 其余的服务：对外的地址变了，它们启动时才读。
3. 核对。从对外的口走一遍浏览器会走的路，看页面与每个子应用打不打得开、没登录的接口放不放、点登录会不会到这个环境的登录页、网关自己的端口是不是关上了；不登录，不写数据，域名还没解析过来也能跑。网关在宿主机上不是 7100 的，后面加 `--gateway-port <端口>`：

   ```bash
   sudo python3 ops/scripts/check_web.py --env "<环境名>" --env-file "<环境参数文件>" --public "<中间件数据根>/public"
   ```

   没有仓库检出的，用安装镜像跑，写法同上一节的第 4 步，程序换成 `check_web.py`。

4. 打开环境参数文件里的 `GITHUB_ADMIN_WEB_URL`。第一次打开的电脑先导入 `<中间件数据根>/public/bootstrap-ca.pem`，或者[换成正式证书](../middleware/README.adjust.md#换成正式证书)。

- 换了证书不用重启它，每次握手现读。
- 它与网关各有各的版本。升级改 `FLEET_ADMIN_WEB_IMAGE`，再跑“日常操作”里升级一个服务的那条命令，服务名是 `admin-web`。
- 前面再放一层反向代理也打得开，但没登录的请求会全都算在那一层一个来源上限流：它只认直接连过来的地址。

## 对外提供服务

网关的 7100 是明文 HTTP，登录令牌也从这里过，而登录 Cookie 只在 https 下生效（浏览器在服务器本机上用 `localhost` 打开时除外）。要给别的机器用，前面要有一层终止 TLS 的。带上管理后台的，它就是这一层，下面的不用做；用自己的反向代理的：

1. 代理把 `Forwarded` 与 `X-Forwarded-For`、`X-Forwarded-Proto`、`X-Forwarded-Host`、`X-Forwarded-Port` 都换成自己的值，不能在客户端带来的值后面追加：网关取的是第一个地址，客户端能自己写。上传接口单个文件最大 1 GiB、最长等 590 秒，代理的上限要放得下。
2. 让网关采信代理写的头，缺省是不采信的。不开的话，登录回调会拼成 http 的内部地址，没登录的请求也全都算在代理一个来源上限流。写进 `compose.yaml` 旁边的 `compose.override.yaml`：

   ```yaml
   services:
     gateway:
       environment:
         SERVER_FORWARDHEADERSSTRATEGY: native
   ```

3. `.env` 里用 `FLEET_GATEWAY_PUBLISH` 只绑到代理够得着的地址，例如 `127.0.0.1:7100`。Docker 发布的端口不受 ufw 规则管，绑到全部网卡就等于绕过代理对外开放。
4. 环境参数文件里的 `GITHUB_GATEWAY_PUBLIC_URL` 与 `GITHUB_ADMIN_WEB_ORIGINS` 写成对外的 https 地址，重跑 `ops/keycloak/apply_env.py` 登记登录回调，再渲染、发布 Nacos 配置，最后 `docker compose restart`。用 `fresh_environment.py` 置备的环境，重跑同一条命令就包含了前三件事；9 个服务也由它起的，四件都包含了。

`GITHUB_GATEWAY_PUBLIC_URL` 从容器里也要连得上、证书要被信任：对话里带附件时，ai 按附件上的网关对外地址去取文件。域名解析不到内网入口时用 `FLEET_EXTRA_HOST=<域名>:<地址>`，代理在本机时地址写 `host-gateway`；证书由私有 CA 签发时，把那张 CA 也加进 `FLEET_EXTRA_CA_FILE`。

## 日常操作

| 要做的事 | 命令 |
|---|---|
| 看状态 | `docker compose ps` |
| 看日志 | `docker compose logs --follow --tail 200 <服务>` |
| 看健康检查为什么不过 | `docker inspect --format '{{json .State.Health}}' "$(docker compose ps --quiet <服务>)"` |
| 升级一个服务 | 改 `.env` 里它的镜像，再 `docker compose up --detach --wait --wait-timeout 600 <服务>`；由安装命令起的，改 `images.env` 里的再重跑 |
| 回滚 | 把镜像改回原来的摘要，同上。表结构由服务启动时的 Flyway 迁移，不会跟着退回去 |
| 某个服务起不来，先让网关能用 | `docker compose up --detach --no-deps gateway` |
| 停掉 | `docker compose down`，有灰度实例在跑时用 `docker compose --profile canary down`。身份目录与参数文件都在宿主机上，不受影响 |

每个服务只有一个正常实例，升级时它会中断到新容器就绪为止。ai 要用 ai-agent 的新接口时，先升 ai-agent，再升 ai。

### 灰度：先让一部分人用新版本

同一个服务再起一个灰度实例，网关按 Nacos 里的 `canary.yaml` 决定谁走它，其余人照旧用正常实例。网关以外的 8 个服务都能这样起；谁走灰度、灰度请求在服务之间怎么走，见 [灰度规范](../../../docs/ai-coding/CANARY_SPEC.md)。以 message 为例：

1. message 收消息，起之前先把它的灰度消费组的起点设到最新，再记下死信现在有多少条，命令见 [中间件说明](../middleware/README.md)「灰度消费组」。其余 7 个服务现在都不收消息，没有这一步，第 3、6 步里说到消费组和死信的地方也跳过。
2. 在 `.env` 里写新版本的镜像，起灰度实例。`--no-deps` 是为了不动正在跑的正常实例：

   ```dotenv
   FLEET_MESSAGE_CANARY_IMAGE=ghcr.io/<属主>/message@sha256:<新版本的摘要>
   ```

   ```bash
   docker compose --profile canary up --detach --no-deps --wait --wait-timeout 600 message-canary
   ```

   这时还没有请求过去。镜像忘了写，这一步会报拉不到 `fleet_message_canary_image-is-not-set`。

3. 登记：确认 message 的正常消费组没有积压；在环境参数文件里先把服务名写进 `GITHUB_CANARY_SERVICES`，渲染、发布 Nacos 配置（步骤见 [`ops/README.md`](../../README.md)）；再写走灰度的登录名 `GITHUB_CANARY_USERS` 或百分比 `GITHUB_CANARY_PERCENT`，再发布一次。发布后立刻生效，不用重启。
4. 有问题：清空名单、百分比改回 0 并发布，新的请求马上全部回到正常实例。
5. 没问题就转正：把 `FLEET_MESSAGE_IMAGE` 改成同一个摘要，按上表升级 message。
6. 收回灰度实例：清空名单和百分比并发布；从 `GITHUB_CANARY_SERVICES` 去掉并发布；等灰度消费组没有积压，过 2 分钟再看一次仍没有；死信比第 1 步记的多，就是有消息没处理成，查明原因、人工补上；最后停掉容器：

   ```bash
   docker compose --profile canary rm --stop --force message-canary
   ```

第 6 步的顺序不能换：先停实例、后改配置的话，被分到灰度的人会一直收到 503；灰度消费组没处理完就停，剩下的灰度消息没有实例会处理。

### 换私有值之后要重启谁

| 换了什么 | 之后怎么做 |
|---|---|
| 服务进程环境里的值：Nacos 应用账号、Keycloak 客户端密钥、模型密钥等 | 重跑第 1 步，再重跑第 5 步的 `up`。Compose 只重建变量有变化的容器：`common.env`、`monitoring.env` 变了是 9 个，`<服务>.env` 变了是那一个，`rag-*.env` 变了是 RAG 引擎那几个 |
| Nacos 配置里的值：数据库、Redis、RocketMQ 的口令与各组件地址 | 重新渲染并发布，再 `docker compose restart`。连接在启动时建立，用到它的服务都要重启 |
| 服务身份的凭据 | 重跑第 2 步并加 `--rotate`，不用重启。服务平时拿手里的证书续期，只有证书没了或过期才用到凭据 |
| 额外信任的 CA | 换掉那个文件，再 `docker compose restart`。入口脚本每次启动都重新并入 |
| 管理后台的证书 | 不用重启 |

`docker compose up` 与 `docker compose restart` 都管不到灰度实例，有灰度实例在跑时要另外点名：

```bash
docker compose --profile canary up --detach --no-deps --wait --wait-timeout 600 <服务>-canary
docker compose --profile canary restart <服务>-canary
```

## 参数

| 变量 | 缺省 | 说明 |
|---|---|---|
| `FLEET_IMAGE_REGISTRY` | 必填 | 9 个镜像共同的前缀：仓库地址加路径，全小写，不带协议，不以斜杠结尾 |
| `FLEET_IMAGE_TAG` | 必填 | 9 个镜像共同的标签 |
| `FLEET_SERVICE_ENV_DIR` | 必填 | 第 1 步的产物目录，绝对路径 |
| `FLEET_IDENTITY_ROOT` | 必填 | 第 2 步的身份根目录，绝对路径，挂到容器的 `/identity` |
| `FLEET_EXTRA_CA_FILE` | 必填 | JVM 要额外信任的 CA 证书，PEM，可以有几张，每张都要有 CN；绝对路径 |
| `FLEET_LOG_DIR` | 带监控时必填 | 中间件数据根下的 `service-logs`，绝对路径，挂到容器的 `/logs`。目录由中间件建好 |
| `FLEET_MIDDLEWARE_NETWORK` | `fleet-mw_default` | 带监控时接进的那个网络，由中间件建 |
| `FLEET_<服务>_IMAGE` | 无 | 某个服务的完整镜像引用，见上文 |
| `FLEET_<服务>_CANARY_IMAGE` | 无 | 某个服务灰度实例的完整镜像引用，见“灰度”；不会退回正常实例的那一版 |
| `FLEET_GATEWAY_PUBLISH` | `7100` | 网关在宿主机上的发布口，可以写成“绑定地址:端口”。带管理后台的要写成 `127.0.0.1:7100` |
| `FLEET_WEB_TLS_DIR` | 带管理后台时必填 | 管理后台的证书与私钥所在的目录，中间件数据根下的 `tls/web`，绝对路径 |
| `FLEET_ADMIN_WEB_IMAGE` | 无 | 管理后台的完整镜像引用；不给就按共同的前缀加标签 |
| `FLEET_WEB_PUBLISH` | `443` | 管理后台在宿主机上的发布口，可以写成“绑定地址:端口”。端口要和中间件 `.env` 的 `MW_WEB_PORT` 相同。只开在一个地址上的，`FLEET_EXTRA_HOST` 里的 `host-gateway` 也换成那个地址：对话里带附件时，ai 从容器里去连它 |
| `FLEET_SERVICE_MEMORY` | `1536m` | 每个容器的内存上限，rag 以外的 8 个服务和它们的灰度实例都按它算。堆占一半，另一半要装得下元空间、代码缓存、线程栈与直接内存，估算共 702 MiB，所以不要低于 `1408m`。上限不是预留：端到端里起来几分钟、跑完一遍灰度，六套部署里各服务最多用到 472–754 MiB，只有 message 有一次到 879 MiB，之后随用量涨。带上监控时每个容器多一个链路代理，只量过 user：起来几分钟后用到 636–704 MiB；带着它就别低于缺省的 `1536m` |
| `FLEET_TMP_SIZE` | `256m` | `/tmp` 内存盘的大小，用掉的部分算在内存上限里 |
| `FLEET_RAG_MEMORY`、`FLEET_RAG_TMP_SIZE` | `1536m`、`256m` | rag 和它的灰度实例单独的两项，内存的下限同上。它收上传文件，临时副本写在 `/tmp`，单个文件最大 1 GiB，要收大文件时两个一起调大 |
| `FLEET_RAG_ENGINE_AGENT_DIR` | 带引擎时必填 | 引擎的证书代理登录 OpenBao 用的凭据目录，中间件数据根下的 `agents/rag-engine`，绝对路径 |
| `FLEET_TRUST_BUNDLE_FILE` | 带引擎时必填 | 中间件数据根下的 `public/trust-bundle.pem`，绝对路径 |
| `FLEET_RAG_ENGINE_IMAGE`、`FLEET_RAG_OCR_IMAGE` | 无 | 引擎与 OCR 的完整镜像引用；不给就按共同的前缀加标签 |
| `FLEET_RAG_ENGINE_ENVOY_IMAGE`、`FLEET_RAG_ENGINE_AGENT_IMAGE` | 编排里写的，带摘要 | 入口用的 Envoy 与证书代理用的 OpenBao。镜像是导入的、只能按标签引用时才写，见“选镜像” |
| `FLEET_RAG_ENGINE_PUBLISH` | `18091` | 引擎的入口在宿主机上的发布口，可以写成“绑定地址:端口”。端口要和中间件 `.env` 的 `MW_RAG_ENGINE_PORT` 相同 |
| `FLEET_RAG_ENGINE_MEMORY`、`FLEET_RAG_OCR_MEMORY` | `1536m`、`2g` | 引擎与 OCR 的内存上限 |
| `FLEET_EXTRA_HOST` | 无 | 把一个域名指到指定地址，写成“域名:地址”。容器里解析不了 Keycloak 等组件的域名，或要让它指到内网入口时用；中间件给了公开域名的就写它，见“第一次部署”第 4 步 |
| `FLEET_TZ` | `Asia/Singapore` | 时区 |
| `FLEET_CONFIG_REVISION` | 无 | 服务启动时才读的配置与 CA 的指纹，写成容器的标签，变了 Compose 就重建容器。由安装命令写，自己起的不用给 |

别的改动写进旁边的 `compose.override.yaml`，Compose 会自动叠加上去（`.env` 里写了 `COMPOSE_FILE` 的，要自己接在它后面）：多指几个域名、换 JVM 参数、把链路报给别处的采集器（变量见 [服务镜像](../../image/README.md)）。叠加按服务名对应，灰度实例是另一个服务 `<服务>-canary`，要它也用上就照样再写一份。

要给某个服务加第 1 步的产物里没有的私有值，写进另一份 0600 的文件，值用单引号括起来，再在 `compose.override.yaml` 里加上它；叠加文件里的 `env_file` 是追加，原来那两份照样读。例如中间件没开分组 `ai`、后台的模型目录要读别处的模型网关，就给 ai 加 `AI_MODELCONTROLPLANE_APIBASEURL`、`AI_MODELCONTROLPLANE_APIKEY`、`AI_MODELCONTROLPLANE_CONSOLEBASEURL`，三个一起给：

```yaml
services:
  ai:
    env_file:
      - /srv/fleet/ai-extra.env
```

存储控制台的 `AI_STORAGE_KEK_B64` 与 `AI_STORAGE_ALLOWED_ORIGINS` 由第 1 步的产物给，开了分组 `ai` 的那三个也是，都不用再这样加。以前加过的，先看[装好以后要调整什么](../middleware/README.adjust.md)的“每次升级要调整什么”，再重跑第 1 步。

## 起不来时先看这几处

- 日志里反复出现某个变量“没有给”：环境变量文件不是第 1 步生成的，或者拷漏了。
- `不存在（本服务还没登记？）`、`的权限是 …，应为 …`：身份目录没登记到这个服务，或者拷贝时丢了属主与权限。
- 健康检查一直是 403：匿名探针开关没开，见“开始之前”。
- 报 `monitoring.env` 找不到：叠了 `compose.monitoring.yaml`，中间件却没开分组 `monitoring`，或者开了以后没有重跑第 1 步。`rag-engine.env` 找不到也一样，看的是 `compose.engine.yaml` 与分组 `engine`。报找不到网络：中间件还没起，或者它的 `MW_PROJECT` 改过。
- 说 `rag-engine-agent` 不健康：引擎的证书代理登录不上 OpenBao，照 [TLS 与身份](../middleware/README.identity.md)的“出了问题”重新登记。
- 中间件在同一台机器上却连不上：宿主机的防火墙拦了从 Docker 网桥过来的连接，放行中间件的端口。
- 登录后跳回 http 的内部地址，或者一登录就又变成没登录：带着管理后台的，跑一遍它那一节的核对；用自己的反向代理的，见“对外提供服务”。
- 打开管理后台，页面有、接口都是 502：网关还没起来，看 `docker compose ps gateway`。

## 已知边界

- 9 个服务要在同一台机器上。服务之间按登记的容器地址直连，这个地址出了本机就不通。要拆到几台机器，得让每个服务登记宿主机的地址（`DUBBO_IP_TO_REGISTRY` 与 `SPRING_CLOUD_NACOS_DISCOVERY_IP`）并发布端口，这种部署没有验证过。
- 9 个容器用同一个用户、挂同一个身份目录，其中一个被攻破就能读到其余 8 个的凭据。集群里没有这个问题，每个 Pod 只拿得到自己的身份。
- 带上监控以后，9 个服务与中间件在同一个 Docker 网络里，也连得到那边没有发布、没有登录的端口，例如 Prometheus 的。
- 同一个服务的正常实例与灰度实例共用一份身份。两边恰好同时续期时，磁盘上可能留下不成对的证书与私钥：正在跑的进程用的是内存里那份，不受影响；下次启动会发现对不上，用凭据重新取一份。
- 管理后台在 CI 里用第一个管理员登录进去过，对话、传表格、检索与看图谱也都从它的地址走过，走的是接口：没有用真的浏览器，页面没有逐个打开。用自己的反向代理的那条路没有走过。
- RAG 引擎在 CI 里接的是一个假的模型服务，传表格、检索、生成图谱、对话里引用都走得通，真的模型效果怎样看不出来。PDF 与图片没有传过；“带上 RAG 引擎”第 5 步的补旧文件也没有走过。
- 宿主机重启后，容器各自拉起，不按依赖顺序；服务会自己重连，全部就绪比第一次启动慢一些。
- 进程起不来或参数没给齐时，Docker 会一直重试，间隔逐渐拉长。
- 容器日志由 Docker 保管，缺省不轮转。在服务器的 `/etc/docker/daemon.json` 里给日志驱动设 `max-size` 与 `max-file`。
