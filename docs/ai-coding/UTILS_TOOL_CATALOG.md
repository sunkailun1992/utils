# utils 工具类归类目录

本文件按能力域整理 `utils` 现有工具类和配置类，方便 AI 或开发者快速判断应该复用、调整或继续收敛哪些类。

## 一、统一响应与错误处理

核心类：

- `com.kellen.utils.response.ApiResponse`：统一响应对象，字段为 `success`、`code`、`data`、`errorMessage`、`traceId`、`timestamp`；`traceId` 取当前 OTel 链路（与响应头同值），没有时不输出；`timestamp` 固定按 GMT+8 取值；`fail(...)` 为泛型，可直接用于有类型的接口。
- `com.kellen.utils.enumeration.ReturnCode`：统一错误码枚举。编码按阿里巴巴 Java 开发手册分 A/B/C 三类，成功为 `"0"`；常量为英文大写下划线（如 `SUCCESS`、`USER_PASSWORD_ERROR`），属性为 `getCode()`、`getMessage()`；编码与文案一经发布不再修改，`ReturnCodeTest` 按快照逐项比对。
- `com.kellen.utils.exception.ApiExceptionHandler`：全局异常处理基类，继承 Spring 的 `ResponseEntityExceptionHandler`，服务用 `@RestControllerAdvice` 子类启用。
- `com.kellen.utils.exception.CommittedResponseExceptionResolver`（2.7.2 起，自动装上）：响应已经开始输出以后才出错时的收尾，排在 Spring 自己那一组异常处理器前面。对方自己断开了的只记 DEBUG；别的抛给容器，由它记错误、断开连接，调用方看得出没收全。还没开始输出的不归它管。
- `com.kellen.utils.exception.BusinessException`：业务异常。
- `com.kellen.utils.exception.RpcException`：RPC 调用异常。
- `com.kellen.utils.exception.UserException`：携带 `ReturnCode` 的用户异常。

使用原则：

- 新接口统一返回 `ApiResponse`。
- 新业务错误统一选择 `ReturnCode`，不要新增中文或拼音常量。
- 不恢复旧 `Json` 返回对象。
- 异常处理统一进入 `ApiExceptionHandler`，避免 Controller 重复拼失败响应；边算边发的接口开始输出以后再出错，按[编码规范](PROJECT_CODING_SPEC.md)的“错误码与异常”处理。
- HTTP 状态码约定：业务与参数校验异常回 200 加 `success=false`；Spring MVC 标准异常保留 Spring 的状态码（400 回 `A0400`，其他 4xx 回 `A0001`）；未知异常回 500 加 `B0001`；Spring Security 的鉴权异常原样抛出，由 Spring Security 回 401 或 403。
- 子类不要再为 `Exception`、`HttpMessageNotReadableException` 等基类已处理的异常写处理方法，否则 Spring 启动时报 `Ambiguous @ExceptionHandler`。
- SQL 与 RPC 异常只返回错误码默认文案，底层报错原文不交给客户端。

## 二、认证、安全与上下文

核心类：

- `com.kellen.security.oauth2.FleetResourceServerAutoConfiguration`：OAuth2 资源服务器自动配置（配了 issuer-uri 的服务自动接入），配置前缀 `fleet.security.oauth2`（`FleetOAuth2Properties`），详见 [认证规范](AUTH_SPEC.md)。
- `com.kellen.security.oauth2.SecurityContextRpcService` / `SecurityContextResult`：按 `user_id` 加载业务上下文的 Dubbo 契约，由 user 服务提供。只在用户上下文模式 off 时由资源服务器调用；2026-12-08 起策略表不再登记，远程调用被拒，2.2.6 之后的发版删除。
- `com.kellen.security.oauth2.UserContextRpcService` / `SignedSecurityContext`（2.2.5 起）：凭事务令牌取 user 签名的业务上下文的 Dubbo 契约，`current()` 不带参数，用户与租户取自令牌，由 user 服务提供。`SecurityContextSource` 是资源服务器取业务上下文的来源，缺省 bean 名 `securityContextSource`：用户上下文模式 off 时交给 `ResolveSecurityContextSource`，否则用 `com.kellen.security.txn.TxnSecurityContextSource`。
- `com.kellen.security.oauth2.SecurityUserCache`：业务上下文两级缓存（Caffeine → Redis），按灰度或稳定路由（2.1.2 起）与用户版本分键，user 服务改动用户后调用 `bumpVersion`。
- `com.kellen.security.oauth2.FleetAuthenticationToken` / `MachineAuthenticationToken`：用户令牌与机器令牌的认证结果。
- `com.kellen.security.oauth2.client.FleetOAuth2Clients`：出站令牌（客户端凭证、RFC 8693 令牌交换）的 `RestClient` 拦截器、`WebClient` 过滤器与 `WebClient` 构建配置（`webClientConfiguration`，2.2.3 起，建请求时记下当前用户）。
- `com.kellen.security.config.ActuatorSecurityConfig`：独立 Actuator 安全链，health 公开，其余端点使用外置 `security.actuator.token` 与 `actuatorReq` 校验，缺失时失败关闭。
- `com.kellen.security.SecurityUser`：当前登录用户模型。
- `com.kellen.security.UserContextHolder`：用户上下文（TransmittableThreadLocal）。

使用原则：

- `com.kellen.security.identity`：服务身份（SPIFFE X.509 证书，2.1.3 起；2.2.0 起在子制品 `com:fleet-identity`，utils 以 api 引入，不依赖 Dubbo 与 Servlet）。`FleetWorkloadIdentityAutoConfiguration`（任一链路启动模式不是 off 时做启动检查、起续期的身份来源；信任域读 `fleet.security.trust-domain`）、`SecurityMode`、`SecurityStartupModes`（各链路的 JVM 启动模式）、`IdentityProperties`（配置前缀 `fleet.security.identity`）、`RenewingWorkloadIdentitySource`、`IdentityFileStore`、`WorkloadIdentityValidator`、`openbao.OpenBaoCertificateAuthorityClient`、`openbao.TransitOperations` 与 `openbao.OpenBaoTransit`（fleet-identity 1.0.3 起：按指定版本做 ES256 签名、读各版本公钥，user 的令牌服务用；证书认证登录与换证后重新登录由包内的 `OpenBaoSession` 负责；签名计 `fleet.identity.transit.sign`；测试夹具 `FakeTransit`）。fleet-identity 1.3.0 起可以在 Kubernetes 上取证：`fleet.security.identity.openbao.bootstrap=kubernetes` 凭 Pod 的投射令牌登录，信任包可从私有目录外读（`bundle.file`），共用的 OpenBao 实例按 `openbao.namespace` 分环境，见 [认证规范](AUTH_SPEC.md)「服务身份」。Dubbo 接线是 utils 的 `com.kellen.config.dubbo.tls.FleetDubboIdentityAutoConfiguration`（RPC 启动模式不是 off 时装身份桥）。
- `com.kellen.security.mtls`（`com:fleet-identity`，2.2.0 起）：`SpiffeTrustManager`（按当前信任包做 PKIX、按 SPIFFE ID 核对、不做主机名校验）、`FleetTlsContexts`（`jdkClient`、`nettyClient`、`exactly`、`inTrustDomain`，换证时作废缓存的会话）。
- `com.kellen.security.http`（`com:fleet-identity`，2.2.0 起）：内部 HTTP 的安全策略（配置前缀 `fleet.security.http`）。`HttpSecurityPolicy`、`HttpSecurityPolicySource`、`HttpAccessPolicy`、`HttpIdentityDecisions`（`fleet.http.identity.decisions`）、`FleetHttpSecurityEnvironmentPostProcessor`（锁定 HTTP 启动模式、设端口 TLS）、`FleetIdentitySslBundleRegistrar`（证书包 `fleet-identity`）。1.3.0 起策略多一个开关 `anonymous-probes`（缺省关）：`HttpAccessPolicy#anonymousProbe(方法, 路径)` 判断没有证书的存活、就绪探针能不能放行，Kubernetes 上才开。详见 [认证规范](AUTH_SPEC.md)「内部 HTTP mTLS」。
- `com.kellen.security.http.servlet`（2.2.0 起）：`HttpPeerIdentityFilter`（挂在 Actuator 链与资源服务器链里核对调用方证书身份）、`HttpCallerIdentity`。2.5.1 起还有 `FleetSecurityHeadersAutoConfiguration`：每条安全链的安全响应头在请求开头写（Spring Security 自带的 `setShouldWriteHeadersEagerly`），不等过滤器链返回后在接口线程上补写，免得和流式接口推送的线程同时改响应头。
- `com.kellen.security.rpc`：服务间调用的安全策略。`RpcSecurityProperties`（配置前缀 `fleet.security.rpc`：模式、策略表；信任域 2.2.0 起取共用的 `fleet.security.trust-domain`）、`RpcAccessPolicy`（2.2.5 起另给出接口的 `UserContextRule` 与申请方要的范围 `requesterScope`）、`RpcCallerContext`（提供方读调用方身份）。
- `com.kellen.config.dubbo.tls`：Dubbo mTLS 接入。`FleetCertProvider`（证书 SPI；消费端经 `FleetClientTls` 把长期用的 TLS 上下文直接交给 Dubbo，2.7.1 起）、`ServiceIdentityFilter`（提供方放行调用方）、`ServerExpectationFilter` 与 `ServerIdentityClientStreamFactory`（消费方核对服务端），`patch` 子包是两处过渡补丁（读对端证书链、读调用自带的接口名，各有删除条件与守护测试）。2.2.5 起另有事务令牌的两个过滤器：`TxnTokenConsumerFilter`（消费方给要求用户上下文的接口带上本请求的令牌）、`TxnTokenProviderFilter`（`kellenTxnTokenProvider`，提供方验令牌、核对范围、租户与方法权限码后建立用户上下文）。
- `com.kellen.security.txn`（2.2.5 起）：用户上下文令牌。
  - 令牌与验证：`TxnTokens`（声明名、类型、头与附件名、端点路径）、`TxnTokenVerifier` 与 `VerifiedTxnToken`、`TxnJwkSources` / `RemoteTxnJwkSetSource`（从 user 取公钥集合，灰度实例在 user 也有灰度实例时取灰度 user）、`SignedContextCodec`（签名的业务上下文）。
  - 申请方：`TxnTokenSession`（每个外部请求一张、用到才申请）、`TxnTokenSessions`（资源服务器开会话、核对入站 `Txn-Token` 头）、`TxnTokenBinding`（会话绑在处理请求的线程上）、`HttpTxnTokenServiceClient`（向 user 的令牌服务申请）、`TxnSecurityContextSource`（凭令牌取业务上下文）。
  - 提供方与模式：`TxnTokenContext`（读本次调用验过的令牌）、`UserContextModes`（`fleet.security.user-context.mode`）、`UserContextGuard`（业务核对按模式处置）、`UserContextDecisions`（`fleet.user.context.decisions`）。
  - 自动配置：`FleetUserContextAutoConfiguration`（总是注册）、`FleetTxnTokenAutoConfiguration`（配了信任域才生效）。详见 [认证规范](AUTH_SPEC.md)「用户上下文令牌」。

- 业务代码通过 `UserContextHolder.get()` 读取当前用户。
- 请求结束必须清理用户上下文。
- 身份只来自 Keycloak 访问令牌（Dubbo 提供方经 user 按访问令牌签发的事务令牌得知用户，2.2.5 起）；自签 JWT（jjwt、`JwtUtils`）与旧 Redis token 用户模式已在第5阶段删除。
- 密钥、token、签名串不得写入普通业务日志。

- `com.kellen.http.internal`（2.2.0 起）：`FleetInternalHttp`（服务之间的内部 HTTP 客户端：`webClient(服务)`、`restClient(服务)`，经 Nacos 加 Spring Cloud LoadBalancer 选实例、灰度不回落、mTLS 按目标服务核对身份；2.5.0 起按“服务 + 泳道”熔断并限制并发，拒绝时抛原因为 `CallRejectedIOException` 的 I/O 失败）、`FleetInternalHttpProperties`（2.5.0 起，各段超时与连接池，前缀 `fleet.http.internal`）。灰度去向由 `CanaryPolicy` 决定（2.7.0 起，原来的 `CanaryTargetResolver`、`InstanceCanaryLane` 已删）。
- `com.kellen.traffic`（子制品 `com:traffic-canary`，2.7.0 起重写）：`CanaryPolicy`（谁走灰度、这一跳去哪、收到的凭据认不认，都问它；规则来自 Nacos `canary.yaml`，推送后立刻换新）、`CanaryRules`（一组校验过的规则）、`CanaryRoute`（一跳的去向）、`CanaryContext`（当前请求的灰度标记，换线程用 `callWith` 带着走）、`CanaryGrant`（45 秒的签名凭据）。业务代码一般不直接用，见 [灰度规范](CANARY_SPEC.md)。
- `com.kellen.http.sse.SseHeartbeat`（2.5.0 起）：`keepAlive(流)` 给 `Flux<ServerSentEvent<T>>` 加心跳，一订阅就发一行注释（`:keep-alive`），之后每 15 秒一行；原来的流结束、报错或被取消时一起停，读得慢时多出来的心跳丢掉。流式对话的接收方据此分清“还在想”和“卡死了”。servlet 服务用它要 2.5.1 起：2.5.0 的第一行偶尔和 Spring Security 补写安全头、观测过滤器读响应头撞在一起，响应被截断。

## 三、租户、数据源与 MyBatis-Plus

核心类：

- `com.kellen.utils.context.TenantContextHolder`：租户上下文（TransmittableThreadLocal）。
- `com.kellen.security.TenantBoundary`：请求点名的目标租户与活动租户的边界（2.0.7 起）；`require(tenantId)` 只放行自己的活动租户，平台超级管理员可点名任一租户，否则 403。
- `com.kellen.security.config.TenantProperties`：租户请求头配置。
- `com.kellen.config.dubbo.DubboContextPropagationFilter`：Dubbo RPC 上下文透传。
- `com.kellen.config.web.ReqInterceptor`：HTTP 请求租户上下文初始化。
- `com.kellen.utils.context.DynamicSourceTtl`：动态数据源上下文，`peek()` 只读不补位。
- 数据源不再由 utils 自写配置：各服务用 dynamic-datasource 原生 `spring.datasource.dynamic.*`，`application.yml` 放连接池与 Seata 参数，Nacos 放 master、gray 地址与账号；`seata` 固定 `true`，由 dynamic-datasource 按 AT 包装 Seata 代理。
- Flyway：utils 以 `api` 带上 `spring-boot-starter-flyway` 与 `flyway-database-postgresql`，不放迁移；MyBatis-Plus 的顺序探测器让 `SqlSessionTemplate` 等 Flyway 迁移完成。`config.flyway.EarlyFlywayMigration` 在创建任何 Bean 之前先按 `spring.flyway.*` 迁移，数据源包 Seata 代理时库里已有 `undo_log`。
- `com.kellen.config.mybatis.MyBatisPlusConfig`：MyBatis-Plus 插件配置。
- `com.kellen.config.mybatis.MybatisPlusSecurityProperties`：MyBatis-Plus SQL 安全插件开关配置。
- `com.kellen.config.mybatis.MyMetaObjectHandler`：MyBatis-Plus 自动填充处理器；插入填创建时间、更新时间、创建人、更新人、租户与创建部门，更新刷新更新时间与更新人；没有登录用户时不填人和部门，已有值不覆盖。
- `com.kellen.datapermission.DataPermissionSqlHandler`：数据权限条件，直接构造 JSqlParser 表达式（本人与部门为等值条件，部门树与自定义为 `IN`），只对配了规则的表生效，默认本人列 `create_by`、部门列 `create_dept`；内部异常不吞掉。
- `com.kellen.entity.EntityBase`、`com.kellen.entity.TenantEntityBase`：实体基类两层，前者保留全部公共字段（审计字段按 RuoYi-Vue、RuoYi-Vue-Plus、JeecgBoot 等主流项目的多数命名），后者再加租户ID与创建部门。

当前边界：

- 只保留 `master` 与 `gray` 两个数据源。
- Druid 连接池的借出前校验、空闲检测、保活与连接、读取超时（毫秒）写在各服务 `application.yml` 的 `spring.datasource.dynamic.druid`；JDBC URL 不带 `connectTimeout`、`socketTimeout`，见[超时单位说明](../postgresql-druid-timeouts.md)。
- `version` 只作为 MyBatis-Plus 乐观锁字段。
- `MyBatisPlusConfig` 按 MyBatis-Plus 官方顺序注册插件：多租户、数据权限 → 分页、乐观锁 → 非法 SQL 检查、防全表更新删除。
- `IllegalSQLInnerInterceptor` 与 `BlockAttackInnerInterceptor` 属于默认安全边界，关闭前必须补充原因、替代防护和测试。
- MyBatis-Plus `SqlInjector` 只允许作为 Mapper 通用方法扩展点，不作为 SQL 注入防护能力。
- 需要租户隔离的调用必须显式维护 `TenantContextHolder` 生命周期。
- 接口参数或请求体里的 `tenantId` 不能直接写进 `TenantContextHolder`：先过 `TenantBoundary.require(tenantId)`，越出活动租户就拒绝（平台超级管理员除外）。
- Dubbo 透传只透传可信上下文，不把业务参数当作租户隔离依据。

## 四、AOP 与幂等

utils 当前没有切面。原有的请求日志切面与防重复提交从未生效，已在 1.6.8 删除（见文末）。以后需要防重复提交时，对照主流项目（RuoYi-Vue-Plus `@RepeatSubmit`、芋道 `@Idempotent` 等）的切面写法新增，键名包含租户、用户与方法，异常时释放。

## 五、Spring Boot 基础配置

核心类：

- `com.kellen.config.async.AsyncConfig`：异步线程池（线程名前缀 `async-`），任务装饰器见「可观测性」。
- `com.kellen.config.dubbo.DubboContextPropagationFilter`：Dubbo 动态数据源、租户和 Seata XID 透传配置。
- `com.kellen.config.dubbo.DubboExtensionPropertiesAliasConfig`：给租户、流量治理配置 Bean 补上 Dubbo 扩展按 setter 名查找用的别名，让透传过滤器拿到 Spring 绑定的配置。
- `com.kellen.config.dubbo.UnprocessedRequestFilter`：Dubbo 调用端协议层过滤器（2.1.1 起），同步调用在连接不可用时不发请求、标记“未发出”，并记下本次提供方对该方法的幂等声明。
- `com.kellen.config.dubbo.ConsumerRetryClusterFilter`：Dubbo 调用端集群层过滤器（2.1.1 起），全部同步调用的统一重试：未发出的透明重试到超时，声明了幂等的方法在请求发出后的连接类失败按次数、退避与令牌桶预算重试；带重试指标与日志。见 `RPC_API_CODING_SPEC.md`「调用端统一重试」。
- `com.kellen.config.dubbo.SecurityPropagationExclusion`：Dubbo `ConfigPostProcessor` 扩展（2.1.2 起），给所有引用与服务排除 Dubbo 自带的 Spring Security 认证传递过滤器（`authenticationPrepare`、`contextHolderParametersSelectedTransfer`、`authenticationResolver`、`authenticationExceptionTranslator`），认证对象与访问令牌不随 Dubbo 调用传递。见 `RPC_API_CODING_SPEC.md`「Dubbo 调用不带认证对象」。
- `com.kellen.config.dubbo.CallerLimitClusterFilter`、`CircuitBreakerClusterFilter`：Dubbo 调用端集群层过滤器（2.5.0 起，顺序 90,000 与 110,000，夹着统一重试），按“接口 + 泳道”限制同时在途的同步调用、每次尝试过熔断；拒绝时回 `RESOURCE_EXHAUSTED`、不重试。计数与开关在 `fleet-resilience` 的 `FleetResilience`。见 `RPC_API_CODING_SPEC.md`「熔断与并发上限」。
- `com.kellen.config.dubbo.ProviderLimitFilter`：Dubbo 提供方过滤器（2.5.0 起，顺序 −15,000），整个进程同时处理的请求数有上限，满了回 `RESOURCE_EXHAUSTED`。
- `com.kellen.config.dubbo.LocalRejection`（2.5.0 起）：本进程拒绝、请求没有发出时（接口不在身份策略表、取不到事务令牌等）在调用对象上做的标记，熔断不把它算成对方的失败；新加的本地拒绝抛出前要调 `mark`。
- `com.kellen.config.dubbo.ProviderExceptionFilter`：Dubbo 提供方过滤器（2.5.0 起，顺序 −200,000：在 Dubbo 的上下文、性能剖析、指标过滤器里面，其余提供方过滤器外面），出口统一整形异常，替换 Dubbo 自带的 `ExceptionFilter`：经过提供方过滤器链出去的只剩 `RpcException`（码与消息）、Triple 状态异常（码与描述）与一句固定的 `RuntimeException`，不带原因、被抑制的异常和栈；原异常记一次 ERROR。整形与记日志自己出错也照样回那句固定的话。
- `com.kellen.config.dubbo.ProviderTraceContextCapture`：Dubbo 提供方过滤器（2.5.0 起，顺序 0），在 OTel agent 开的服务端 span（顺序 −1）里记下链路上下文，`ProviderExceptionFilter` 记日志时恢复，日志带上这个 span 的 trace_id。
- `com.kellen.config.dubbo.ExceptionFilterExclusion`：Dubbo `ConfigPostProcessor` 扩展（2.5.0 起），给每个服务的 `filter` 追加 `-exception`，去掉 Dubbo 自带的 `ExceptionFilter`，引用不动。
- `com.kellen.config.dubbo.DubboProfilerInitializer`：Dubbo `ScopeModelInitializer` 扩展（2.2.6 起），Dubbo 建框架模型时关掉它的简单采样（官方叫“请求耗时采样”，对应 QoS 命令 `disableSimpleProfiler`）。这个采样默认开启，调用用时超过超时的 75% 就把全部附件写进 WARN，事务令牌与灰度授权也在里面。不设开关；慢调用看链路追踪与指标。见 `RPC_API_CODING_SPEC.md`「慢调用的附件不进日志」。
- `com.kellen.config.web.CanaryGrantBindingFilter`：认证之前写入灰度授权与流量治理上下文的 Servlet 过滤器（2.1.2 起），由 `ReqConfig` 注册，顺序 `HIGHEST_PRECEDENCE + 14`、只处理 REQUEST 派发；只写入有效授权、不拒绝，拒绝仍由 `ReqInterceptor` 在认证之后做；核验没通过时给请求留标记（`GRANT_REJECTED_ATTRIBUTE`），资源服务器据此不让业务上下文经过缓存。见 `AUTH_SPEC.md`。
- `com.kellen.config.web.CanaryRequestContext`（包内）：灰度授权核验与流量治理上下文的共用规则，`ReqInterceptor` 与 `CanaryGrantBindingFilter` 共用，避免两份实现各自演变。
- `com.kellen.config.redis.RedisCacheConfig`：Redis 缓存配置，值序列化器为 Spring Data Redis 4 的 Jackson 3 `GenericJacksonJsonRedisSerializer`，多态类型只放行 `com.kellen.` 与 `java.` 包。
- `com.kellen.config.redis.RedisLockAutoConfiguration`：自动配置，有 `RedissonClient` 时装配 `RedissonLocker` 并设入 `LockUtil`。
- `com.kellen.config.redis.RedissonRetryAutoConfiguration`（2.5.0 起）：Redisson 失败只重发 1 次、间隔 100–200 毫秒；命令与连接超时取 `spring.data.redis.timeout`、`connect-timeout`（Nacos `redis.yaml` 里 1 秒、2 秒），Redis 卡住时一条命令最坏约 2.2 秒。
- `com.kellen.config.json.JsonUtilAutoConfiguration`：自动配置，容器启动后让 `JsonUtil` 改用 Spring Boot 配好的 `JsonMapper`。
- `com.kellen.config.swagger.Swagger`：OpenAPI 配置。

使用原则：

- Redis 连接、`StringRedisTemplate` 与 `RedissonClient` 由 Spring Boot 与 `redisson-spring-boot-starter` 按 `spring.data.redis.*` 自动配置，不在 utils 里手工建连接。
- 上传大小用 `spring.servlet.multipart.*` 配置，由需要上传的服务自己声明。
- 优雅停机用 Spring Boot 自带的 `server.shutdown=graceful`（3.4 起默认），需要先下线再停机时用 Spring Cloud 自带的 `serviceregistry` 端点。
- 配置类应只负责框架装配，不混入业务流程。
- 新增配置属性要写清楚默认值、来源和消费者。
- 对外暴露的运维端点必须明确安全边界。

## 六、通用基础工具

核心类：

- `com.kellen.utils.json.JsonUtil`：JSON 工具，方法名对照 Hutool `JSONUtil`：`toJsonStr`、`toBean`、`toList`；容器内使用 Spring Boot 配好的 `JsonMapper`。
- `com.kellen.utils.http.OkHttpUtils`：OkHttp 调用工具，共享单例客户端，使用 JDK 默认证书与主机名校验；`send` 返回响应体文本，非 2xx 抛 `IOException`。
- `com.kellen.utils.http.IpUtils`：`getClientIp`（Hutool `JakartaServletUtil.getClientIP`，回环统一为 `127.0.0.1`）、`getLocalIp`、`isInnerIp`（Hutool `NetUtil.isInnerIP`）。
- `com.kellen.utils.convert.GeneralConvertor`：通用转换工具（基于 Hutool `BeanUtil`，嵌套对象与集合深拷贝，行为与原 Dozer 实现一致）。

使用原则：

- 优先复用已有工具类，不新增功能重复的 `CommonUtils`；能直接用 Hutool、Spring、OkHttp 等现成能力的不自己实现。
- HTTP、Redis、JSON 工具涉及外部系统或序列化边界，修改后必须增加调用方验证。
- 访问自签名的内部服务时，为该服务单独配置信任库，不在 `OkHttpUtils` 里放开校验。

## 七、分布式锁

核心类：

- `com.kellen.utils.redisson.Locker`：锁接口。
- `com.kellen.utils.redisson.RedissonLocker`：Redisson 锁实现，`unlock` 只释放当前线程持有的锁。
- `com.kellen.utils.redisson.LockUtil`：锁工具门面。
- `com.kellen.utils.redisson.LockAcquireException`：等待超时或被中断时抛出。

使用原则：

- 优先用回调式 `executeWithLock` / `runWithLock`：在等待时间内加锁，不传租约由 Redisson 看门狗续期，`finally` 里只释放自己持有的锁。
- 分布式锁 key 必须包含业务域、租户、用户或资源 ID，避免不同业务互相阻塞。
- 锁等待时间必须按业务风险设置，不使用无界等待。

## 八、第三方平台封装

对象存储：

- `com.kellen.storage.PrivateObjectStorageService`：X File Storage 私有存储门面，统一 OSS / COS / S3 兼容（RustFS 等，AWS SDK v2）的对象存在性、短时 GET 签名与服务端上传，POST 表单策略（返回 `UploadPolicy`）只有 OSS、COS；2.4.0 起不是 Spring bean，调用方用自己装配的 `FileStorageService` 构造；所有者与 token 授权由业务服务维护。
- `com.kellen.storage.DisplayTokenUtils`：私有文件展示 token 的哈希与常量时间比对，业务表只存哈希。

使用原则：

- 第三方工具不得在日志中输出 accessKey、secret、token。
- SDK 调用失败应转换成业务可识别异常，避免上抛不稳定 SDK 异常结构。
- 平台专属配置对象和通用工具逻辑要分离。

## 九、枚举、常量与校验

核心类：

- `com.kellen.utils.enumeration.HttpType`：HTTP 请求体类型（`FORM`、`JSON`、`XML`）。
- `com.kellen.utils.enumeration.HttpWay`：HTTP 方式枚举。
- `com.kellen.utils.verify.Phone`：手机号校验注解，按 Hutool `PhoneUtil.isMobile`（13–19 号段），使用注解自身提示语，空值通过，可标在字段、方法、参数与容器元素上。
- `com.kellen.utils.verify.check.PhoneValidator`：手机号校验器。

使用原则：

- 通用枚举才能留在 `utils`。
- 明显业务专属枚举应迁回业务项目，避免公共包变成业务字典仓库。
- 校验工具和校验注解需要同时说明校验目标、空值策略和错误提示。

## 十、消息队列（RocketMQ）

核心类（rocketmq-spring 2.3.6，客户端 5.5.1；只在服务配了 `rocketmq.name-server` 时装配）：

- `com.kellen.utils.mq.MqTemplate`：发送工具，底层是 `RocketMQTemplate`。`send` 同步发送，失败抛 `MqSendException`；`sendAfterCommit` 在事务提交后发送、回滚不发，提交后失败只记日志。
- `com.kellen.utils.mq.MqSendOptions`：发送选项，`withTag`、`withKeys`、`withDelay`（1 秒到 3 天）、`withOrderKey`（不能与延时同用）。
- `com.kellen.utils.mq.MqHeaders`：消息属性名（`fleet_` 前缀）：租户、操作人用户与部门、数据源标记、泳道与灰度标签。
- `com.kellen.config.mq.MqRocketMqInitializer`：Bean 后置处理器（照芋道的 `TenantRocketMQInitializer`），给生产者挂发送钩子、给每个监听容器的消费者挂消费钩子，并按实例泳道改写消费组与订阅。
- `com.kellen.config.mq.MqContextSendMessageHook`、`MqContextConsumeMessageHook`：发送时补上下文属性；消费前还原租户、操作人与数据源标记，消费后恢复原值。
- `com.kellen.config.mq.MqLaneSelector`：灰度实例的消费组名与 SQL92 订阅，以及一条消息归不归本服务的灰度实例处理（2.7.0 起；原来的 `MqInstanceLane` 已删）。

使用原则：

- 发送用 `MqTemplate`，消费用 `@RocketMQMessageListener` 加 `RocketMQListener<T>`；不直接用 RocketMQ 原生客户端，不用 `RocketMQTemplate` 的异步发送与单向发送。
- 只支持单条消费；消费必须幂等。
- 配置、命名、账号授权与灰度消息见 [消息队列规范](MQ_SPEC.md)。

## 十一、收敛原则

- 如果类只服务单个业务项目，应迁回业务项目；只有个别服务用到的依赖或配置，由该服务自己声明。
- 过时、小众、从未生效或已被替代且无人使用的工具直接删除，不为「以后可能用」保留；判断在用要看服务实际引用，以及 Spring 组件是否真正生效（注解要有切面驱动）。
- 保留的工具，写法与命名对照同类的多个主流项目，以多数做法为准，不以单个项目为准（如 Hutool、OkHttp、Redisson、MyBatis-Plus、Spring Boot；后台框架对照 RuoYi-Vue、RuoYi-Vue-Plus、JeecgBoot、芋道 ruoyi-vue-pro 等）。
- 删除或迁移前必须先用 `rg` 检查 `utils` 与消费者项目引用。

### 已移除（2.4.0）

- MinIO 平台、`io.minio:minio` 及其独有依赖：MinIO 社区版服务端已停更、仓库已归档；S3 兼容存储改走 X File Storage 的 `AmazonS3V2FileStorage`（AWS SDK v2），服务端换成 RustFS。
- `ObjectStorageConfig`（`@EnableFileStorage`）与 `x-file-storage-spring`：唯一消费者 ai 自己装配 `FileStorageService`，Spring 装配没人用；X File Storage 换成核心包 `x-file-storage-core`。
- 连 NAS 的真库测试及其环境变量开关（含 `KeycloakLiveTest` 与 MinIO 冒烟）：改成 `src/integrationTest` 里的容器测试，见下文「容器集成测试支撑子制品」。

### 已移除（1.6.8）

- 钉钉机器人、阿里云短信、直播、函数工作流、旧 `OssUtils`，以及 `CommonAliyunProperties`、`CommonWechatProperties`、`SmsEnum`：无人使用，告警已由 Grafana 负责。
- 请求日志写 ES（`RequestRequiredAspect`、`@RequestRequired`、`com.kellen.log.*`、`ElasticsearchConfig`、`RequestUtil`、`MethodsBean`、`MethodsJudge`）：切面从未生效，日志已由 OTel 进 ES，参数校验用 Bean Validation。
- 防重复提交（`@PreventRepeat`、`PreventRepeatInit`、`PreventRepeatException`、`@Methods`、`MethodsInit`、`MethodsParam`、`ReflectionUtils`）：唯一驱动者是上面的切面，从未生效。
- `PdfUtils`（PDF 由 rag 引擎、OCR 与 Gotenberg 处理）、`RabbitMqConfig`（1.7.2 起由第十节的 RocketMQ 消息模块取代）、`ActuatorInterceptor`、`@DynamicDataSource`（用 dynamic-datasource 自带的 `@DS`）。
- `DateException`、`ParameterNullException`、`SignException`、`SmsException`：无人抛出。
- `ServiceShutDownEndpoint`、`MultipartConfig`、`DataSourceUtil`、`SensitiveStrategyConfig`、`ConfigClientController`：分别改用 Spring Boot 优雅停机与 `serviceregistry` 端点、服务自配 `spring.servlet.multipart.*`、`DynamicSourceTtl`、mybatis-mate 默认策略、Spring Boot 与 Redisson 自动配置。
- 依赖：Dozer（换 Hutool）、Orika、Aviator、javax.mail、commons-collections4、Guava 的显式声明（Guava 仍由 Seata 传递引入并锁定版本）、Jedis、iText、font-asian、PDFBox、`spring-boot-starter-amqp`、`spring-boot-starter-data-elasticsearch`、`aliyun-java-sdk-core` 的显式声明、`aliyun-java-sdk-fnf`；`spring-boot-starter-websocket` 与 `poi-ooxml` 改由使用它们的服务声明。

### 已移除的重复工具类（1.3.0）

以下薄包装类已删除，请直接使用类路径上已有的主流库，不要再引入同名自定义工具：

- 字符串：`org.apache.commons.lang3.StringUtils` 或 `cn.hutool.core.util.StrUtil`（原 `convert.StringUtils`）。
- 对象类型：`cn.hutool.core.util.ObjectUtil` / `org.springframework.util.ObjectUtils`（原 `convert.ObjectUtils`）。
- Map：`cn.hutool.core.map.MapUtil`（原 `convert.MapUtils`）。
- 集合流：`cn.hutool.core.collection.CollStreamUtil` 或 JDK Stream（原 `convert.StreamUtils`）。
- 对象映射：统一用 `convert.GeneralConvertor`（原 Orika 版 `convert.BeanMapper`）。
- 高精度数字：`cn.hutool.core.util.NumberUtil` / `BigDecimal.compareTo`（原 `math.BigDecimalUtils`）。
- 统一社会信用代码：`cn.hutool.core.util.CreditCodeUtil`（原 `validation.CreditCodeUtil`）。
- 动态代理：按需自建 `InvocationHandler`（原 `reflect.Invoker`，无人使用）。

以下零引用的工具类也已删除，需要时改用 Hutool 或迁回业务项目：

- 邮件：`cn.hutool.extra.mail.MailUtil`（原 `email.EmailUtils`/`email.EmailAccount`）。
- Excel：`cn.hutool.poi.excel.ExcelUtil`（原 `excel.ExcelExportUtil`；POI 需由使用的服务自行声明）。
- RSA：`cn.hutool.crypto.asymmetric.RSA`（原 `auth.RsaUtils`）。
- Redis：直接用 `StringRedisTemplate` / `RedisCacheConfig`（原 `redis.RedisUtils`）。
- 文件类型：`cn.hutool.core.io.FileTypeUtil`（原 `file.FileFormat`）。
- 公式 `math.FormulaUtils`、WebSocket 推送 `websocket.WebSocketUtils`、IP 归属 `http.AddressUtils`（含硬编码密钥，已随类删除）、枚举 `enumeration.LenEnum`/`NumericEnum`：均零引用删除，需要时迁回业务项目。

## 可观测性

- `com.kellen.observability.TraceContextSnapshot`：捕获有效 OTel trace/span 标识，无活动 span 返回空字段，不回退业务 MDC。
- `com.kellen.observability.TraceContextTaskDecorator`：提交时捕获 OTel 上下文与租户、用户、数据源等 TransmittableThreadLocal 上下文（`TtlRunnable`），执行后恢复工作线程原值，不复制 MDC；没有它，线程池复用线程时会沿用创建该线程那次请求的租户。

## 轻量HTTP观测子制品

`fleet-observability` 独立发布 `com:fleet-observability:0.1.0`，提供类型安全JSON投影、真实OTel关联、一次终态Servlet/Reactive适配。Spring/Web栈compileOnly，不为网关或Agent传入完整utils依赖；安全边界与实际验证入口见 [HTTP安全结构化观测](../fleet-http-observability.md)。

## 服务间熔断子制品

`fleet-resilience` 独立发布 `com:fleet-resilience:1.0.0`（2.5.0 起），utils 以 api 引入，网关单独引入；不依赖 Dubbo、Servlet 与 Reactor：

- `com.kellen.resilience.FleetResilience`（bean `fleetResilience`）：调用方按“目标 + 泳道”的熔断（`enterAttempt`）与并发名额（`enterCall`），提供方每个进程的并发名额（`enterRequest`），网关长接口只看是否打开（`requireNotOpen`）；指标 `fleet.resilience.*` 加 Resilience4j 自带的一套。
- `ResilienceSettings`、`ResilienceMode`：Nacos `traffic-governance.yaml` 的 `fleet.resilience`，三档 off、observe、enforce，整组校验通过才换上，改了不用重启（`FleetResilienceAutoConfiguration`）。
- `CallRejectedException`（原因 `BREAKER`、`CALLER_LIMIT`、`PROVIDER_LIMIT`）、`AttemptPermit`、`ConcurrencyPermit`、`HttpFailures`（内部 HTTP 的结果怎么记入熔断）。

接入、什么算失败、指标与日志见 [fleet-resilience/README.md](../../fleet-resilience/README.md)。

## 容器集成测试支撑子制品

`fleet-test-support` 独立发布 `com:fleet-test-support:1.1.2`（2.4.0 起），只进各仓库 `integrationTest` 套件的类路径，utils 的 POM 不依赖它：

- `com.kellen.test.containers.TestImages`：中间件镜像目录，每个固定版本与多架构摘要，版本与 NAS 一致。
- `com.kellen.test.containers.TestSecrets`：每次运行现生成的口令、令牌、密钥与资源名；`assertAbsent` 核对日志与报错里没有带出。
- `SharedPostgres`（加基类 `PostgresqlSchemaFixture`）、`SharedRocketMq`、`SharedNacos`、`SharedSeata`、`SharedRustFs`、`SharedKeycloak`、`SharedRedis`（1.1.0 起，前面挡 Toxiproxy 造卡住、断开）：每个测试 JVM 一份的共用容器，凭据现生成，启动失败记住原因。
- `FleetImageNameSubstitutor`：设了 `FLEET_TEST_REGISTRY_PREFIX` 时把镜像改从内网镜像仓库拉。

用法与规矩见 [fleet-test-support/README.md](../../fleet-test-support/README.md)。
