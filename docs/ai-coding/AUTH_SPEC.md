# 认证规范（Keycloak + OAuth2 资源服务器）

> 涉及登录、访问令牌、接口鉴权、服务间调用身份、令牌交换或 Keycloak 配置时必读。安全通则见 [安全编码规范](SECURITY_CODING_SPEC.md)，Nacos 配置注释遵循 [Nacos 注释与归类规范](NACOS_COMMENT_SPEC.md)。

## 定位

- 第5阶段（2026-11-20/21）起，个人 GitHub 的身份只由 NAS 上的 Keycloak 26.8.2 签发（域 `github-dev`，HTTPS，证书由 mkcert 签发）。域、客户端与作用域由 [Terraform](../../ops/github-dev/keycloak/terraform/README.md) 管理。
- 浏览器经网关 BFF 登录（授权码 + PKCE，会话在网关，前端不持有令牌）；网关把访问令牌转给后端。后端服务都是 OAuth2 资源服务器，只认 Keycloak 签发、受众正确的 RS256 访问令牌。
- 访问令牌只证明身份（声明 `user_id`）。租户、部门、数据权限、权限码、角色与是否停用以 user 服务为准，由资源服务器按请求经 `SecurityContextRpcService` 加载。
- 自签 HS256 令牌（jjwt）、网关透传身份头、HMAC 服务签名与共享密钥都已删除，不留兼容层。
- 依据：RFC 6749/6750（OAuth2 与 Bearer 令牌）、RFC 7636（PKCE）、RFC 8693（令牌交换）、RFC 9068（JWT 访问令牌）、RFC 8725（JWT 最佳实践）、RFC 9700（OAuth 安全最佳实践）、IETF 浏览器应用 BFF 草案、OWASP 身份传播；实现只用 Spring Security 与 Spring Boot 的标准组件和扩展点。

## 资源服务器接入

服务配了 `spring.security.oauth2.resourceserver.jwt.issuer-uri` 就自动接入（`FleetResourceServerAutoConfiguration`）。每个服务在自己的 `<服务>-spring.yaml` 里写成整棵树：

```yaml
spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: ${custom.keycloak-issuer-uri}   # reuse-configuration.yaml 里取 GITHUB_KEYCLOAK_ISSUER_URI
          jws-algorithms: RS256
          audiences: github-api                       # ai-agent 为 github-ai-agent，mcp 为 github-mcp
fleet:
  security:
    oauth2:
      permit-paths: /actuator/health/**,/v3/api-docs/**,/swagger-ui/**,/error   # 写了就整体替换缺省值
      machine-clients: []        # 允许调用本服务的客户端凭证令牌（azp）
      required-azp: []           # 只收这些客户端的令牌；ai-agent 为 github-ai
      context-cache-ttl: 30s     # 业务上下文本地缓存时长
```

- 令牌校验：签发方、受众（`audiences`；没配时只收受众含 `github-api` 的令牌，2.0.6 起，模板仍须显式写出）、有效期（允许 60 秒时钟偏差）、签发时间（2.0.8 起 `FleetIssuedAtValidator`：`iat` 必须有，不能晚于当前时间 60 秒以上；Keycloak 不写 `nbf`，只看 `exp` 时未来签发的令牌能一直用到 iat 加有效期，口径同 RAG 引擎的 PyJWT）、只收 RS256。Spring Security 自带的 `JwtIssuedAtValidator` 是给 DPoP 证明用的双向窗口（签发早于 60 秒也拒），不用于访问令牌。issuer 元数据按需延迟发现，Keycloak 不可达时服务照常启动，受保护接口返回 401，不放行、不打印堆栈，恢复后无需重启。
- 默认过滤链：无状态、关 CSRF（只接 Bearer 令牌）、`permit-paths` 放行，其余要求业务上下文可用的用户或名单里的机器客户端。顺序与 Spring Boot 默认链相同，服务自己的路径专用链要用更小的顺序值；Actuator 仍由 `ActuatorSecurityConfig` 的运维令牌保护，访问令牌不能替代。
- 受保护资源元数据（RFC 9728，2.0.3 起）：Spring Security 7 在默认链上发布 `/.well-known/oauth-protected-resource`（及 `/.well-known/oauth-protected-resource/<资源路径>`），免认证；`resource` 按取元数据的地址推出，`authorization_servers` 为 `issuer-uri`，`bearer_methods_supported` 为 `header`。401 质询带 `resource_metadata`。服务在网关后要让元数据给出网关地址，须开转发头（`server.forward-headers-strategy`）。
- 响应：401（A0220）没带令牌、令牌无效或过期（含签发时间在未来）、签发方不可达；403（A0301）账号未开通（user 里没有该用户或还没关联 Keycloak 用户，2.0.8 起由 401 改 403）、停用、无权访问所请求的租户、登录身份与账号不一致（2.0.8 起，见下）、客户端不在名单、缺少接口权限；503（C0110）user 服务暂时给不出业务上下文（连接类失败先按退避重试，见「租户与业务上下文」）。令牌本身有效时一律 403、不回 401（RFC 6750 §3.1），网关 BFF 不会把它当成会话失效反复重新登录（Keycloak 会话仍在，重新登录拿到的还是同一个用户，以前会形成重定向循环）。都带 RFC 6750 的 `WWW-Authenticate` 头，不回显令牌。
- 身份绑定（2.0.8 起）：OIDC Core §5.7 规定 iss + sub 才是终端用户的稳定标识。提供方在 `SecurityUser.idpSubject` 给出 user 登记的 Keycloak 用户 ID，资源服务器核对它等于令牌的 `sub`，不等即 403「登录身份与账号不一致」并记一行不含令牌与 sub 的警告（防止另建 Keycloak 账号把 `user_id` 属性写成别人的）。提供方没给时（2.0.7 及更早的 user、滚动升级期间的缓存副本）不核对，记警告。
- 启动检查（2.0.8 起）：配了 `issuer-uri` 却既没有本地 `SecurityContextRpcService` 也没有 Dubbo 引用时启动失败，Spring Boot 的启动失败分析给出原因与做法（`FleetSecurityContextProviderFailureAnalyzer`）；以前会照常启动，之后每个用户令牌都被当成用户不存在。只按 Bean 定义查类型，不提前初始化 Dubbo 引用。
- 认证结果：用户令牌为 `FleetAuthenticationToken`（名称是 `user_id`，权限是 user 服务给的权限码与 `ROLE_` 角色，`getUser()` 取 `SecurityUser`）；机器令牌为 `MachineAuthenticationToken`（名称是客户端 ID，权限是 `SCOPE_` 作用域，不写用户与租户上下文）。`@PreAuthorize` 等方法级权限照常可用。
- 上下文：`FleetSecurityContextFilter` 把 `SecurityUser` 写入 `UserContextHolder`（数据权限插件也从这里读）与 `TenantContextHolder`，请求结束清理。
- 灰度授权（2.1.2 起）：`CanaryGrantBindingFilter` 排在 Spring Security 过滤器链之前（`HIGHEST_PRECEDENCE + 14`，只处理 REQUEST 派发），请求带有效的 `X-Traffic-Canary-Grant` 时在认证之前写入 `CanaryContext` 与流量治理上下文，认证阶段取业务上下文的 Dubbo 调用就按灰度路由。以前要等 `ReqInterceptor`（Spring MVC 拦截器，晚于整条安全过滤器链），认证阶段的调用总按稳定流量路由：本机只有灰度实例时返回 503，有稳定实例时灰度用户的认证查询落到稳定版 user。只写入、不拒绝：没带或无效的授权什么都不写，仍由 `ReqInterceptor` 在认证之后拒绝（403），不带令牌直连仍先回 401；返回时恢复进入前的上下文。核验没通过时在请求上留标记（`CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE`），资源服务器据此不让这个请求的业务上下文经过缓存（见「租户与业务上下文」）。ai-agent 的 `AgentCanaryFilter`（`+15`）排在它之后，对 `/api/agents/**` 仍有最终决定权。

## 租户与业务上下文

- 活动租户只能由请求头 `X-Tenant-Id` 在用户所属租户里选择，缺省为用户的默认租户；是否属于该租户由 user 服务判断（`TENANT_DENIED` 返回 403）。`tenantId`、`tenant-id` 等其它 HTTP 头一律不认，匿名请求不带租户上下文。权限码、角色与数据权限都按活动租户计算。
- 接口参数或请求体里点名的 `tenantId` 不能覆盖活动租户（2.0.7 起）：服务把它写进 `TenantContextHolder` 之前先调 `TenantBoundary.require(tenantId)`，只放行自己的活动租户；平台超级管理员（`ROLE_PLATFORM_SUPER_ADMIN`，管理员分类与租户无关）可以点名任一租户；不满足时 403（A0301），且在任何业务查询之前拒绝。跨租户只给平台超级管理员，租户管理员要管理别的租户，先在 `X-Tenant-Id` 换到该租户（在那里按那个租户的权限计算）。做法同芋道 `TenantSecurityWebFilter`，依据 OWASP API Security Top 10 2023 的 API1。
- 缓存：本地 Caffeine（`context-cache-ttl`，上限 10000）→ Redis（5 分钟，与 github-dev 域的访问令牌寿命相同；2.0.7 及以前为 30 分钟）→ Dubbo 调 user 服务。只缓存加载成功的结果。按路由分开存（2.1.2 起）：Redis 键 `fleet:security:ctx:<路由>:<userId>:<版本>:<租户或_>`，本地键 `<userId>:<租户或_>:<路由>`；路由是 `stable`（没有灰度授权）或 `canary-<标签>`（取认证时 `CanaryContext` 里的授权标签），与随后 `resolve` 的 Dubbo 路由同源，灰度 user 算出的结果不会被稳定实例使用，反过来也一样（Google SRE Workbook 第 16 章“Dependencies and Isolation”：灰度组与对照组共用的后端或数据存储，会让有问题的灰度影响对照组）。`canary-` 前缀让路由段不会与版本键 `fleet:security:ctx:v:<userId>` 同名；版本键两路共用，user 改动用户后 `bumpVersion` 让两路一起失效。灰度核验没通过、随后会被拒绝的请求不读也不写缓存：灰度实例按约定要求授权，这类请求没有灰度上下文，结果却可能由灰度代码算出（user 的灰度实例上提供方就是本实例），记进 `stable` 一路会被稳定实例拿去用。2.1.1 及以前的键 `fleet:security:ctx:<userId>:<版本>:<租户或_>` 与新格式互不读取、互不改写，滚动升级期间互不影响，升级完成后 5 分钟内自然过期。
- user 服务改动用户（停用、改权限、改部门或租户）后必须调用 `SecurityUserCache.bumpVersion(userId)`：本实例立刻失效，其他实例最多 `context-cache-ttl` 后失效。Redis 自增失败时版本没变，各实例（含本实例）会继续读到同版本号下的旧副本，最多 Redis 时长加 `context-cache-ttl` 后读到改动，日志写出这个上限。
- 连接类失败重试（2.1.1 起）：缓存未命中、经 Dubbo 向 user 取业务上下文时，由 utils 的 Dubbo 调用端统一重试处理（`UnprocessedRequestFilter` 与 `ConsumerRetryClusterFilter`，对全部同步 Dubbo 调用生效，见 `RPC_API_CODING_SPEC.md`「调用端统一重试」）：请求没发出（Triple 连接断开待重连、提供方暂被移出可用列表等复查）就在这次调用的 3 秒超时内按指数退避加抖动重试（剩余时间不够一次退避就停）；user 在提供方把 `resolve` 声明为幂等，请求发出后的连接类失败（对端复位、服务端暂不可用）也最多再试 2 次，并受重试预算约束。超时、业务异常、限流、序列化、鉴权等不重试；仍失败按 503（C0110）返回。转换器本身不再重试（2.1.0 的 `SecurityContextLookupRetry` 已去掉），Dubbo 引用保留 `retries = 0`，与统一重试在每次尝试里的设定一致。
- 提供方：加载成功的结果必须带 `idpSubject`（访问令牌的 `sub`）；还没关联 Keycloak 用户的账号按 `USER_NOT_FOUND` 返回。user 服务实现 `SecurityContextRpcService` 并标 `@Primary`（它只用 `@DubboService` 时由 Dubbo 扫描注册，自动配置看不到，会同时生成一个自引用）。其它服务在 Dubbo 已启用时自动得到 Dubbo 引用，参数与各服务既有引用相同：启动时不初始化（`init = false`，2.0.5 起；Dubbo 默认启动时初始化全部引用，没配注册中心的上下文会起不来），首次调用才初始化并连接，不在启动时检查、Dubbo 自身不重试（重试由调用端统一重试负责）、3 秒超时、跟随灰度路由；初始化失败与调用失败一样返回 503（`FleetSecurityContextReferenceWithoutRegistryTest`、`FleetSecurityContextReferenceFirstCallTest` 约束）。引用由独立的 `FleetSecurityContextDubboAutoConfiguration` 创建（排在 Dubbo 自动配置之后，2.0.4 起）；utils 的自动配置不写成嵌套配置——消费服务默认扫描整个 `com.kellen`，嵌套配置会被提前扫描处理，`@ConditionalOnBean` 提前判定（`AutoConfigurationScanBoundaryTest` 约束）。

## 服务间调用

| 场景 | 授权方式 | 说明 |
|---|---|---|
| 网关 → 后端 | 转发用户访问令牌 | 网关 BFF 持有会话，按 RFC 9700 不轮换机密客户端的刷新令牌 |
| ai → ai-agent | RFC 8693 令牌交换 | 用户令牌换成受众 `github-ai-agent`、`azp=github-ai`、同一 `user_id` 的令牌；ai-agent 用 `required-azp` 只收它 |
| rag → RAG 引擎 | 客户端凭证 | `github-rag`，受众 `github-rag-engine` |
| Prometheus → RAG 引擎 `/metrics` | 客户端凭证 | `github-prometheus`，只用于抓指标 |

- Dubbo 调用不带认证对象（2.1.2 起）：Dubbo 3.3.7 自带的 Spring Security 集成会把调用方的认证对象（含访问令牌原文）序列化进附件 `security_authentication_context` 转给提供方；utils 的 `SecurityPropagationExclusion` 给所有引用与服务排除这套过滤器，本服务不再产生、也不再解析这个附件，令牌不离开收到它的服务（RFC 9700 §2.3、§4.9.3）。滚动升级期间有一处例外：Dubbo 调用端默认把入站附件全部带给下一跳（`ConsumerContextFilter`），上游仍是 2.1.1 时，本服务在处理它的请求时再调下游会把附件原样转出；8 个服务一起升到 2.1.2 后没有产生方。提供方要知道是哪个用户，按接口参数里的 `userId` 用 `resolve(userId)` 取业务上下文；要以用户身份调别的服务的 HTTP 接口，走上表的令牌交换。见 `RPC_API_CODING_SPEC.md`「Dubbo 调用不带认证对象」。
- Dubbo 调用的服务身份（是哪个服务在调）与用户上下文校验另起设计，本规范暂不规定。

服务配了 `spring.security.oauth2.client.registration.*` 就自动接入出站（`FleetOAuth2ClientAutoConfiguration`）：

```yaml
spring:
  security:
    oauth2:
      client:
        provider:
          keycloak:
            token-uri: ${custom.keycloak-issuer-uri}/protocol/openid-connect/token   # 不写 issuer-uri：Boot 会在启动时发现，Keycloak 不可达就起不来
        registration:
          github-ai-agent:
            provider: keycloak
            client-id: github-ai
            client-secret: ${GITHUB_KEYCLOAK_AI_CLIENT_SECRET}
            authorization-grant-type: urn:ietf:params:oauth:grant-type:token-exchange
fleet:
  security:
    oauth2:
      token-exchange:
        github-ai-agent:
          audience: github-ai-agent
      token-endpoint:
        connect-timeout: 5s      # 连接 Keycloak 令牌端点的超时（缺省值）
        read-timeout: 10s        # 等待令牌端点响应的超时（缺省值）
```

- `FleetOAuth2Clients.interceptor(注册ID)` 给 `RestClient`，`webClientConfiguration(注册ID)` 给 `WebClient`（`builder.apply(...)`；建请求时记下当前用户，前面的过滤器换线程也不丢，2.2.3 起；过滤器在订阅线程上执行的也可以只挂 `webClientFilter(注册ID)`），`bearerToken(注册ID)` 给其他 HTTP 客户端（如 JDK `HttpClient`，自己放进 `Authorization: Bearer`）。客户端凭证以客户端为主体，令牌在所有请求间共享、到期前不重复申请；令牌交换以当前用户为主体、按用户缓存，subject token 以 `access_token` 类型提交（Keycloak 标准令牌交换的要求）。
- 没取到令牌（Keycloak 拒绝、不可达或超时，没有当前用户）一律报错，绝不在不带令牌的情况下调用下游。令牌端点缺省连接 5 秒、读取 10 秒超时（`token-endpoint.*`）：HTTP 客户端库缺省不限读取时间，不设就会在 Keycloak 卡住时一直挂着。
- `WebClient` 的令牌交换从订阅时的安全上下文取当前用户：要在 servlet 请求线程里订阅，或用 `ServletOAuth2AuthorizedClientExchangeFilterFunction.authentication(...)` 显式传入。

## 服务身份（2.1.3 起）

服务之间在传输层互相证明“我是哪个服务”，与用户令牌互补：用户令牌说明“替谁办事”，服务身份说明“谁在调用”。做法按 SPIFFE：每个服务一张 X.509 证书，URI SAN 是 `spiffe://<信任域>/<服务名>`，由 OpenBao 的 PKI 签发，寿命 24 小时，进程内自动续期；Dubbo Triple 连接两端都出示证书（mTLS）。

- 接入：维护者为服务登记（私有目录里写入本环境的信任包 `bundle.pem` 与本服务的 `approle.json`，目录 0700、文件 0600）；服务环境变量给出私有目录、信任包指纹与 OpenBao 地址（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`、`FLEET_SECURITY_IDENTITY_OPENBAO_URI`）；Nacos 配 `fleet.security.trust-domain`（2.2.0 起 RPC 与 HTTP 共用；2.1.x 读 `fleet.security.rpc.trust-domain`） 与策略表 `fleet.security.rpc.services`；`fleet.security.rpc.mode` 先 `permissive`，看 `fleet.rpc.identity.decisions{result=would_reject}` 一段时间为 0，再改 `strict`。
- 启动：证书缺失、过期，或私钥与证书不是一对（换证书在两次改名之间中断，2.1.7 起）时用 AppRole 取新证书；私钥与证书配对、链到信任包、信任包指纹与配置一致、恰好一个 SPIFFE ID 且等于本服务、目录与文件权限，任一不满足就启动失败，失败分析给出原因与做法。换证书时先私钥后证书，各自写临时文件并刷盘、原子改名后刷目录（2.1.7 起）。运行中证书过期改用 AppRole 时，先按配置的指纹核对从磁盘重读的信任包，不符就不连 OpenBao（2.1.7 起）。
- 判定：提供方从握手验过的对端证书得知调用方，按接口的 `callers` 放行，调用方身份在本次调用里由 `RpcCallerContext.current()` 读取；消费方建流前核对服务端身份等于接口的 `provider`（期望由消费方过滤器放在调用线程上；Dubbo 取提供方元数据时自己建的引用不带过滤器链，建流工厂只认 `MetadataService`、`MetadataServiceV2` 这两个接口名，按框架接口的规则求期望，其余不经过滤器链的调用一律按“没有期望”拒绝，2.1.5 起）。表里没有的接口两边都拒绝；`org.apache.dubbo.` 开头的框架接口在信任域内互通。宽松模式只记“本该拒绝”，严格模式拒绝；服务端身份不符两种模式都拒绝。injvm 调用不出进程：提供方记“放行（本地）”、调用方是本服务自己，消费方不求期望；消费方引用不是 Triple 协议族（`tri`、`grpc`）的远程协议（如 `dubbo`）时两种模式都按 `no_tls` 拒绝，只有 Triple 协议族在建流前核对服务端证书；没写协议的引用由守卫限定为 `tri,grpc`，提供方同时导出别的协议时不会被随机选到（2.1.7 起）。
- 配置不能关掉核对（2.1.5 起）：启动模式不是 off 时，服务或引用最终的 filter 配置（提供方、消费方配置与服务、引用自己的按 Dubbo 拼 URL 的口径合起来，含配置中心的外部配置）去掉了身份过滤器（`-kellenServiceIdentity`、`-kellenServerExpectation` 或 `-default`），就在导出或引用之前启动失败，报错写明接口与最终的 filter；显式列回的（如 `-default,kellenServiceIdentity`）照常。只放过 Dubbo 自己在内部模块导出的 `MetadataService`、`MetadataServiceV2`（2.1.6 起；Dubbo 固定 `filter=-default`，与消费端不经过滤器链时只认的两个接口相同，调用方仍要过 mTLS 握手），业务模块里的同名接口、Dubbo 其他内部服务（指标服务、MCP 等）照常核对。共享的 `dubbo.yaml` 设 `dubbo.registry.use-as-config-center: false`：不把注册中心兼作配置中心，Dubbo 不再读服务账号可写的注册分组里的 `dubbo.properties`。
- 策略推送（2.1.5 起）：Nacos 推来的策略由快照自己绑定与校验（信任域、每个提供方与调用方都要能构成合法的 SPIFFE ID），不合法就整份拒收、记 ERROR 与 `fleet.rpc.identity.policy.updates{result=rejected}`，继续用上一份；同一次推送里的其余配置照常生效。策略不注册成 `@ConfigurationProperties` bean，写错的值不会在 Spring Cloud 重绑时中断整次刷新。启动时模式不是 off 而策略不合法，直接启动失败。
- 换证书只对新连接生效：提供方每条新连接取当前证书；消费端证书一换，各连接客户端重建 TLS 上下文，之后新建的连接（含断线重连）出示新证书。已建立的连接保留握手时的 TLS 会话，进行中的请求与其余调用都不受影响。证书有效期只在握手时核对，逐次调用只核对对端身份，所以旧证书过期后已建立的连接照常可用，直到断开或重启。这也意味着吊销一个身份（作废它的凭据、停签证书）切不断它已建立的连接：怀疑私钥泄露时，还要重启与该服务相连的服务（不清楚就全部重启）。与上游 Dubbo 3.3 分支的做法一致（PR 16640，预计 3.3.8）；升级到包含它的 Dubbo 后删除过渡补丁 3。
- 已知边界：过渡补丁 1 关掉了整个 JVM 的 Netty 默认主机名校验，靠服务身份核对顶上，以后同一 JVM 里新增直接用 Netty 的 TLS 客户端必须显式打开主机名校验；握手失败在调用方表现为“没有可用提供方”，排查看消费端日志里 `SslClientTlsHandler` 的 ERROR “TLS negotiation failed when connecting to remote server.”（附握手失败原因，例如证书过期、不链到信任包、身份不对）和随后 `NettyConnectionHandler` 的 “Channel error”，提供方一侧看 `SslServerTlsHandler` 的 “TLS negotiation failed when trying to accept new connection.”；模式收紧只对新连接生效，已有连接要等断开或重启。
- 排查：TLS 握手失败时，调用方只看到“没有可用提供方”。看消费端日志里 `SslClientTlsHandler` 的 ERROR “TLS negotiation failed when connecting to remote server.”（附失败原因）和随后 `NettyConnectionHandler` 的 “Channel error”，提供方日志里 `SslServerTlsHandler` 的 ERROR。身份核对拒绝的调用看指标 `fleet.rpc.identity.decisions` 的 `side`、`service`、`result` 与 `reason`。宽松模式下，提供方核对调用方、消费方核对接口登记，不符的记 `would_reject` 并放行；消费方核对服务端身份不分模式，不符就记 `rejected` 并拒绝。两侧都可能出现的原因：`no_identity`（对端没有经握手验过的身份：明文连接、没出示证书或证书里没有 SPIFFE ID）、`interface_not_in_policy`（接口没在本服务的表里登记）、`identity_not_ready`（启动模式不是 off，本服务身份却还没装好）。只在提供方侧：`foreign_trust_domain`（对端不在本信任域）、`caller_not_allowed`（调用方不在该接口的 `callers` 里）。只在消费方侧：`server_mismatch`（服务端身份与表里的 `provider` 不符）、`no_tls`（连接是明文，或引用的远程协议不是 Triple）、`handshake_failed`（TLS 层报错：证书不受信任、对端报警、对端回的不是 TLS 数据）、`no_expectation`（建流时求不出期望，两种模式都拒绝：调用不经过滤器链、又不是 Dubbo 取元数据的那两个接口；或读不到调用的接口名，多半是 Dubbo 版本变了）。放行的原因是 `allowed`，提供方的 injvm 调用是 `local`。连接未就绪不是身份判定、不记这个指标（2.1.7 起；之前记作 `handshake_failed`）：取不到连接、连接已断开、握手没在本次调用的剩余时间内完成（封顶 3 秒）、握手途中连接断开或读写失败（包括提供方还是明文、认不出 TLS 就关连接，这时看消费端 `SslClientTlsHandler` 的 ERROR），调用方看到“请求未发出：到 <接口> 的连接未就绪（…）”，统一重试按未发出处理，看 `dubbo.consumer.retries` 与 `dubbo.consumer.retry.giveups`。提供方把所有调用都记成 `no_identity` 时，开 `com.kellen.config.dubbo.tls.patch` 的 DEBUG 看过渡补丁 2 读不到对端证书的原因（某个通道类读不到 `getNioChannel` 只在第一次记）。消费端换证书后各连接重建 TLS 上下文的结果看 `fleet.rpc.identity.consumer.refreshes{result}`，`failure` 记 WARN，之后的重连仍出示旧证书。证书与续期看 `fleet.identity.renewals`（`method` 为 `cert` 或 `approle`）与 `fleet.identity.certificate.remaining`。启动时报“去掉了身份过滤器”，查报错里的接口与 filter，以及服务和 Dubbo 配置里的 `dubbo.provider.filter`、`dubbo.consumer.filter`；报错的接口是 `org.apache.dubbo.metadata.MetadataService`、filter 为 `-default`（提供方 `DefaultApplicationDeployer` 记 ERROR、错误码 5-14，服务照常起来但没有元数据服务）是 2.1.5 的回归，升到 2.1.6。策略推送没生效，看 `fleet.rpc.identity.policy.updates{result=rejected}` 与 ERROR 日志里的原因。不要把 `org.apache.hc.client5.http` 调到 DEBUG：它会把 OpenBao 的令牌与 AppRole 的 `secret_id` 原样写进日志（2.1.5 起发现开着会记一条 WARN）；排查 OpenBao 连接看 `OpenBaoCertificateAuthorityClient` 的日志、续期指标与 OpenBao 的审计日志。
- 回滚：模式改回 `off` 并重启，Dubbo 回到明文。

## 内部 HTTP mTLS（2.2.0 起）

服务身份第二期：fleet 内部的 HTTP 调用也走双向 TLS——网关到各服务、服务到服务（内部 HTTP 客户端）、rag 到检索引擎、Prometheus 到各服务，调用方都出示 SPIFFE 证书，服务端按策略表的 HTTP 部分核对调用方身份。原有的应用层认证（访问令牌、运维令牌 `actuatorReq`、客户端凭证令牌）全部保留，mTLS 是在它们之下多加的一层；网关 7100 的浏览器入口不变。身份核心在子制品 `com:fleet-identity`（不依赖 Dubbo 与 Servlet，网关单独引入它）。

- 模式：`fleet.security.http.mode`（Nacos `FLEET_SECURITY/fleet-security-policy.yaml`，`off` 要加引号）。

  | 模式 | 服务端 | 调用方 |
  |---|---|---|
  | `off` | 明文 HTTP | 明文 |
  | `permissive` | HTTPS，客户端证书可选；没出示或不在白名单只记 `would_reject` | HTTPS，带客户端证书，核对对端身份 |
  | `strict` | HTTPS；没有证书或不在白名单回 403（握手照常完成） | 同上 |

  启动模式按 JVM 锁定（同 RPC）：启动时 off 的 JVM 一直明文；启动时不是 off 的，运行中 permissive 与 strict 可经 Nacos 互换，改成 off 按 permissive 处理。HTTP 的宽松模式不收明文：从 off 切到 permissive 时，调用方（各服务、网关、Prometheus、引擎）要一起改用 HTTPS。
- 策略表：`fleet.security.trust-domain`；`fleet.security.http.management-callers`（Actuator 端点与独立管理端口上的全部请求）、`default-callers`（其余业务接口）、`routes`（具名路由：`service`、`paths` 路径模式、`callers`，按顺序取第一条；名字不能用 `management`、`default`）。推送整份重绑，不合法就拒收并计 `fleet.http.identity.policy.updates{result=rejected}`，继续用上一份；启动模式不是 off 而策略不合法时启动失败。
- 服务端接线：启动模式不是 off 时，`FleetHttpSecurityEnvironmentPostProcessor` 以最高优先级设 `server.ssl.bundle=fleet-identity`、`server.ssl.client-auth=want` 与 Nacos `secure`（独立管理端口同样设 `management.server.ssl.*`）；证书包 `fleet-identity` 由 `FleetIdentitySslBundleRegistrar` 按当前身份在内存建，换证后 `SslBundleRegistry#updateBundle` 成对更新，Tomcat 与 Netty 不用重启，新连接见新证书、已建立的连接不动。`client-auth` 用 `want` 是为了运行中能在 permissive 与 strict 间切换：strict 的拒绝在应用层。显式写 `server.ssl.enabled=false`（或独立管理端口的 `management.server.ssl.enabled=false`）就启动失败；只有网关用 `fleet.security.http.server-tls=false` 让主端口保持明文。
- 判定：servlet 服务的 `HttpPeerIdentityFilter` 挂到每一条安全链（发布 `Customizer<HttpSecurity>`，`SecurityContextHolderFilter` 之前；2.2.2 起，HTTP 启动模式不是 off 时任一条链缺它就启动失败），身份只取 TLS 握手验过的客户端证书（不取请求头）；放行的身份放进请求属性，用 `HttpCallerIdentity.of(request)` 读。指标 `fleet.http.identity.decisions{side=server|client, route, result=allowed|rejected|would_reject, reason}`，非放行各记一条 WARN（链路、路由、对端身份、原因）。
- 内部 HTTP 客户端：`FleetInternalHttp#webClient(服务)`、`#restClient(服务)` 经 Nacos 加 Spring Cloud LoadBalancer 选实例；带有效灰度授权时目标改成 `<服务>-canary-<标签>` 并给目标重签授权，选不到就失败、不回落；对端身份按目标服务的稳定身份核对（灰度实例出示的也是稳定身份），不符时请求不发出，记 `side=client`、`reason=server_mismatch`；TLS 模式下负载均衡之后的地址必须是 https，注册中心的实例没声明 TLS 就抛 `InsecureInstanceException`、请求不发出，记 `reason=insecure_instance`（2.2.2 起）。响应式调用在建请求时用 `attribute(FleetInternalHttp.CANARY_ATTRIBUTE, CanaryContext.get())` 带上灰度快照。令牌仍由调用方叠加 `FleetOAuth2Clients`，响应式的用 `.apply(clients.webClientConfiguration(注册ID))`：负载均衡在 `boundedElastic` 线程上往下调，排在后面的过滤器换了线程，只挂 `webClientFilter` 取不到当前用户。
- 客户端 TLS：`FleetTlsContexts.jdkClient`、`nettyClient` 用身份来源的动态密钥管理器与 `SpiffeTrustManager`（按当前信任包做 PKIX、按 SPIFFE ID 核对、不做主机名校验），换证书时作废上下文里缓存的会话（TLS 1.3 会话恢复不重新出示证书）。
- 排查：调用方握手失败看原因链里的 `CertificateException`（“对端身份是 …，不是期望的身份”）与 `fleet.http.identity.decisions{side=client}`；服务端拒绝看 `side=server` 的 `reason`（`no_identity` 没出示证书、`caller_not_allowed` 不在名单、`foreign_trust_domain`）；strict 下运维探测没带证书得到的是 403 不是连接失败。证书包换新看 INFO “证书包 fleet-identity 已换成新证书”。
- 回滚：Nacos 把 `http.mode` 改回 `permissive` 立即生效；要回到明文，改成 `off` 并把各服务、网关、Prometheus、引擎一起重启回明文。
- 已知边界：不设连接最长寿命，换证书与收紧模式只对新连接生效；strict 下没证书的连接也能完成握手，再由应用层回 403。

## Keycloak 侧约定

- 客户端与受众命名 `github-<服务>`；网关客户端 `github-gateway` 是机密客户端，只开授权码，PKCE S256 必填。
- 用户档案（Keycloak 24 起默认启用声明式用户档案，未声明的属性会被丢弃）声明了 `user_id`，只许管理员查看与修改；资料都选填（user 服务不收集邮箱与姓），首次登录只要求改临时口令。用户名与昵称（`firstName`）以 user 服务为准、由它经 Admin API 写入，用户在账号控制台只能看不能改；域开了「允许改用户名」，管理员改名才能同步。
- `github-api` 作用域给网关的用户令牌加受众 `github-api`、`github-ai` 与 `user_id` 声明；`github-ai` 客户端自带 `user_id` 映射器（不分配 `github-api` 作用域，避免交换后的令牌受众扩大）。

## 禁止事项

- 不自签令牌，不信任任何 HTTP 头传来的身份、角色、权限或租户。
- 不为任何客户端开直接授权（密码模式，RFC 9700 要求不再使用）或隐式模式；测试也走授权码 + PKCE。
- 不把令牌、客户端密钥写进日志、URL 查询串、异常信息、Git、Wiki 或 Nacos 明文。
- 不在没有令牌时调用下游，不把 `jws-algorithms` 放宽到 RS256 以外，不给出站 provider 配 issuer-uri。
- 不在业务服务里另写令牌解析、JWKS 拉取或令牌请求；需要新能力时扩展 utils 的自动配置。

## 测试

- 单元测试：测试夹具 `com.kellen.security.oauth2.test.FakeIssuer`（本机回环随机端口提供 OIDC 发现文档与公钥集、签发 RS256 令牌，2.0.8 起取代 utils 自己的 `TestKeycloak` 与各服务复制的 `FakeIssuer`）配 `MockMvc` 或真实 HTTP，走 Spring Boot 真实的 issuer 发现；业务上下文用 `StubSecurityContextRpcService`。
- 消费者用测试夹具：`testImplementation "com:utils:${utilsVersion}:test-fixtures"`（Gradle `java-test-fixtures`，utils 不发 `.module`，按分类器依赖），不再在服务里复制签发方替身。
- CI 集成测试：`KeycloakContainerIT` 用 Testcontainers 起 Keycloak 26.8.2，导入 `src/test/resources/keycloak/github-dev-realm.json`，验证真实登录、受众拒绝与令牌交换；本机没有 Docker 时跳过。
- 真库测试：`KeycloakLiveTest` 对 NAS 的 `github-dev` 域跑同样三条，只在设置了 `FLEET_KC_TEST_ISSUER` 时运行。测试用户与私有 env 由本机工具 `~/.config/kellen-github/tools/kc_test_user.py ensure` 建立；运行方法：

```bash
( set -a; . ~/.config/kellen-github/phase5/fleet-kc-test.env; set +a; ./gradlew test --tests 'com.kellen.security.oauth2.KeycloakLiveTest' -x :fleet-observability:test )
```
