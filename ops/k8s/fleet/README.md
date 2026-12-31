# 服务的 Kubernetes 部署清单（Helm chart）

装 9 个 Java 服务：gateway、user、message、report、mcp、ai、ai-agent、ai-memory、rag。每个服务一个 Deployment 和一个同名的 ServiceAccount，要灰度时再多一个 `<服务>-canary` 的 Deployment；只有 gateway 有 Service。Nacos、PostgreSQL、Keycloak、OpenBao 这些中间件不在里面：它们在集群外（[`ops/compose/middleware`](../../compose/middleware/README.md)），服务按 Nacos 里登记的地址去连。没有集群的服务器用 [`ops/compose/services`](../../compose/services/README.md)。

要求 Kubernetes 1.34 以上。CI 用 Helm 4 检查；模板没用 Helm 4 独有的写法，但 Helm 3 没有测过。

| 文件 | 内容 |
|---|---|
| `values.yaml` | 全部参数，每一项是什么写在注释里 |
| `values.schema.json` | 键名、类型与格式的校验 |
| `templates/_validate.tpl` | 必填项与几条跨键的约定，缺什么一次列全 |
| `ci/` | 检查用的占位参数，不能拿来安装 |

## 装之前要有的

### 命名空间

一个命名空间只装一份：资源名就是服务名，OpenBao 也按“命名空间加服务名”认身份。

```bash
kubectl create namespace <命名空间>
kubectl label namespace <命名空间> pod-security.kubernetes.io/enforce=restricted
```

清单本来就满足 restricted 档，不打标签也能装；打上以后，不合规的改动会被集群当场拒绝。

### 中间件与这个环境的 Nacos 配置

已有中间件时按 [`ops/README.md`](../../README.md) 建好环境，`DEFAULT_GROUP` 与 `FLEET_SECURITY` 两个分组都渲染发布。新机器从零来，用 root 跑 `ops/scripts/fresh_environment.py` 一次做完：起中间件、建环境、发布配置、登记 OpenBao 的证书代理；带上下一节那几个 Kubernetes 认证参数时连 OpenBao 的认证方式也配好，“安装”里 `service-env` 的两份产物在它工作目录的 `service-env/k8s/` 下。

环境参数文件里有几个键和集群有关：

| 键 | 要求 |
|---|---|
| `GITHUB_FLEET_HTTP_ANONYMOUS_PROBES` | 必须是 `true`。kubelet 的探针带不了客户端证书，没打开时探针一直 403，Pod 永远不会就绪。改完重新发布 `FLEET_SECURITY` 分组，不用重启服务 |
| `GITHUB_*_HOST`、`GITHUB_KEYCLOAK_ISSUER_URI`、`GITHUB_OPENBAO_URI` 等地址 | 要从 Pod 里连得上，不能是 `localhost`，也不能是只在中间件主机上才解析得了的名字 |
| `GITHUB_GATEWAY_PUBLIC_URL` | 网关对外的地址，见“入口”。同样要从 Pod 里连得上：对话里带附件时，ai 按附件上的网关对外地址去取文件。`fresh_environment.py` 第一次生成时按中间件主机的 7100 填，装进集群时要用 `--set` 换掉。中间件别开分组 `web`：开了它，这个键和下一个都固定是那台机器上管理后台的地址 |
| `GITHUB_ADMIN_WEB_ORIGINS` | 管理台的浏览器来源 |

Nacos 除了主端口，还要放通“主端口加 1000”的 gRPC 口。

### OpenBao 的 Kubernetes 认证

Pod 拿自己的 ServiceAccount 令牌向 OpenBao 换证书，OpenBao 再回调集群的 TokenReview 接口验这个令牌。所以 OpenBao 要连得上集群的 API，还要有一个调得了这个接口的令牌。给它单独建一个账号，不要和服务放在同一个命名空间：

```bash
kubectl create namespace openbao-auth
kubectl -n openbao-auth create serviceaccount token-reviewer
kubectl create clusterrolebinding openbao-token-reviewer \
  --clusterrole=system:auth-delegator --serviceaccount=openbao-auth:token-reviewer
kubectl -n openbao-auth apply -f - <<'EOF'
apiVersion: v1
kind: Secret
metadata:
  name: token-reviewer
  annotations:
    kubernetes.io/service-account.name: token-reviewer
type: kubernetes.io/service-account-token
EOF
(umask 077; kubectl -n openbao-auth get secret token-reviewer -o jsonpath='{.data.token}' | base64 -d > "<令牌文件>")
kubectl -n openbao-auth get secret token-reviewer -o jsonpath='{.data.ca\.crt}' | base64 -d > "<集群 CA 文件>"
```

令牌由集群随后填进 Secret，取出来是空的就再取一次。它长期有效，按口令保管。然后打开认证方式（脚本的说明见 [`ops/openbao/README.md`](../../openbao/README.md)）：

```bash
python3 ops/openbao/apply_env.py --env <环境> --env-file <环境参数文件> \
  --middleware-dir <中间件部署目录> --state-dir <仓库外的状态目录> \
  --kubernetes-auth --kubernetes-host https://<集群 API 的主机:端口> --kubernetes-ca-file <集群 CA 文件> \
  --token-reviewer-jwt-file <令牌文件> --kubernetes-namespace <命名空间>
```

集群 API 的地址要从 OpenBao 那边连得上，并且在 API 证书的名字里。跑完以后每个服务有一个同名角色，只认这个命名空间里的同名 ServiceAccount，受众是 `openbao`。以后每次跑这个脚本都要带上这几个参数，要关掉就写 `--no-kubernetes-auth`。

### 镜像

9 个服务的镜像在集群拉得到的仓库里，记下各自的摘要，见 [`ops/image/README.md`](../../image/README.md)。仓库是私有的，就用 `kubectl create secret docker-registry` 建一个拉取凭据，名字写进 `image.pullSecrets`。

### Secret

chart 只引用名字，不创建，也不接受口令当参数。

| Secret | 键 | 给谁 |
|---|---|---|
| `fleet-nacos` | `username`、`password` | 全部；这个环境的 Nacos 应用账号，不是管理员 |
| `fleet-gateway` | `GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET` | gateway |
| `fleet-user` | `GITHUB_KEYCLOAK_USER_ADMIN_CLIENT_SECRET` | user |
| `fleet-ai` | `GITHUB_KEYCLOAK_AI_CLIENT_SECRET`；存储控制台的 `AI_STORAGE_KEK_B64`、`AI_STORAGE_ALLOWED_ORIGINS`；后台模型目录的 `AI_MODELCONTROLPLANE_APIBASEURL`、`AI_MODELCONTROLPLANE_APIKEY`、`AI_MODELCONTROLPLANE_CONSOLEBASEURL`，三个一起给；没有 Google 密钥时的 `AI_AGENTCLIENT_DEFAULTPROVIDER` | ai |
| `fleet-ai-agent` | `GITHUB_GOOGLE_API_KEY`、`GITHUB_DEEPSEEK_API_KEY`、`GITHUB_QWEN_API_KEY` | ai-agent |
| `fleet-rag` | `GITHUB_KEYCLOAK_RAG_CLIENT_SECRET`、`GITHUB_RAG_QWEN_API_KEY` | rag |
| `fleet-otel` | `OTEL_EXPORTER_OTLP_HEADERS` | 全部；打开链路追踪、收集端又要认证时才要 |

`GITHUB_*` 的键都要在，还没有值就写空串：配置里的占位符没有缺省，少了变量，服务起不来，或者拿占位符原文去用。`GITHUB_GOOGLE_API_KEY` 例外，空串 ai-agent 也起不来，没有就写一个用不了的占位值，例如 `not-configured`。`AI_*` 的键用不到就整个不写。message、report、mcp、ai-memory 没有自己的私有值。

## 安装

```bash
# 在 utils 仓库根目录执行，<目录> 要在仓库外。两份证书取自中间件主机的 ${MW_DATA_ROOT}/public/。
python3 ops/scripts/provision_env.py service-env --env <环境> --env-file <环境参数文件> \
  --format k8s --out <目录> \
  --trust-bundle trust-bundle.pem --extra-ca bootstrap-ca.pem
kubectl -n <命名空间> apply --server-side -f <目录>/secrets.yaml
```

它生成两份文件：`secrets.yaml` 是上面那张表里的 Nacos 账号、全部 `GITHUB_*` 键与 ai 的 `AI_*` 键，中间件开了分组 `monitoring` 的还有 `fleet-otel`，含私有值，用完就删；中间件没开分组 `ai`、要用别处的模型网关时，`AI_MODELCONTROLPLANE_*` 三个键要自己加进去。`values.yaml` 是环境名、地址、两份证书与 Secret 的名字，没有私有值。`--server-side` 是为了不让 kubectl 把明文再抄一份进注解。以前自己给 `fleet-ai` 加过 `AI_STORAGE_*`、`AI_MODELCONTROLPLANE_*` 的，先看[装好以后要调整什么](../../compose/middleware/README.adjust.md)的“每次升级要调整什么”，免得换掉在用的密钥。

镜像另写一份，每次发版只改它：

```yaml
# images.yaml
image:
  registry: ghcr.io/<属主>
services:
  gateway:
    image: {digest: "sha256:<摘要>", tag: "<版本号>"}
  user:
    image: {digest: "sha256:<摘要>", tag: "<版本号>"}
  # 其余 7 个同样写
```

给了 `digest` 就按摘要拉，这时 `tag` 只用来标版本（日志与链路里的服务版本），也填上。

```bash
helm template fleet ops/k8s/fleet -n <命名空间> -f <目录>/values.yaml -f images.yaml > /dev/null
helm upgrade --install fleet ops/k8s/fleet -n <命名空间> \
  -f <目录>/values.yaml -f images.yaml --wait --timeout 15m
```

第一条先查参数：缺必填项会失败，并一次列全缺了哪些。不能用 `helm lint` 代替，它不把这类错算作失败。

不用 `service-env` 时，自己写下面这些必填项：

| 键 | 填什么 |
|---|---|
| `environment` | 环境名 |
| `nacos.serverAddr` | Nacos 的 `主机:端口` |
| `identity.trustBundle` | 服务身份的根证书，恰好一张。可以直接给文件：`--set-file identity.trustBundle=trust-bundle.pem` |
| `identity.trustBundleSha256` | 根证书 DER 的摘要，不是 PEM 文件的：`openssl x509 -in trust-bundle.pem -outform DER \| sha256sum` |
| `image.registry` | 镜像仓库前缀 |
| `services.<服务>.image` | `digest` 与 `tag` 至少给一个，九个服务都要 |

服务自己的引导配置里带着 Nacos 的缺省地址、命名空间与账号（见[环境配置入口规范](../../../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)），chart 不用它们：这几项总是显式传给 Pod，漏填在渲染时就报错，不会悄悄连到缺省的那一台。

`extraCa.pem`（或 `--set-file extraCa.pem=bootstrap-ca.pem`）是 JVM 要额外信任的 CA：Keycloak 的证书由私有 CA 签发时要给，入口的证书也是私有 CA 签的就一起放进来。可以有几张，每张都要有 CN。

`autoconfigureExclude` 是要服务排除的 Spring Boot 自动配置。环境里没有 mybatis-mate 的授权时要给 `mybatis.mate.autoconfigure.MpmAutoConfiguration`：它在没有授权时启动即抛错，带它的 8 个服务都起不来。`service-env` 会按环境参数文件自动写上；授权补齐后重新生成，就没有这一项了。

9 个 JVM 一起启动很吃 CPU。机器小的时候分批：先把一部分服务的副本数设成 0（例如 `--set services.rag.replicas=0`），前一批就绪后再放开。

## 更新

| 改了什么 | 怎么生效 |
|---|---|
| 镜像、values 里的参数、两份证书 | 再跑一次 `helm upgrade`，有变化的 Pod 会滚动替换 |
| Secret 的内容 | Pod 不会自己重启：`kubectl -n <命名空间> rollout restart deployment -l app.kubernetes.io/part-of=fleet` |
| Nacos 里的配置 | 与 chart 无关，照 `ops/README.md` 发布 |

退回上一版用 `helm rollback fleet -n <命名空间>`。表结构由服务启动时的 Flyway 迁移，不会跟着退回去。

## 灰度

让一部分人先用某个服务的新版本：给它再起一份灰度实例，网关按 Nacos 里的 `canary.yaml` 决定谁走它，其余人照旧用正常实例。网关以外的 8 个服务都能这样起；谁走灰度、灰度请求在服务之间怎么走，见 [灰度规范](../../../docs/ai-coding/CANARY_SPEC.md)。以 message 为例：

1. message 收消息，起之前先把它的灰度消费组的起点设到最新，再记下死信现在有多少条，命令见 [中间件说明](../../compose/middleware/README.md)「灰度消费组」。其余 7 个服务现在都不收消息，没有这一步，第 3、6 步里说到消费组和死信的地方也跳过。
2. 在 `images.yaml` 里加上灰度实例的镜像，再跑一次 `helm upgrade`：

   ```yaml
   services:
     message:
       image: {digest: "sha256:<正在用的摘要>", tag: "<正在用的版本号>"}
       canary:
         image: {digest: "sha256:<新版本的摘要>", tag: "<新版本号>"}
         replicas: 1
   ```

   多出来的 Deployment 叫 `message-canary`，与正常实例用同一个 ServiceAccount，只差镜像、副本数与 `APP_ENV`。镜像必须写，不会退回正常实例的那一版；副本数不跟着正常实例走，不写就是 1。这时还没有请求过去。

3. 登记：确认 message 的正常消费组没有积压；在环境参数文件里先把服务名写进 `GITHUB_CANARY_SERVICES`，渲染、发布 Nacos 配置；再写走灰度的登录名 `GITHUB_CANARY_USERS` 或百分比 `GITHUB_CANARY_PERCENT`，再发布一次。发布后立刻生效，不用重启。
4. 有问题：清空名单、百分比改回 0 并发布，新的请求马上全部回到正常实例。
5. 没问题就转正：把 `services.message.image` 改成新版本，再跑一次 `helm upgrade`。
6. 收回灰度实例：清空名单和百分比并发布；从 `GITHUB_CANARY_SERVICES` 去掉并发布；等灰度消费组没有积压，过 2 分钟再看一次仍没有；死信比第 1 步记的多，就是有消息没处理成，查明原因、人工补上；最后删掉 `canary` 那几行，再跑一次 `helm upgrade`。

第 6 步的顺序不能换：先停实例、后改配置的话，被分到灰度的人会一直收到 503；灰度消费组没处理完就停，剩下的灰度消息没有实例会处理。

## 入口

chart 不带 Ingress 或 Gateway API 的路由，按集群选一种，指向 Service `gateway`（7100，明文 HTTP）。Ingress NGINX 社区已在 2026 年 3 月停止维护，新装不要选它。入口那一层要做到：

- **终止 TLS。** 网关的会话 Cookie 带 `__Host-` 前缀，浏览器只在 https 下收。
- **覆盖客户端自带的 `Forwarded` 与 `X-Forwarded-*`，不能只在后面追加。** Spring Boot 检测到自己跑在 Kubernetes 上，就会采信这些头（开发机与服务器的 Compose 上缺省不采信）：登录回调要靠它们拼出对外的 https 地址，但网关取的是 `X-Forwarded-For` 里的第一个地址，客户端可以自己写，而没登录的请求是按来源地址限流的。所以也不要绕过入口，把网关直接用 NodePort 或 LoadBalancer 放到不可信的网络上。
- **放得下大文件和长接口。** rag 的上传接口单个文件最大 1024MB、最长等 590 秒。

对外地址写进这个环境的 `GITHUB_GATEWAY_PUBLIC_URL`，管理台的写进 `GITHUB_ADMIN_WEB_ORIGINS`。改了以后要做两件事：重跑 `ops/keycloak/apply_env.py`，它按这两个键登记登录回调；重新渲染、发布 `DEFAULT_GROUP` 并重启服务。

## 链路追踪

缺省关。打开时用镜像里自带的 OpenTelemetry agent 与隐私扩展，只报链路。中间件开了分组 `monitoring` 的不用自己写，“安装”里 `service-env` 生成的 `values.yaml` 已经带着下面这几行，报给中间件那边的采集器；Pod 的日志与指标它收不到。报给别的收集端时自己写：

```yaml
defaults:
  otel:
    enabled: true
    endpoint: https://<收集端>:4318
    existingSecret: fleet-otel     # 收集端要认证时才给
```

- Secret 里的键是 `OTEL_EXPORTER_OTLP_HEADERS`，写成 `Authorization=<值>`，值要做 URL 编码：空格写 `%20`，加号写 `%2B`。
- 采样跟随上游，根一律采。要降采样，在 `defaults.javaToolOptions` 末尾加 `-Dotel.traces.sampler=parentbased_traceidratio -Dotel.traces.sampler.arg=0.1`；那一项是整串替换，原来的三个参数要一起写上。

## 排错

| 现象 | 先看什么 |
|---|---|
| 报“fleet 的参数不全或对不上” | 冒号前面就是 values 里的键，一次列全 |
| 报 `chart requires kubeVersion` | 集群低于 1.34 |
| `CreateContainerConfigError` | 缺 Secret，或 `fleet-nacos` 缺 `username`、`password`；`kubectl describe pod` 会点名 |
| `ImagePullBackOff` | 私有仓库没给 `image.pullSecrets`，或摘要不对 |
| 探针一直 403 | `GITHUB_FLEET_HTTP_ANONYMOUS_PROBES` 没打开，或改了没重新发布 `FLEET_SECURITY` 分组 |
| 日志里连不上 Nacos，或取配置被拒 | 地址与 gRPC 口从 Pod 里通不通；命名空间给错也是取配置被拒，应用账号只对自己那个命名空间有权限 |
| 日志里登录 OpenBao 被拒 | 角色绑的不是这个命名空间，受众对不上，OpenBao 访问不到集群的 API，验令牌用的那个账号或令牌被删了，或节点时钟偏了 |
| 都就绪了，但登录入口回 503、带令牌的请求全是 401 | 从 Pod 里连不上 Keycloak，或它的证书由私有 CA 签发而没给 `extraCa.pem`。服务启动不依赖 Keycloak，所以就绪了也看不出来 |
| `OOMKilled` | 堆（内存上限的 50%）、堆外（700 MiB 上下）与两个内存盘加起来超了，放大 `resources.limits.memory` |

Nacos 与 RocketMQ 客户端自己的日志在容器的 `/tmp/logs/` 下，不进标准输出，Pod 没了就没了。

## 检查 chart

```bash
helm lint --strict ops/k8s/fleet -f ops/k8s/fleet/ci/example-values.yaml
helm template fleet ops/k8s/fleet -n fleet -f ops/k8s/fleet/ci/example-values.yaml \
  | kubeconform -strict -summary -kubernetes-version 1.34.0
python3 -m unittest discover -s ops/tests -p 'test_chart.py' -v
```

utils 的 CI 用 `ci/` 下两份占位参数，按 Kubernetes 1.34 与 1.37 的结构各查一遍。`test_chart.py` 核对清单的不变量，本机没有 helm 时整组跳过。

## 已知边界

- **没有在真实集群上装过。** CI 每次在全新的 kind 单节点集群里装一遍，每个服务一个副本，中间件是一次性的：说明装得上、起得来、链路走得通。多节点、持久化存储、滚动升级、网络策略的实际效果都没有验证。
- **滚动升级时不丢请求没有验证。** preStop 只对网关有用。其余 8 个服务的流量是别的服务按 Nacos 里登记的 Pod 地址直连过来的，要不丢请求，得先从 Nacos 注销、等调用方刷新、再停止接收；这几步在停机时怎么排，没有查到官方说法，也没有测过。
- **网关的探针打独立管理端口 17100**，通过不代表主端口 7100 还能接请求。其余 8 个服务打主端口；ai-agent 也是，它没有独立管理端口。
- **一套 OpenBao 只签它主环境的身份。** `identity.openbao.namespace` 只是把这个键传给服务；几个环境共用一套 OpenBao 时，第二个环境的服务怎么信任它的监听证书，还没有解决。
- **不带 NetworkPolicy 与 PodDisruptionBudget。** 服务之间已经有双向 TLS 和按身份的授权；网络策略能不能生效看集群的网络插件，没有集群验证就不写。以后要写，端口都是固定的，见 `values.yaml` 的 `ports`。
- **节点必须对时。** 服务证书 24 小时有效，投射令牌 10 分钟有效。
- **上传的临时文件落在 `/tmp` 内存盘**，缺省 256Mi。rag 要收更大的文件，把 `services.rag.tmpSizeLimit` 与 `services.rag.resources.limits.memory` 一起放大。
- chart 只在仓库里，没有作为 OCI 制品发布。
