# 测试分层规范

## 定位

`utils` 是公共基础能力包，测试重点是工具类、上下文、过滤器、自动配置和消费者兼容性。

## 主流分层

- 单元测试：工具类、DTO、上下文 holder、小逻辑，使用 JUnit 5 + AssertJ。
- 组件测试：Dubbo Filter、AOP、配置类、拦截器等可用真实对象和轻量 Spring 上下文验证。
- 自动配置测试：优先使用 `ApplicationContextRunner` 或最小 Spring 上下文。
- 消费者编译测试：修改公共 API 后必须编译直接依赖的业务服务。

## assertThat 规则

`assertThat` 是断言工具，可以继续使用。它适合验证工具类和小逻辑，但不能把纯对象断言包装成业务接口测试。

## SpringBootTest 规则

`utils` 默认不需要完整 `@SpringBootTest`。只有自动配置、过滤器注册、AOP 或 Spring Bean 生命周期必须验证时，才使用最小 Spring 上下文。

## 外部环境

- 单元测试（`test`）不连接真实 Nacos、数据库、Redis、RocketMQ 或对象存储。
- 用到中间件的测试一律是 `src/integrationTest` 里以 `IT` 结尾的容器测试，由 fleet-test-support 起临时容器，只在 CI 上实际跑；本机没有 Docker 时整类跳过。CI 的汇总检查（`scripts/check-integration-tests.py`）核对每个 `*IT` 类都实际跑了、没有跳过，报告不早于本次检出。`integrationTest` 套件都设 `outputs.upToDateWhen { false }`：本仓库开着构建缓存，不设的话会直接回放上次的结果，一个容器都不起也全绿。
- 单元测试直接读仓库里的文件（如 `ops/` 下的配置）时，在 `test` 任务里用 `inputs.files(...)` 声明：不声明的话，只改那个文件时测试不会重跑。
- 不再有连 NAS 的环境变量开关，也不需要测试凭据。
- 涉及网络、并发、超时的容器测试，合入前在分支上用 `workflow_dispatch` 连跑三次，全绿才合（代替本机连续三轮）。
- 容器测试要留下实测值（例如 `RedisFailureIT` 测的 Redis 卡住后多久失败）时，用 `System.out` 打一行以“实测 ”开头的文字：根项目的 `integrationTest` 只把这类行转到构建日志，CI 成功时也看得到；其余标准输出照旧只进测试报告（报告只在失败时上传）。
- 涉及外部组件时优先 fake、stub、Testcontainers 或专用测试 profile。OpenBao 用 Testcontainers 起真实实例（`OpenBaoContainerIT`，含 Transit 签名后由 Nimbus 验过的用例），本机没有 Docker 时跳过，CI 里跑。
- 事务令牌与 Transit（2.2.5 起）在单元测试里不连 OpenBao：签令牌用 utils 测试夹具 `com.kellen.security.txn.test.TestTxnTokens`（P-256 钥在测试运行时生成，按设计的缺省声明签发，`mint` 的回调可改任一声明，`rotate()` 加新版本），Transit 用 fleet-identity 测试夹具 `com.kellen.security.identity.openbao.FakeTransit`。两者都可注入 `Clock`；私钥不提交进仓库。
- 真实 Triple 加 TLS 的用例与过渡补丁的守护测试标 `@Tag("tls")`，不进 `test`，由 `tlsTest` 单独串行跑：它设 `-Dio.netty.handler.ssl.defaultEndpointVerificationAlgorithm=NONE`（等同过渡补丁 1 在启动早期的设置，这个属性只在 Netty 首次加载时读一次）。`check` 依赖 `tlsTest`，`./gradlew clean build` 会跑；改了 TLS 或 Dubbo 接入相关代码，提交前跑 `./gradlew tlsTest`。子项目 `fleet-identity` 的 `tlsTest` 是单独的 JVM 测试套件（`src/tlsTest`，自带 Tomcat、Netty 与 Actuator，起真实 Web 服务器测服务端 TLS 与换证书）；它的 `test` 类路径不带 Servlet 与 Dubbo（`FleetIdentityClasspathTest` 守住这一点），根项目的 `./gradlew tlsTest` 一并执行两者。HTTP 与 RPC 的启动模式按 JVM 记在 `SecurityStartupModes`（先记先得），起 Spring 应用的测试在起上下文前用 `SecurityStartupModes.resetForTests()` 清掉。
- 不把测试依赖的真实账号、密钥或生产配置写入仓库。

## 测试稳定性

- 测试结果只能由输入决定，不依赖真实时间、线程调度、连接复用、端口、执行顺序或本机遗留状态。需要时间的逻辑注入 `Clock`；等待异步结果用有总时限的条件等待，不用固定 `Thread.sleep` 赌时序。
- 本地 HTTP 桩服务每个测试独占随机端口，并在 `@AfterEach` 停止。同一测试对同一被测实例请求多次时，桩响应设 `Connection: close`，不依赖 JDK `HttpServer` 的 keep-alive 连接回收时序。更复杂的桩可评估 MockWebServer 或 WireMock，新增依赖按依赖变更处理。
- 测试里起的服务（Spring Boot 的 Tomcat 与 Reactor Netty、JDK `HttpServer`、MockWebServer）一律只绑回环地址 `127.0.0.1`，客户端连同一个字面地址。Spring Boot 设 `server.address`；有独立管理端口时再设 `management.server.address`（管理端口与主端口相同时 Spring Boot 不许设它）。要先取空闲端口或“没人监听的端口”，也在 `127.0.0.1` 上取（`new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))`）。原因（2026-12-15 在 macOS 上实测）：通配地址（JDK 缺省是 IPv6 双栈）能与别的进程只在 `127.0.0.1` 上的监听共用同一端口号，端口 0 也会被分到这样的端口，连 `127.0.0.1` 的请求就进了那个进程（`FleetHttpServerTlsTest` 偶发 PKIX 失败）。绑回环地址时内核不会分到这样的端口，显式端口撞上时直接报端口已占用。Linux 上的行为未单独验证。Dubbo 把 `127.*` 当作任意地址，仍然绑在通配地址上，所以它的端口先在回环地址上取，再核对通配地址上也没人占：`DubboTestPorts.free()` 取到后关掉地址复用、在通配地址上显式绑一次，绑不上就换一个（2026-12-25 一次全量里，回环上取到的端口正被别的进程占着通配地址，Dubbo 绑定报 Address already in use；macOS 按顺序分配临时端口，不是探完被抢）。`TlsDubboHarness` 另有“导出时端口被占就换一个重来”。各 TLS 测试里的 `doesNotStartBesideAnotherProcessListeningOnItsLoopbackPort` 守住这一点。
- 容器的宿主端口交给 Docker 随机映射（`withExposedPorts` 加 `getMappedPort`），不自己定。只有服务要把宿主端口告诉客户端、非得在启动前写进配置时才自己挑（目前只有 `SharedRocketMq` 的 broker：RocketMQ 没有单独的“对外公布端口”），从系统自动分配的那一段之外挑，并先核对没人占用。不能用端口 0 取一个再放掉：它和 Docker 随机映射的宿主端口出自同一段（Linux 缺省 32768–60999），放掉以后、容器启动之前，别的容器可能分到同一个号。原因（2026-12-29 CI 上碰过一次）：夹具给 broker 取好端口以后先起 namesrv，这中间只起了它一个容器，它分到了同一个号，broker 起不来，报 `port is already allocated`。`SharedRocketMqTest` 守住这一点。
- 连接池、事件循环、静态单例、系统属性等进程级共享状态，不能成为测试之间的隐含依赖；用到时写明隔离方式，不依赖测试类或测试方法的执行顺序。
- 只核对 TLS 握手进展的用例（如建流工厂等握手、握手途中断开）用 Netty 本地通道（`LocalChannel`）模拟对端，不经网络、不占端口；要在“调用正等着握手”时触发对端动作，就让调用在另一线程里跑，等它进入 `TIMED_WAITING` 再动作，不用 `sleep` 赌时序。
- 新增或修改涉及网络、并发、超时、流式的测试，合并前本机连续三轮运行该测试类全部通过：`./gradlew test --rerun --tests '<测试类全名>'`；容器测试本机跑不了，按「外部环境」在分支 CI 上连跑三次。
- 偶发失败按缺陷处理：先查明原因再修，不用自动重试、放宽断言、`@Disabled` 或删除测试换取通过。确需临时禁用时，在注解里写明原因与恢复条件，并在交付说明中列出。
- 测试任务只对 Netty 的 `io.netty.util.collection.IntObjectHashMap` 关 JVM 断言（`build.gradle` 给全部测试任务加 `-da:io.netty.util.collection.IntObjectHashMap`），其余类照常开，`TestJvmAssertionScopeTest` 核对范围。原因（2026-12-02 查明）：Dubbo 3.3.7 回收 HTTP/2 流控额度时，在业务线程上查连接的流表（这个哈希表不是线程安全的）；开着断言时事件循环同时删表项会抛 `AssertionError`，同批排队的回包任务无人执行，Triple 调用卡到超时（开断言时单线程连续调用 2.5 秒，约三成会出现一次）。生产不开断言，多数情况是偶尔跳过一次回收（大响应的流控窗口可能逐渐用尽）；也可能把额度记到别的流上；并发扩容时若查表抛错，正文已被读走却没交出，一元调用会以成功返回 null（罕见）。上游 3.3 分支提交 d1d1bde70 已把查表与回收一起放进事件循环；升到含该提交的 Dubbo 后 `DubboFlowControlOffEventLoopGuardTest` 会失败，届时删掉这个参数和这两个测试。
- 容器集成测试的 JVM 关掉 Seata 的表结构定时检查（`build.gradle` 给 `integrationTest` 设系统属性 `client.rm.tableMetaCheckEnable=false`，Seata 先读同名系统属性）。原因（2026-12-16 查明）：Seata 2.6.0 按资源号登记表结构刷新线程，登记时直接顶掉同资源号的旧线程却不让它停下；master 与 gray 指向同一个库时（`ServiceDataSourceBlock` 的两个数据源），两个 AT 代理资源号相同，先登记的线程成了孤儿。孤儿线程自己的刷新时刻从不更新，启动满 60 秒后每秒检查一次，每次去找表里登记的那个线程投递刷新事件；所在上下文关闭、登记被删掉以后，下一次检查就抛空指针（上下文不到 60 秒就关闭的，在启动满 60 秒时抛）。awaitility 等待期间会把任何线程未捕获的异常算到正在等待的用例头上，所以随后正好在等待的容器测试会失败（当天 `RocketMqIT.sendAndReceiveWithContext` 就是这样）。这个属性对整个测试 JVM 生效，表结构仍在 AT 代理第一次用到表时读取；测试不检验表结构的定时刷新。等 Seata 登记时先停掉旧线程，或投递刷新事件时容忍登记已删，就去掉这个属性。生产上的影响另报维护者处理：服务启动满 60 秒后，孤儿线程每秒都往登记的线程投递一次刷新事件，表结构约每一两秒刷新一次（按设计是每 60 秒一次）。
- RocketMQ 推模式消费者的测试，发消息前要等消费者就绪：分到主题的全部队列，而且 broker 认到了它当前的订阅版本（`RocketMqIT#awaitReady`）。原因（2026-12-16 据失败时的诊断：四个队列都在拉，位点一个没动；对照客户端 5.5.1 的代码）：RocketMQ 5.5.1 客户端分到的队列一变就换订阅版本，再用 `tryLock` 发心跳；锁被别的心跳占着时这次心跳直接放弃，broker 仍是旧版本，带新版本的拉取一律回“订阅不是最新”，要等下一次定时心跳（缺省 30 秒一次）才恢复。只等分到队列的用例偶尔 30 秒收不到消息。
- 本机 macOS 通过不代表 CI 的 Linux 通过；只在一个平台验证过的结论要写明平台。

## 必跑命令

```bash
./gradlew clean test publishToMavenLocal
```
