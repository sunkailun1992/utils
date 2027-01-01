# RPC API 协作规范

## 契约归属

- 跨服务 Dubbo RPC 接口、DTO、枚举和值对象统一维护在同级 `../rpc-api`。
- `utils` 不依赖 `rpc-api`，也不维护业务 RPC 接口、DTO 或 provider/consumer 代码。
- `utils` 只提供 Dubbo 上下文透传、公共配置、公共工具和中间件适配。

## 当前项目角色

- `utils` 可以维护 Dubbo filter、上下文 holder、请求头常量、Seata XID 透传和流量治理上下文。
- `utils` 不知道 `UserRpcService`、`MessageRpcService`、`AgentRpcService` 等具体业务契约。
- 如果某个能力只服务单个业务模块，先留在业务服务；只有通用横切能力才进入 `utils`。

## 依赖和 CI

- `utils` 不添加 `implementation "com:rpc-api:..."`。
- 修改 Dubbo 上下文透传能力后，需要编译依赖 `utils` 的 provider/consumer 服务。
- 修改业务 RPC 契约时，去 `../rpc-api` 改，不在 `utils` 新增 `com.kellen.rpc.*`。

## 上下文边界

- 登录用户、租户、数据源、Seata XID、请求 ID、版本号、流量泳道等横切上下文可以由 `utils` 统一透传。
- 业务方法参数、业务 DTO 字段和领域语义必须归属 `rpc-api` 或对应业务服务。

## Dubbo 调用不带认证对象（2.1.2 起）

- 调用方的 Spring Security 认证对象（含访问令牌原文）不随 Dubbo 调用传递。dubbo-3.3.8.jar 自带的 Spring Security 集成（包 `org.apache.dubbo.spring.security`）只要类路径上有 Spring Security 与 Jackson 2 就自动生效、没有开关；utils 的 Dubbo `ConfigPostProcessor` 扩展 `SecurityPropagationExclusion` 在每个引用的 `filter` 末尾追加 `-authenticationPrepare,-contextHolderParametersSelectedTransfer`，在每个服务的 `filter` 末尾追加 `-authenticationResolver,-authenticationExceptionTranslator`，引用、服务和 `dubbo.consumer.filter` 里原有的过滤器配置照常保留。
- 这样本服务既不产生、也不解析这个附件。另有一条与此无关的透传路：Dubbo 的 `ConsumerContextFilter` 在没有 `PenetrateAttachmentSelector` 时，把入站请求的全部附件带给下一跳；上游仍是 2.1.1、本服务在提供方线程里再调下游时，附件会被原样转出。服务群全部升到 2.1.2 后没有产生方。
- 依据：RFC 9700 §2.3（访问令牌限定受众与最小权限）与 §4.9.3（不得明文转发访问令牌）；Envoy `jwt_authn` 的 `forward`、Istio `RequestAuthentication` 的 `forwardOriginalToken` 默认都是 false，验过的令牌默认不往后传。
- 提供方要知道是哪个用户：
  - 接口在策略表里标 `user-context: required`（2.2.5 起，见「要求用户上下文的接口」）。用户上下文模式不是 off 时，提供方过滤器按调用带来的事务令牌建立用户上下文，业务代码读 `UserContextHolder` 与 `TenantContextHolder`，不信接口参数里的用户与租户。
  - 没标的接口：提供方拿不到用户上下文，要按用户办事就给接口标上 `user-context: required`。旧的 `SecurityContextRpcService.resolve(userId, tenantId)` 只在用户上下文模式 off 时供资源服务器认证用；2026-12-08 起策略表不再登记它（服务身份第三期任务 18 第 5 步），远程调用一律拒绝，2.2.6 之后的发版从代码里删除。
  - 要以用户身份调别的服务的 HTTP 接口，走 RFC 8693 令牌交换（见 `AUTH_SPEC.md`「服务间调用」）。
  - 不要把访问令牌放进接口参数或附件绕过这条规则。事务令牌只由 utils 的过滤器经附件 `txn-token` 传递，业务代码不读不写这个附件。
- 不提供按服务重新打开的开关。提供方要按方法要求权限码，在策略表这一行写 `methods.<方法名>.authority`（见「要求用户上下文的接口」）。utils 透传的横切上下文见上节，不含认证对象。
- 提供方如何核验调用方的服务身份见「服务身份与接口登记」，用户上下文的核验见「要求用户上下文的接口」。

## 慢调用的附件不进日志（2.2.6 起）

- Dubbo 3.3.8 默认开启简单采样（官方文档叫“请求耗时采样”）：调用用时超过超时的 75% 时，消费端 `InvocationUtil`（日志器 `InvokerInvocationHandler`）与提供方 `ProfilerServerFilter` 把调用的全部附件原样写进 WARN，事务令牌、灰度授权、租户都在里面。utils 的 Dubbo `ScopeModelInitializer` 扩展 `DubboProfilerInitializer` 在 Dubbo 建框架模型时关掉它，先于导出服务和第一次调用；详细采样随之失效。调用、超时与重试照旧。
- 不要在业务代码里调 `ProfilerSwitch.enableSimpleProfiler()`，也不要为它打开 QoS（服务群的 `dubbo.application.qos-enable` 为 false）。慢调用看链路追踪与指标。
- 依据：设计稿第三期“事务令牌只放在本请求的内存里，不进 Redis，不进日志”（验收第 10 条）；Dubbo 3.3.8 源码里整段打印附件的只有上面两处，都以 `ProfilerSwitch.isEnableSimpleProfiler()` 为前提，`RpcInvocation#toString` 不含附件。服务身份第三期任务 18 在 permissive 下实测到一次：切换后第一次调用连同第一次申请令牌用时超过阈值，令牌进了 message 的日志。

## 服务身份与接口登记（2.1.3 起）

- 新增或改名 Dubbo 接口，必须同时在 Nacos 的策略表登记提供方与调用方，否则严格模式下两边都拒绝（宽松模式记“本该拒绝”）。键用方括号写接口全名：`fleet.security.rpc.services.[com.kellen.rpc.user.UserRpcService].provider=user`，`callers` 列调用方服务名。
- `provider`、`callers` 写服务名（`spring.application.name`），与证书里的 SPIFFE ID `spiffe://<信任域>/<服务名>` 对应；消费方期望的服务端身份只取这张表，不取注册中心里对方自己登记的应用名。
- 提供方要知道调用方是哪个服务，读 `RpcCallerContext.current()`，只在本次调用里有效；用户是谁见上节（接口要求用户上下文时由事务令牌给出，否则显式传参）。
- 接入步骤、判定规则与回滚见 `docs/ai-coding/AUTH_SPEC.md`「服务身份」。

## 要求用户上下文的接口（2.2.5 起）

- 提供方要替调用的用户办事的接口（按用户的数据权限查、记操作人、按用户的租户读写），在策略表这一行加 `user-context: required`：

  ```yaml
  fleet:
    security:
      rpc:
        services:
          "[com.kellen.rpc.user.UserRpcService]":
            provider: user
            callers: [message]
            user-context: required      # 调用要带事务令牌
            scope: fleet.rpc            # 可选，缺省就是 fleet.rpc；只取调用方自己业务上下文的接口写 fleet.context
            methods:                    # 可选：调用这个方法的用户必须有的权限码；没列的方法只要有效的事务令牌
              <方法名>:
                authority: <权限码>
  ```

- 标了之后，这一行的每个调用方都要在 user 的令牌服务登记表与 HTTP 路由 `user-tts` 里登记，`verify_configuration.py` 核对三处一致；做法见 `AUTH_SPEC.md`「用户上下文令牌」。
- 提供方读用户：`UserContextHolder.get()` 是 user 按令牌的用户与租户算出的业务上下文；`TenantContextHolder` 是令牌租户（覆盖附件写入的租户）；要令牌本身（发起方 `req_wl`、`txn`）读 `TxnTokenContext.current()`。三者只在提供方同步执行期间、当前线程上有值，异步任务要在进入时取出。permissive 下令牌没通过核对时什么都不绑定、照常执行，业务代码要能处理没有用户上下文的情况。
- 业务代码要按令牌再核参数（例如参数里的租户须等于令牌租户）时，用 `UserContextGuard#check(原因码, 是否通过)`，按模式处置，不自己抛异常。
- 调用方不用改代码：在外部请求的线程上调用时，utils 的消费方过滤器带上本请求的事务令牌（第一次用到才申请）。不在外部请求里（定时任务、消息消费）调用要求用户上下文的接口，线程上没有令牌，strict 下请求不发出。

## 调用端统一重试（2.1.1 起）

- utils 对全部同步 Dubbo 调用做两层重试，经 Dubbo SPI 自动生效，不用逐个改引用：
  - 第一层：请求没发出（连接待重连、提供方暂被移出可用列表等复查）的失败，任何方法都在这次调用的超时内按指数退避加抖动重试，不计次数；剩余时间不够一次退避就停，不睡到超时（同 Spring Framework 7 `RetryTemplate`）。
  - 第二层：请求发出后的连接类失败（Triple UNAVAILABLE、CANCELLED 或 Dubbo 远程异常），只对声明了幂等的方法重试，最多 3 次尝试，并受按（调用方应用，提供方服务）计的令牌桶约束（gRFC A6：10 个令牌，失败扣 1，成功加 0.1，不高于 5 时停）。
  - 超时、业务异常、限流、序列化、鉴权、方法不存在、校验等一律不重试。
- 提供方声明幂等：`@DubboService(methods = @Method(name = "<方法名>", parameters = {"idempotent", "true"}))`，声明经注册中心元数据传到调用端。
  - 只有不改变业务状态、或改变本身幂等的方法才能声明；服务端为执行本身写的日志、审计、评估记录不算业务状态（RFC 9110 §9.2.2：服务端可以为每个幂等请求单独记日志）。
  - 写接口不声明；拿不准就不声明，并在交付说明里写明。没声明的方法只有第一层保护。
  - 不要写在服务级 `parameters` 上：服务级的 `idempotent` 对全部方法生效，包括以后新增的写方法。
  - 注册中心开了 `simplified=true` 时，提供方 URL 只保留固定的几个键，方法参数里的 `idempotent` 可能传不到调用端（读不到就只剩第一层）；开之前先确认调用端日志里的“幂等声明”仍是 true。
- 调用端可在 `@DubboReference(methods = @Method(name = "<方法名>", parameters = {"idempotent", "false"}))` 用同名参数覆盖提供方的声明；直连 URL 的引用拿不到提供方元数据，只看调用端参数。
- 不要在调用点再包一层重试，也不要指望引用上的 `retries` 生效：统一重试在每次尝试里都把它设为 0，全服务群只有这一层重试。
- 截止时间按引用（或方法）自己配的超时算；没配时按协议缺省，Triple 3000 毫秒、dubbo 1000 毫秒，与没有统一重试时一样。上游请求带来的超时倒计时更短时以它为准，更长时不延长自己的超时。
- 每次同步调用都会把剩余时间以 `_TO` 附件发给提供方（Dubbo 的超时倒计时，同 gRPC 的截止时间传递）：提供方处理这个请求时再调下游，下游调用默认受这段剩余时间约束；某个下游引用不想受约束，就在它的方法参数里写 `enable-timeout-countdown=false`。
- 经注册中心的引用，统一重试在 Dubbo 的 `MigrationInvoker` 之下：默认 `APPLICATION_FIRST` 时，应用级地址暂时不可用就改走接口级地址。提供方要保留接口级注册（Dubbo 默认 `register-mode=all`，服务群现状），或调用端设 `FORCE_APPLICATION`；只注册应用级地址时第一层等不到重连（`ConsumerRetryRegistryMigrationTest` 锁定）。
- 不降版本就关掉统一重试：全局在 Nacos 的 Dubbo 配置里写 `dubbo.consumer.filter: -kellenUnprocessedRequest,-kellenConsumerRetry`，单个引用写 `@DubboReference(filter = {"-kellenUnprocessedRequest", "-kellenConsumerRetry"})`；关掉后回到 Dubbo 默认的失败转移。
- 异步调用（返回 `CompletableFuture`，或引用 `async = true`）不经统一重试，照 Dubbo 原有行为。
- 可观测：重试、重试后成功与放弃各有 Micrometer 计数器（`dubbo.consumer.retries`、`dubbo.consumer.retry.recoveries`、`dubbo.consumer.retry.giveups`）；重试后成功记 INFO，放弃记 WARN；每个方法的每种幂等声明取值第一次出现时记一行 INFO（新旧版本声明不一致时不随翻转刷屏）。

## 熔断与并发上限（2.5.0 起）

- utils 给全部 Dubbo 调用加熔断与并发上限，经 Dubbo SPI 自动生效，不用逐个改引用。计数与开关在子制品 `fleet-resilience`（`FleetResilience`），接入、指标与日志见 [fleet-resilience/README.md](../../fleet-resilience/README.md)。
  - 调用方并发上限：一个接口、一个泳道同时在途的同步调用最多 50 个（`fleet.resilience.max-concurrent-calls`），不排队。`CallerLimitClusterFilter` 排在统一重试外面，一个调用连同它的重试只占一个名额。
  - 熔断：按“接口 + 泳道”各一个，缺省统计最近 10 次尝试，至少 5 次、失败率 50% 及以上就打开 10 秒，之后放 1 个试探请求，成功就关闭。`CircuitBreakerClusterFilter` 排在统一重试里面，每次尝试各记一次。试探名额归整个调用：试探的那次尝试没发出去、统一重试接着重试时，名额留给同一调用的下一次尝试，这期间别的调用照样被拒；调用等满了仍没发出去时记一次 `unsent`（记在当前的熔断器上，等的期间换了配置也不丢），否则调用结束时还掉留着的名额；引用关掉统一重试时，没发出去的试探立即还掉名额。
  - 提供方并发上限：每个进程同时处理的请求最多 32 个（`fleet.resilience.max-concurrent-requests`），不分接口（争的是同一个数据库连接池），不排队。`ProviderLimitFilter` 排在服务身份校验之后，没通过校验的请求不占名额。
- 过载回 `RESOURCE_EXHAUSTED`：熔断打开、调用方并发已满、提供方并发已满，调用方都收到 Triple 状态 `RESOURCE_EXHAUSTED` 的 `RpcException`，请求没有进业务方法。统一重试把它归为过载，不重试；状态原样穿过上一跳，上一跳也不重试。调用点按现有的 `RuntimeException` 或 `RpcException` 分支降级，不要再包一层重试。提供方方法里再调 Dubbo 时，下游回的过载原样转出去，上一跳的熔断会记成这个提供方过载（按接口计）；现在没有提供方方法再调 Dubbo，第一次出现时先定要不要接住改写。
- 业务异常不计入熔断：对方答了就算成功，包括业务异常、鉴权或校验失败。只有没按时答（这次尝试实际等了自己超时的一半以上）、发出后断开、对方说过载才算失败。没发出去的单次尝试、没有可用实例、本进程拒绝、调用方自己的线程被中断都不计；整个调用等满了仍没发出去，由统一重试记一次失败，耗时按整个调用等了多久计。
- 本进程拒绝不算对方的失败：调用端过滤器在请求发出之前拒绝（接口不在身份策略表、取不到事务令牌、对方身份没核对上），抛出前调 `LocalRejection.mark(invocation)`。新写这类拒绝时照做，否则熔断会把它记成提供方的失败。
- 只管同步调用：异步调用（返回 `CompletableFuture` 或引用 `async = true`）不经熔断与调用方并发上限，与统一重试一致；提供方并发上限不分同步异步，名额在结果完成时归还。
- 不用 Dubbo 自带的 `executes`：它回的 `LIMIT_EXCEEDED` 在 Dubbo 3.3.8 里变成 `UNAVAILABLE`，统一重试会当成断线再打一遍。
- 开关与阈值在 Nacos `traffic-governance.yaml` 的 `fleet.resilience`（off、observe、enforce），改了不用重启；个别接口另设写在 `targets."[接口全名]"` 下。全部服务升到 2.5.0 之前保持 observe：过载状态的异常里有 `TriRpcStatus`，utils 2.5.0 才把它登记进序列化白名单（`security/serialize.allowlist`），旧版本的服务解不出来。有服务要退回 2.4.0 时也一样，先改回 observe 或 off，再退版本。
- 可观测：Resilience4j 的 `resilience4j_circuitbreaker_calls_seconds` 按接口与泳道给出每次尝试的次数与耗时（熔断名 `<接口全名>@<泳道>`），补上了 Dubbo 调用没有指标的缺口；拒绝次数看 `fleet_resilience_rejections_total`。

## 提供方异常的出口整形（2.5.0 起）

- 经过提供方过滤器链抛出的异常过 utils 的出口整形（`ProviderExceptionFilter`，替换 Dubbo 自带的 `ExceptionFilter`），调用方只拿到 `RpcException`（码和消息）、状态异常（码和描述）或一句固定的 `RuntimeException`（`Internal error processing <接口简名>#<方法名>`），都不带原因、被抑制的异常和栈，描述与消息截到 1,024 字；原异常的类、消息、原因和栈只记在提供方日志（ERROR，带服务端 span 的 trace_id）。
- 要让调用方区分的失败，用返回值里的字段或 `RpcException` 的码表达，不靠异常类型和消息。
- 整形之前，异常的对象图里只要有一个类不在序列化白名单（STRICT）里，编码就失败，Dubbo 断开整条连接（3.3.8 实测仍是），同一连接上的在途调用一起失败；整形以后只有出错的这一个调用失败。熔断与重试只看异常的类别和码，判法不变。
- `RpcException` 的消息与状态异常的描述原样发给调用方（2.7.1 起，Dubbo 3.3.8 让调用方读到的状态描述前面多一截状态名，如 `RESOURCE_EXHAUSTED : busy`；要区分失败看状态码，不比对描述）：拼它们时只写给调用方看的话，不要带上别的异常的消息或栈。`new RpcException(e)` 会把原异常的 `toString()`（类名加消息）当成消息；Dubbo 调用方法本身失败时的 `Failed to invoke remote proxy method …` 也会原样发出，带着提供方的 URL 与原异常的消息。
- 不经过提供方过滤器链的不整形：Triple 在链外回的错（请求解码失败、找不到服务或方法）由 Dubbo 直接回状态；流式调用（`StreamObserver`）的 `onError` 也不经过过滤器链。rpc-api 现在没有流式方法，要加时另行评估。本进程内（injvm）的调用经过提供方链，同样整形。
- 不要在服务的 `filter` 配置里去掉 `kellenProviderException`：`ExceptionFilter` 照样被去掉，两边都不整形。
