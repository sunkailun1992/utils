# 灰度规范

> 改服务之间的调用、消息收发、数据库结构，或要给某个服务起灰度实例时必读。utils 2.7.0、traffic-canary 0.2.0 起。

同一个环境里，一个服务可以同时跑两种实例：

- **正常实例**：缺省就是它（`APP_ENV` 不给，或 `prod`）。
- **灰度实例**：`APP_ENV=prod,canary`。跑新版本，只接被选中的人的请求。

两种实例用同一套中间件、同一份 Nacos 配置、同一个数据库，只差各服务 `application-prod.yml` 里 `on-profile: canary` 的那一段：注册名换成 `<服务>-canary-<标签>`，注册元数据 `traffic.lane` 改成 `canary`；提供 Dubbo 接口的 user、ai-memory、rag 另带 Dubbo 标签；ai、ai-agent、mcp 关掉演示种子和共享登记。网关没有灰度实例，它负责选路。

规则只有一份，在 Nacos 的 [`canary.yaml`](../../ops/nacos/DEFAULT_GROUP/canary.yaml)，网关与 8 个服务都读它。判断的代码也只有一份：子制品 `com:traffic-canary` 的 `CanaryPolicy`，网关、内部 HTTP、Dubbo 与消息都问它。

## 谁走灰度

网关对每个请求判断一次，按这个先后：

1. 没登录 → 正常。
2. 登录名在 `users` 里 → 灰度。不分大小写，首尾空格不算。
3. 其余登录用户按用户编号（令牌里的 `sub`）固定分到 0–99，小于 `percent` 的 → 灰度。同一个人始终在同一边，比例调大时原来在灰度的人还在灰度。程序用客户端凭证换来的令牌经网关进来时，也按它自己的编号分。

`enabled` 关着，或 `services` 是空的，谁也不走灰度。客户端自己带来的灰度凭据一律删掉，不能自己选。不按租户选：访问令牌里没有租户，网关也不解析业务身份。

## 灰度请求怎么走

灰度标记跟着请求一直往下传，每一跳都按目标服务重新判断：

| 目标服务 | 去哪 |
|---|---|
| 在 `services` 里 | 它的灰度实例。一个都没起来就报错（经网关是 503），不悄悄换成正常实例 |
| 不在 `services` 里 | 正常实例，标记照样带着，再往下遇到有灰度实例的服务还会进灰度 |

标记是一张签名的短时凭据（`CanaryGrant`，45 秒有效，写明签给哪个服务）：

- 每一跳都给下一个目标现签一张。HTTP 放请求头 `X-Traffic-Canary-Grant`，Dubbo 放附件 `traffic.canary.grant`。收到的服务只认签给自己、没过期、标签一致的。
- 只在入口核对一次，之后信任到这个请求结束。多轮 Agent 这样的长请求不会因为凭据过期在半路被拒。
- 灰度实例只接带有效凭据的请求，直接调它回 403。正常实例带不带都接，但带了无效凭据的一律拒绝，不当普通请求放过去。Actuator 与 Dubbo 框架自带的接口不核对。
- 熔断与并发上限按“服务 + 泳道”分开算，灰度实例出问题不会把正常实例一起熔断。

## 开、关、换标签

规则发布后立刻生效，不用重启。名单、比例与服务写在环境的私有输入文件（`GITHUB_CANARY_SERVICES`、`GITHUB_CANARY_USERS`、`GITHUB_CANARY_PERCENT`），渲染后发布，步骤见 [Nacos 配置目录](../../ops/nacos/README.md)。登录名不进仓库。

- **开**：起灰度实例，等它就绪 → 把服务加进 `services` → 加名单或比例。
- **关**：清空名单和比例 → 从 `services` 去掉 → 停灰度实例。
- **马上退回**：清空名单、比例改回 0。新的请求全部回到正常实例，已经在路上的走完。`enabled` 改成 false 效果相同。
- **换标签**：先按“关”关掉 → 改 `tag` → 再按“开”打开。平时不用换，标签固定是 `gray`。要换就连同中间件编排 `fleet_provision.py` 的 `CANARY_TAG` 一起改，重跑 `provision` 建出新标签的消费组。

收消息的服务（现在只有 message）开和关都多几步，见下文「消息」。

顺序不能颠倒：先停实例、后改配置，被分到灰度的人会一直收到 503。

整组规则校验通过才换上。推送里有一项写错，就保留原来的一组并记 ERROR；启动时就是错的，正常实例按没有灰度启动，灰度实例启动失败。所以看到这条 ERROR 要先把规则改对，再重启任何实例：带着错的规则重启的正常实例认不了灰度凭据，灰度用户调到它一律 403。日志只写键名与人数，不写登录名和密钥。

起灰度实例的命令：服务器见 [`ops/compose/services`](../../ops/compose/services/README.md)，集群见 [`ops/k8s/fleet`](../../ops/k8s/fleet/README.md)。

## 消息

- 灰度请求里发出的消息、灰度实例自己发起的消息，都带灰度标记；正常实例处理灰度消息时再往外发，标记也不丢。
- 灰度实例用另一个消费组（原名加 `-canary-<标签>`），只收本标签的消息，收到的都处理。
- 正常实例的消费组与订阅都不变，收全部消息。轮到一条灰度消息时，`services` 里有本服务就确认后跳过，留给灰度实例；没有就自己处理。它处理失败、等着重投的消息一直归它自己，中途登记了灰度实例也不跳过。
- `services` 刚改的那一小会儿，同一条消息可能两边都处理一次。消费方本来就要幂等。

两个消费组各记各的位点，所以收消息的服务开和关要多做几步。少做一步，就可能有灰度消息两边都不处理：

- **开，起灰度实例之前**：把灰度消费组的起点设到最新。新的消费组可能从头收，停过一段时间的会从上次的位点接着收，都会把正常实例处理过的再收一遍。再记下死信主题 `%DLQ%<灰度消费组>` 现在有多少条，关的时候要比。
- **开，加进 `services` 之前**：确认正常消费组没有积压。设起点之前到的灰度消息只有正常实例收得到，它还没处理就登记，这些消息会被跳过。
- **关，停灰度实例之前**：等灰度消费组处理完。已经被正常实例跳过的消息只有它会处理。处理失败的要隔 10 秒、30 秒、1 分钟才重投，等待期间不算在积压里，所以没有积压之后过 2 分钟再看一次。再看死信主题：比开的时候多出来的，是重投到头也没处理成的，正常实例也已经跳过，不会再有人处理，要查明原因、人工补上。

服务在 `services` 里的时候，不要重置灰度消费组的位点：跳过去的那些消息两边都不会再处理。灰度实例崩了或换了镜像，重启后从原位点接着收，不用重置。命令见 [中间件说明](../../ops/compose/middleware/README.md)「灰度消费组」。

消息上的标记不签名，靠 broker 的账号权限保护。它只决定由哪种实例处理，不带任何权限。

## 写代码要守的

- **改表先加后删。** 灰度实例先启动，它的 Flyway 迁移当场改了共用的库，正常实例的旧代码还在跑：新列给缺省值或允许空，不改名、不删列、不收紧约束；等旧版本全部退出，下一版再删。回滚只退代码，不退表结构。
- **共享的状态要两个版本都读得懂。** Redis 缓存、消息体、Dubbo 与 HTTP 的字段只加不改；非改不可时换新的键名或主题。
- **不自己签发、读取或转发凭据，不自己拼 `-canary-` 服务名。** 内部 HTTP 用 `FleetInternalHttp`，Dubbo 用普通的 `@DubboReference`，消息用 `MqTemplate`，它们已经接好。Dubbo 接口要在策略表 `fleet.security.rpc.services` 里登记，没登记的接口灰度请求调不了，因为不知道由哪个服务提供。
- **换线程要带上下文。** 灰度标记在 `CanaryContext` 里，utils 的线程池与响应式调用已经处理；自己起线程时用 `CanaryContext.callWith`。
- **不按“请求带没带标记”决定业务行为。** 灰度就报错、正常就降级这类区别，看这一跳是不是由灰度实例处理：自己处理的看 `CanaryPolicy#rules().instance()`，调用别人的看 `rules().hasCanary(目标)`。
- **后台任务不算灰度请求。** 灰度实例自己发起的调用要跟着灰度走时，用 `CanaryPolicy#ownLane()`。定时任务与正常实例抢同一份活时，要能重复执行，或者在灰度实例上关掉。

## 看效果与排查

- 启动日志里有一行“灰度规则：…”，写明标签、灰度服务、名单人数、比例、本实例是哪一种；推送后有“灰度规则换上新的一组：…”。
- 每次选路记一条结构化日志 `traffic.route.decision`，带这一跳（`hop`）、去哪种实例（`mode`）与结果（`decision`），查法见 [观测说明](../../ops/observability/README.md)「灰度选路排障」。
- `unavailable`：`services` 里登记了，但灰度实例没起来或没注册上。
- 灰度实例回 403，或 Dubbo 报 `Invalid canary grant for provider`：两边的签名密钥或标签不一致，或时钟差超过 15 秒；多半是没先关掉灰度就改了标签。
- Dubbo 报 `is not in the RPC policy, its provider is unknown`：接口没登记进策略表。

## 已知边界

- 同一时间只有一条灰度线，不能让甲乙两组人各走各的新版本。
- 灰度与正常共用数据库，灰度版本写坏的数据，正常实例也会读到。要改数据格式的版本不适合灰度。
- 不会自动判断好坏，也不会自动调比例。看指标与日志，由人决定转正还是退回。

## 依据

- Google《SRE Workbook》[Canarying Releases](https://sre.google/workbook/canarying-releases/)：灰度是在生产里做的部分、限时的部署，同一时间只放一个。
- [ingress-nginx](https://kubernetes.github.io/ingress-nginx/user-guide/nginx-configuration/annotations/)：先看指定的人（请求头、Cookie），再按比例。
- [Dubbo 标签路由](https://dubbo.apache.org/en/overview/what/core-features/traffic/tag-rule/)：带标签而找不到同标签实例时，缺省落到没有标签的实例，`force=true` 才报错。这里对登记过灰度实例的服务用 `force=true`。
- [阿里云 MSE 消息灰度](https://help.aliyun.com/zh/mse/user-guide/configure-a-canary-release-for-messaging-for-traffic-protection)：灰度实例的消费组名加标签后缀；没有灰度节点时由基线节点处理。
- [The Twelve-Factor App](https://12factor.net/config)：不按 development、test、production 给配置分组。
