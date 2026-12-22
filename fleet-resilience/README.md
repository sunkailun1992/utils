# fleet-resilience

个人 Java fleet 服务之间的熔断与并发上限：`com:fleet-resilience:1.0.0`（utils 2.5.0 起）。熔断直接用 Resilience4j 的核心模块，本制品加上三档开关、按“目标 + 泳道”分开的熔断与并发计数、提供方的并发计数、指标和日志。

不依赖 Dubbo、Servlet 与 Reactor：utils 以 `api` 引入它，业务服务跟着 utils 拿到；网关（WebFlux，不依赖 utils）单独引入。为什么这样定、各项取值的依据，见 kellen-workspace 的服务间熔断设计稿（`docs/superpowers/specs/2026-12-15-service-resilience-design.md`）。

## 接入

依赖 utils 的服务升到 2.5.0 即可，不写代码：

| 位置 | 做什么 | 拒绝时调用处看到什么 |
| --- | --- | --- |
| Dubbo 调用方 `CallerLimitClusterFilter`（集群过滤器，顺序 90,000） | 一个接口、一个泳道同时在途的同步调用不超过 50；在统一重试（100,000）外面，一个调用连同重试只占一个名额 | `RpcException`，Triple 状态 `RESOURCE_EXHAUSTED`，统一重试不再重试 |
| Dubbo 调用方 `CircuitBreakerClusterFilter`（集群过滤器，顺序 110,000） | 每次尝试先过熔断，结束后登记一次结果 | 同上 |
| Dubbo 提供方 `ProviderLimitFilter`（顺序 −15,000） | 整个进程同时处理的请求不超过 32，不分接口，不排队；名额在结果完成时归还 | 调用方收到 `RESOURCE_EXHAUSTED`，不重试 |
| 内部 HTTP `FleetInternalHttp` | `restClient` 用信号量、`webClient` 用连接池管并发，两者都过熔断 | I/O 失败，原因是 `CallRejectedIOException`：`RestClient` 包成 `ResourceAccessException`，`WebClient` 包成 `WebClientRequestException` |

三个 Dubbo 过滤器经 Dubbo SPI 自动生效，从 Spring 按名字注入 bean `fleetResilience`；不在 Spring 里时按 `off`。只管同步调用，异步调用原样下传，与统一重试一致。拒绝的请求都没有发出去，现有按 `RuntimeException`、`RpcException` 或 I/O 失败降级的分支照样接得住。

自己 `new FleetInternalHttp(...)` 的（ai 的 `AgentInstances`）：构造器多了两个参数，传入 bean `fleetResilience` 和 `FleetInternalHttpProperties`；不要熔断时传 `FleetResilience.disabled()`。

不依赖 utils 的服务（网关）：

```groovy
dependencies {
    implementation "com:fleet-resilience:1.0.0"
}
```

自动配置 `FleetResilienceAutoConfiguration` 总是注册 bean `fleetResilience`；类路径上有 `spring-cloud-context` 时，Nacos 推送了 `fleet.resilience.*` 里的键就整组重读。自己接入时用这几个方法：

| 方法 | 做什么 |
| --- | --- |
| `enterCall(目标, 泳道)` | 占一个调用方并发名额，返回 `ConcurrencyPermit`，调用结束时 `close()`（关两次只还一次） |
| `enterAttempt(目标, 泳道)` | 过熔断，返回 `AttemptPermit`；每次尝试（含重试）各拿一个，结束时登记 `succeeded()`、`failed(类别)` 或 `ignored()`，只认第一次。`probing()` 为真表示它是这一轮试探唯一的名额、还没登记 |
| `recordUnsentCall(目标, 泳道, 等了多久)` | 整个调用等满了仍没发出去时记一次 `unsent` 失败，耗时记它等了多久，记在当前的熔断器上；手上还留着试探名额的，先调它，再 `ignored()` 那个名额（这次失败结束了这一轮，名额不会还回去） |
| `enterRequest()` | 占一个提供方并发名额 |
| `requireNotOpen(目标, 泳道)` | 只在熔断打开时拒绝，试探状态放行、不占试探名额（网关的长接口用） |
| `HttpFailures.countsAsFailure(状态码)`、`HttpFailures.category(异常)` | 内部 HTTP 的结果怎么记，见下节 |

拒绝时抛 `CallRejectedException`（不带堆栈，消息只有原因、目标和泳道）：`reason()` 是 `BREAKER`、`CALLER_LIMIT` 或 `PROVIDER_LIMIT`，`retryAfter()` 在熔断打开时是打开时长，其余是 0。目标是 Dubbo 接口全名或 HTTP 服务名；泳道是 `stable` 或灰度标签（Dubbo 取灰度过滤器写的 `dubbo.tag`，内部 HTTP 取灰度过滤器定下的标签）。

调用方自己会重试的，试探名额归整个调用：试探的那次尝试没发出去（不计）时不还名额，留给同一调用的下一次尝试。调用结束时：等满了仍没发出去，先 `recordUnsentCall` 再 `ignored()`；否则 `ignored()`。不然试探期间别的调用会轮流拿走名额、各自重试。名额的 `probing()` 变成假（这一轮已被别的结果结束）时还掉它，下一次尝试重新过熔断。`ignored()` 只在拿到名额的那一轮试探还没结束时还名额，不会还进下一轮。utils 的 Dubbo 统一重试这样做；引用关掉统一重试时，每次尝试照旧各过一次熔断。

## 开关与配置

放在 Nacos `DEFAULT_GROUP/traffic-governance.yaml`（各服务都已导入并开了热刷新），模板见 [ops/github-dev/nacos](../ops/github-dev/nacos/DEFAULT_GROUP/traffic-governance.yaml)：

```yaml
fleet:
  resilience:
    mode: enforce                  # off | observe | enforce；没有这一段时按 off
    breaker:
      window-type: count           # count（最近若干次）| time（最近若干秒）
      window-size: 10              # 次数；按时间时是秒数，1–1000
      minimum-calls: 5             # 窗口里至少这么多次才判断，1–1000，按次数时不大于 window-size
      failure-rate: 50             # 百分比，大于 0、不大于 100
      open-duration: 10s           # 打开多久后放一个试探请求，100 毫秒到 10 分钟
    max-concurrent-calls: 50       # 调用方，每个目标、每个泳道，1–10000；Dubbo 与内部 HTTP 的 restClient
    max-concurrent-requests: 32    # Dubbo 提供方，每个进程，1–10000
    targets: {}                    # 个别目标另设，写法同全局；接口全名带点，键写成 "[全名]"
```

| 档 | 熔断 | 并发上限 |
| --- | --- | --- |
| `off` | 不统计、不拒绝 | 不计数、不拒绝 |
| `observe` | 统计，不拒绝；达到阈值记一次 WARN 和 `would_open` | 超出只记拒绝计数，不拒绝 |
| `enforce` | 打开时拒绝；打开满时长放一个试探请求，成功就关闭 | 超出就拒绝，不排队 |

- 整组一次读成不可变快照，校验通过才换上：不合法时保留原来的一组（启动时按 `off`）并记 ERROR，只写键名、不写取值；认不得的键记 WARN 点名，其余照常生效。没加引号的 `off` 被 YAML 读成 false，照样认作 `off`。
- 改了不用重启。换阈值或换档后，每个熔断器从关闭重新统计；已占的并发名额不清零，按新上限判断后来的调用。
- 开关只管熔断和并发上限。各段超时、`webClient` 的连接池上限都不随它变，改了要重启，见 [环境配置规范](../docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)「服务间熔断与超时（2.5.0 起）」。
- 某个目标的流量持续超过每秒 10 个时，10 次的窗口太敏感，给它单独改成按时间统计。

## 什么算失败

一条原则：没等到回答，或者对方说自己不行，算失败；对方答了但答的是错，不算。

| 结果 | Dubbo | 内部 HTTP | 熔断 |
| --- | --- | --- | --- |
| 答了（含业务异常、鉴权或校验失败） | 返回值、业务异常、对方的拒绝 | 429、502、503、504 以外的状态码（含 500） | 成功 |
| 没按时答 | 超时，且这次尝试实际等了自己超时的一半以上 | `webClient` 8 秒没收到响应头，`restClient` 收到响应头之前超过总时限 | 失败 `timeout` |
| 发出后断开 | `UNAVAILABLE`、`CANCELLED`、远程异常 | 连接中断 | 失败 `disconnected` |
| 连不上 | 整个调用等满了仍没发出去（记一次，耗时是它等了多久） | 连接被拒、连接超时、找不到主机 | 失败 `unsent` / `connect` |
| 对方说过载或不可用 | `RESOURCE_EXHAUSTED` | 429、502、503、504 | 失败 `overloaded` |
| 不计 | 超时不到自己超时的一半（上游时间用完了）、没发出去的单次尝试、没有可用实例、本进程拒绝、调用方线程被中断 | 选不到实例、证书或身份不符、连接池排队超时、调用方取消或线程被中断、流式正文开始以后中断 | 不计 |

内部 HTTP 按整个服务计，不分接口；Dubbo 按接口计。熔断不用 Resilience4j 的“慢调用”判定：有的调用本来就要好几分钟，成功再慢也不算失败。试探最长 150 秒，到点没有结果就重新打开。熔断状态不进健康检查：依赖坏了，不该把自己也摘掉。

## 指标

标签只有目标、泳道、档位、原因和状态，不带用户、地址或请求内容。`off` 档不登记计数器和 Resilience4j 的一套，换到 `off` 时熔断器连同它的指标一起去掉；`fleet_resilience_requests_active` 总是登记，`off` 档恒为 0。

| 指标（Prometheus 名） | 标签 | 说明 |
| --- | --- | --- |
| `fleet_resilience_transitions_total` | `target`、`lane`、`mode`、`state` | 熔断状态变化：`open`、`half_open`、`closed`；`observe` 档达到阈值记 `would_open` |
| `fleet_resilience_rejections_total` | `target`、`lane`、`mode`、`reason` | 拒绝次数，`reason` 是 `breaker`、`caller_limit`、`provider_limit`；提供方那一行 `target="provider"`、`lane="all"` |
| `fleet_resilience_requests_active` | — | 提供方这个进程正在处理的请求数 |
| `resilience4j_circuitbreaker_calls_seconds_{count,sum}` | `name`、`target`、`lane`、`kind` | Resilience4j 自带：记进熔断的每次尝试的次数与耗时（整个调用没发出去时记一次，耗时是它等了多久；试探名额留给同一调用后面的尝试时，由登记的那次记一次，耗时从拿到名额算起，含中间的退避），`kind` 是 `successful` 或 `failed`；另有一条 `ignored` 恒为 0：不计的尝试直接还掉名额，不登记 |
| `resilience4j_circuitbreaker_state` | `name`、`target`、`lane`、`state` | 当前状态，值为 1 的那一行是当前状态 |

熔断名是 `<目标>@<泳道>`。计数器在目标第一次用到时、每次换配置后都先以 0 登记，告警才算得出第一次的增量。看板 `fleet.json` 的“服务间调用”一行（调用量、平均耗时、失败率、熔断状态与拒绝）和三条告警（`FleetCircuitBreakerOpened`、`FleetProviderConcurrencyLimited`、`FleetGatewayRedisUnavailable`）见 [观测配置](../ops/github-dev/observability/README.md)。

## 怎么读日志

日志器是 `com.kellen.resilience` 下的类，只写目标、泳道、失败率、类别和时长，不写请求内容。

| 级别 | 内容 | 说明 |
| --- | --- | --- |
| INFO | `熔断与并发上限：档位 observe；全局：按次数统计最近 10 次，至少 5 次才判断，失败率 50% 及以上打开 10s，调用方每个目标并发 50；提供方每个进程并发 32` | 启动时生效的一组；单独设置的目标按名字排在后面 |
| INFO | `熔断与并发上限换上新配置：…` | Nacos 推送后换上的一组 |
| ERROR | `熔断与并发上限的配置不合法（fleet.resilience.breaker.failure-rate），按 off 启动` / `…保留原来的一组` | 括号里是出错的键，不写取值 |
| WARN | `熔断与并发上限的配置里有认不得的键，已忽略：…` | 多半是拼错了 |
| WARN | `熔断打开：目标 <目标>，泳道 <泳道>，失败率 60%，最近一次失败 timeout；10s 后自动转为试探` | `enforce` 档打开 |
| WARN | `熔断打开：目标 …，泳道 …，试探 150s 内没有结果；10s 后再试探` | 试探请求卡住，重新打开 |
| WARN | `熔断达到阈值，observe 档只记不拒：目标 …，泳道 …，失败率 …，最近一次失败 …` | `observe` 档，每个熔断器只记一次，换配置后重新计 |
| INFO | `熔断恢复：目标 …，泳道 …，试探成功` | 回到关闭 |

并发上限的拒绝不逐条记日志（满载时每个请求都会被拒），看 `fleet_resilience_rejections_total`；调用处收到的异常消息写明原因、目标和泳道。

## 已知边界

- 每个进程各算各的，重启后清零。平时流量小，多半攒不到 5 次失败，它防的是依赖卡住时的成批请求。
- 依赖一直卡住时，每个打开时长会有一个试探请求等满一次超时。
- 提供方停十几秒以上、期间又有 5 个以上调用，熔断会打开；它回来以后，最多再等一个打开时长才恢复。Dubbo 3.3.7 Triple 断线后重连被拒，下一次要等约 60 秒（实测），这期间的调用等满超时后各记一次 `unsent`。
- 内部 HTTP 按服务计：同一服务一个接口卡住，另一个也会被断开最多一个打开时长。
- `webClient` 用连接池限并发，不用 `max-concurrent-calls`：连接池按目标的实例地址分，每个实例最多 50 条（`fleet.http.internal.max-connections`），不分泳道（灰度实例本来就是另外的地址）。只在类路径上有 reactor-netty 时用连接池；只有 JDK 连接器的服务没有连接数上限，流式调用的并发不受限，其余照旧。
- 过载状态的异常里有 `TriRpcStatus`，utils 2.5.0 才把它登记进 Dubbo 序列化白名单（`security/serialize.allowlist`）。2.4.0 及更早的服务收到它解不出来，所以全部服务升到 2.5.0 之前不切 `enforce`（上线顺序本来就是先 `observe`）。有服务要退回 2.4.0 时也一样：先把 `mode` 改回 `observe` 或 `off`，再退版本。
- 过载状态原样穿过一跳（上一跳不重试）。提供方方法里再调 Dubbo、把下游回的过载原样转出去时，上一跳的熔断把它记成这个提供方过载，按接口计，同一接口别的方法也一起被拒。现在没有提供方方法再调 Dubbo，碰不到。
- 并发上限按估算定，没有压测。看到提供方拒绝的告警时，先查是不是上限定低了。
