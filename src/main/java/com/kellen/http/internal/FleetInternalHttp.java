package com.kellen.http.internal;

import com.kellen.http.internal.CanaryTargetResolver.CanaryRoutingException;
import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.resilience.AttemptPermit;
import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.ConcurrencyPermit;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.HttpFailures;
import com.kellen.security.http.HttpAccessDecision;
import com.kellen.security.http.HttpAccessReason;
import com.kellen.security.http.HttpIdentityDecisions;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.mtls.FleetTlsContexts;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.cloud.client.loadbalancer.LoadBalancerRequestFactory;
import org.springframework.cloud.client.loadbalancer.LoadBalancerRequestTransformer;
import org.springframework.cloud.client.loadbalancer.reactive.LoadBalancerClientRequestTransformer;
import org.springframework.cloud.client.loadbalancer.reactive.ReactiveLoadBalancer;
import org.springframework.cloud.client.loadbalancer.reactive.ReactorLoadBalancerExchangeFilterFunction;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.http.client.support.HttpRequestWrapper;
import org.springframework.util.ClassUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 服务之间的内部 HTTP 客户端（设计第二期；第二期计划取舍 6；熔断、并发上限与各段超时见服务间熔断设计稿“内部 HTTP”）：
 *
 * <ul>
 *   <li>经服务发现（Nacos）加 Spring Cloud LoadBalancer 选实例，基址是 {@code https://<服务>}（HTTP 启动模式 off 时 {@code http://}）。</li>
 *   <li>灰度照网关：先按 {@link CanaryTargetResolver} 把目标改成 {@code <服务>-canary-<标签>}、给目标重签授权并剥掉调用方带来的授权头，
 *   再交给 LoadBalancer；选不到实例就失败，不回落稳定实例。</li>
 *   <li>每个目标服务一个连接池（一个 JDK {@link HttpClient}），带本服务的客户端证书，按目标服务的稳定身份
 *   {@code spiffe://<信任域>/<服务>} 核对对端（灰度实例出示的也是稳定身份）；不符时握手失败、请求不发出，记
 *   {@code fleet.http.identity.decisions{side=client, reason=server_mismatch}}。</li>
 *   <li>TLS 模式下负载均衡之后地址必须是 https：注册中心的实例没声明 TLS（Nacos 没有 secure 元数据时 LoadBalancer 会把 https 基址
 *   重建成 http）就抛 {@link InsecureInstanceException}、请求不发出，记 {@code reason=insecure_instance}（终审 C1）。走不走 TLS 由本服务的
 *   模式决定，注册中心的自报信息只可能导致拒绝，不可能导致降级。</li>
 *   <li>熔断（{@link FleetResilience}）按“目标 + 泳道”各一个：目标是稳定服务名，泳道是 {@code stable} 或灰度标签，由灰度过滤器写进请求属性。
 *   只看到响应头为止：没按时收到响应头、连接断开或连不上、对方回 429/502/503/504 算失败，其余状态码（含 500）算对方答了；负载均衡选不到
 *   实例、证书或身份不符、连接池排队超时、调用方取消不计（{@link HttpFailures}）。流式应答开始以后再中断，不计。</li>
 *   <li>并发上限：{@link #restClient} 每个目标、每个泳道同时在途的调用数（{@code fleet.resilience.max-concurrent-calls}），过熔断之前占名额，
 *   应答关掉才归还；{@link #webClient} 用连接池，目标的每个实例最多 {@link FleetInternalHttpProperties#maxConnections()} 条连接，排队超过
 *   {@link FleetInternalHttpProperties#acquireTimeout()} 就拒绝。流式应答一直占着连接，信号量只能管到响应头，所以流式客户端不用信号量。</li>
 *   <li>熔断打开、并发已满时请求不发出，按 I/O 失败抛出，原因是 {@link CallRejectedIOException}：{@code RestClient} 包成
 *   {@code ResourceAccessException}，{@code WebClient} 包成 {@link WebClientRequestException}。</li>
 *   <li>超时（{@link FleetInternalHttpProperties}）：连接 2 秒，两种客户端都用；{@code RestClient} 从发出请求到读完应答 5 秒，调用处可另给；
 *   {@code WebClient} 过熔断以后等响应头 8 秒，超时算失败；之后最多 45 秒没收到正文数据就以出错结束，不计入熔断。{@code WebClient} 的两种超时
 *   都包成 {@link WebClientRequestException}，原因是 {@link HttpTimeoutException}。超时与连接池不随熔断开关变。</li>
 *   <li>{@link #webClient} 在服务带 reactor-netty（WebFlux）时用 Netty 连接器（取消流式响应会真正关掉上游连接，上游随之停下），
 *   没有时用 JDK 连接器（没有连接数上限，其余照旧）；{@link #restClient} 用 JDK 客户端。关闭时不等在途请求（流式响应可能永不结束）。</li>
 * </ul>
 *
 * <p>过滤器从外到内：调用方加在最前的（事务令牌，访问令牌用 {@code FleetOAuth2Clients#webClientConfiguration} 或 {@code #interceptor}）
 * → 灰度 → 选实例 → 熔断 → 核对身份 → 发送。取令牌在熔断外面：Keycloak 变慢不算目标服务的失败。</p>
 *
 * <p>响应式调用在订阅时可能已换线程，排在灰度过滤器前面的过滤器也可能换线程（取访问令牌在 {@code boundedElastic} 线程上）：
 * {@link #webClient} 建请求时（{@code get()} 等）就把当前线程上的灰度授权快照放进 {@link #CANARY_ATTRIBUTE}，调用方也可以自己带；
 * 都没有时取灰度过滤器所在线程上的灰度授权。</p>
 */
public class FleetInternalHttp implements AutoCloseable {

    /** 请求属性：调用方带来的灰度授权快照（{@link CanaryContext.Snapshot}）。 */
    public static final String CANARY_ATTRIBUTE = FleetInternalHttp.class.getName() + ".canary";

    /** 请求属性：灰度过滤器定下的泳道，熔断按它分开统计。 */
    private static final String LANE_ATTRIBUTE = FleetInternalHttp.class.getName() + ".lane";

    private static final String STABLE_LANE = "stable";

    /** 对方回 429、502、503、504 时记的失败类别。 */
    private static final String OVERLOADED = "overloaded";

    private static final String HOP = "http_consumer";

    private final CanaryTargetResolver canary;

    private final ReactiveLoadBalancer.Factory<ServiceInstance> loadBalancers;

    private final LoadBalancerClient loadBalancer;

    private final WorkloadIdentitySource identity;

    private final String trustDomain;

    private final FleetResilience resilience;

    private final FleetInternalHttpProperties properties;

    private static final boolean REACTOR_NETTY = ClassUtils.isPresent("reactor.netty.http.client.HttpClient",
            FleetInternalHttp.class.getClassLoader());

    private final ConcurrentMap<String, HttpClient> clients = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, ClientHttpConnector> connectors = new ConcurrentHashMap<>();

    private final List<Runnable> disposers = new CopyOnWriteArrayList<>();

    /**
     * @param canary        灰度目标
     * @param loadBalancers 响应式 LoadBalancer
     * @param loadBalancer  阻塞式 LoadBalancer
     * @param identity      身份来源；HTTP 启动模式 off 时为 {@code null}（明文）
     * @param trustDomain   信任域；明文时可为空
     * @param resilience    熔断与并发上限；不要时传 {@link FleetResilience#disabled()}
     * @param properties    各段超时与连接池
     */
    public FleetInternalHttp(CanaryTargetResolver canary, ReactiveLoadBalancer.Factory<ServiceInstance> loadBalancers,
                             LoadBalancerClient loadBalancer, WorkloadIdentitySource identity, String trustDomain,
                             FleetResilience resilience, FleetInternalHttpProperties properties) {
        this.canary = Objects.requireNonNull(canary, "canary");
        this.loadBalancers = Objects.requireNonNull(loadBalancers, "loadBalancers");
        this.loadBalancer = Objects.requireNonNull(loadBalancer, "loadBalancer");
        this.identity = identity;
        this.trustDomain = trustDomain;
        this.resilience = Objects.requireNonNull(resilience, "resilience");
        this.properties = Objects.requireNonNull(properties, "properties");
        if (identity != null && (trustDomain == null || trustDomain.isBlank())) {
            throw new IllegalStateException("内部 HTTP 走 TLS，但 fleet.security.trust-domain 未配置");
        }
    }

    /**
     * @param service 目标服务名（{@code spring.application.name}）
     * @return 调用这个服务的 WebClient 构造器
     */
    public WebClient.Builder webClient(String service) {
        return WebClient.builder()
                .baseUrl(baseUrl(service))
                .clientConnector(connector(service))
                .defaultRequest(FleetInternalHttp::rememberCanary)
                .filter(canaryFilter(service))
                .filter(new ReactorLoadBalancerExchangeFilterFunction(loadBalancers,
                        identity == null ? List.of() : List.of(requireTls(service))))
                .filter(resilienceFilter(service))
                .filter(identityMismatchFilter(service));
    }

    /**
     * 同 {@link #restClient(String, Duration)}，总时限取 {@link FleetInternalHttpProperties#readTimeout()}。
     *
     * @param service 目标服务名（{@code spring.application.name}）
     * @return 调用这个服务的 RestClient 构造器
     */
    public RestClient.Builder restClient(String service) {
        return restClient(service, properties.readTimeout());
    }

    /**
     * 调用这个服务的 RestClient，每次调用一个总时限：从发出请求到读完应答（关掉应答正文）超过它，就断开并抛
     * {@code ResourceAccessException}（原因是 {@link HttpTimeoutException}）。连接超时取 {@link FleetInternalHttpProperties#connectTimeout()}。
     *
     * @param service 目标服务名（{@code spring.application.name}）
     * @param timeout 每次调用的总时限；为空时取 {@link FleetInternalHttpProperties#readTimeout()}
     * @return 调用这个服务的 RestClient 构造器
     */
    public RestClient.Builder restClient(String service, Duration timeout) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(client(service));
        requestFactory.setReadTimeout(timeout == null ? properties.readTimeout() : timeout);
        return RestClient.builder()
                .baseUrl(baseUrl(service))
                .requestFactory(requestFactory)
                .requestInterceptor(canaryInterceptor(service))
                .requestInterceptor(new LoadBalancerInterceptor(loadBalancer, new LoadBalancerRequestFactory(loadBalancer,
                        identity == null ? List.of() : List.of(requireTlsBlocking(service)))))
                .requestInterceptor(resilienceInterceptor(service))
                .requestInterceptor(identityMismatchInterceptor(service));
    }

    /**
     * 立即关掉连接，不等在途请求（{@code HttpClient#close} 会一直等到流式响应结束）。
     */
    @Override
    public void close() {
        clients.values().forEach(HttpClient::shutdownNow);
        clients.clear();
        disposers.forEach(Runnable::run);
        disposers.clear();
        connectors.clear();
    }

    private String baseUrl(String service) {
        SpiffeId.forService(trustDomain == null ? "unused" : trustDomain, service).serviceName();
        return (identity == null ? "http://" : "https://") + service;
    }

    private ClientHttpConnector connector(String service) {
        return connectors.computeIfAbsent(service, name -> REACTOR_NETTY
                ? NettyConnectors.create(name, identity, trustDomain, properties, disposers)
                : new JdkClientHttpConnector(client(name)));
    }

    private HttpClient client(String service) {
        return clients.computeIfAbsent(service, name -> {
            HttpClient.Builder builder = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(properties.connectTimeout());
            if (identity != null) {
                builder.sslContext(FleetTlsContexts.jdkClient(identity,
                        FleetTlsContexts.exactly(SpiffeId.forService(trustDomain, name))));
            }
            return builder.build();
        });
    }

    /**
     * 建请求时（{@code webClient.get()} 等）记下当前线程上的灰度授权：排在灰度过滤器前面的过滤器可能换线程（取访问令牌在
     * {@code boundedElastic} 线程上），到灰度过滤器时线程变量里已经没有了。调用方之后自己设的 {@link #CANARY_ATTRIBUTE} 覆盖它。
     */
    private static void rememberCanary(WebClient.RequestHeadersSpec<?> request) {
        CanaryContext.Snapshot snapshot = CanaryContext.get();
        if (snapshot != null) {
            request.attribute(CANARY_ATTRIBUTE, snapshot);
        }
    }

    private ExchangeFilterFunction canaryFilter(String service) {
        return (request, next) -> {
            CanaryContext.Snapshot snapshot = request.attribute(CANARY_ATTRIBUTE)
                    .filter(CanaryContext.Snapshot.class::isInstance).map(CanaryContext.Snapshot.class::cast)
                    .orElseGet(CanaryContext::get);
            CanaryTarget target;
            try {
                target = canary.resolve(service, snapshot);
            } catch (CanaryRoutingException e) {
                TrafficRouteObservation.record(HOP, "canary", "rejected");
                return Mono.error(e);
            }
            ClientRequest routed = ClientRequest.from(request).url(withHost(request.url(), target.discoveryName()))
                    .headers(headers -> {
                        headers.remove(CanaryGrant.HEADER);
                        target.grantHeader().ifPresent(grant -> headers.set(CanaryGrant.HEADER, grant));
                    })
                    .attribute(LANE_ATTRIBUTE, lane(snapshot)).build();
            if (snapshot == null) {
                return next.exchange(routed);
            }
            return next.exchange(routed)
                    .doOnNext(response -> TrafficRouteObservation.record(HOP, "canary",
                            response.statusCode().value() == 503 ? "unavailable" : "selected"))
                    .doOnError(error -> TrafficRouteObservation.record(HOP, "canary", "failed"));
        };
    }

    private ClientHttpRequestInterceptor canaryInterceptor(String service) {
        return (request, body, execution) -> {
            CanaryContext.Snapshot snapshot = CanaryContext.get();
            CanaryTarget target;
            try {
                target = canary.resolve(service, snapshot);
            } catch (CanaryRoutingException e) {
                TrafficRouteObservation.record(HOP, "canary", "rejected");
                throw e;
            }
            request.getHeaders().remove(CanaryGrant.HEADER);
            target.grantHeader().ifPresent(grant -> request.getHeaders().set(CanaryGrant.HEADER, grant));
            request.getAttributes().put(LANE_ATTRIBUTE, lane(snapshot));
            URI routedUri = withHost(request.getURI(), target.discoveryName());
            HttpRequest routed = new HttpRequestWrapper(request) {
                @Override
                public URI getURI() {
                    return routedUri;
                }
            };
            if (snapshot == null) {
                return execution.execute(routed, body);
            }
            try {
                var response = execution.execute(routed, body);
                TrafficRouteObservation.record(HOP, "canary", "selected");
                return response;
            } catch (IOException | RuntimeException e) {
                TrafficRouteObservation.record(HOP, "canary", e instanceof IllegalStateException ? "unavailable" : "failed");
                throw e;
            }
        };
    }

    /** 灰度目标解析成功之后的泳道：没有灰度授权是 {@code stable}，有就是授权里的标签。 */
    private static String lane(CanaryContext.Snapshot snapshot) {
        return snapshot == null ? STABLE_LANE : snapshot.grant().tag();
    }

    /**
     * 响应式：选到实例之后过熔断，在核对身份之前。订阅时拿许可（每次重新订阅各算一次），从这里开始计等响应头的时间；收到响应头按状态码记，
     * 出错按 {@link HttpFailures#category} 记，调用方取消不计。正文另加间隔超时。
     */
    private ExchangeFilterFunction resilienceFilter(String service) {
        Duration headerTimeout = properties.responseHeaderTimeout();
        return (request, next) -> Mono.defer(() -> {
            AttemptPermit attempt;
            try {
                attempt = resilience.enterAttempt(service, laneOf(request.attribute(LANE_ATTRIBUTE).orElse(null)));
            } catch (CallRejectedException rejected) {
                return Mono.error(requestFailure(request, new CallRejectedIOException(rejected)));
            }
            return next.exchange(request)
                    .timeout(headerTimeout, Mono.error(() -> requestFailure(request, new HttpTimeoutException(
                            "调用 " + service + " 等响应头超过 " + headerTimeout.toMillis() + " 毫秒"))))
                    .doOnNext(response -> recordStatus(attempt, response.statusCode()))
                    .doOnError(error -> HttpFailures.category(error).ifPresentOrElse(attempt::failed, attempt::ignored))
                    .doFinally(signal -> attempt.ignored())
                    .map(response -> withBodyGapTimeout(service, request, response));
        });
    }

    /** 正文两段数据（含第一段）之间最多隔多久；到点以出错结束，这时熔断早已按响应头记过。 */
    private ClientResponse withBodyGapTimeout(String service, ClientRequest request, ClientResponse response) {
        Duration gap = properties.bodyGapTimeout();
        return response.mutate().body(body -> body.timeout(gap, Flux.<DataBuffer>error(() -> requestFailure(request,
                new HttpTimeoutException("调用 " + service + " 超过 " + gap.toMillis() + " 毫秒没有收到正文数据"))))).build();
    }

    private static WebClientRequestException requestFailure(ClientRequest request, IOException cause) {
        return new WebClientRequestException(cause, request.method(), request.url(), request.headers());
    }

    /**
     * 阻塞式：选到实例之后先占并发名额，再过熔断，在核对身份之前。熔断在收到响应头时就记；名额到应答关掉才还。
     */
    private ClientHttpRequestInterceptor resilienceInterceptor(String service) {
        return (request, body, execution) -> {
            String lane = laneOf(request.getAttributes().get(LANE_ATTRIBUTE));
            ConcurrencyPermit slot;
            AttemptPermit attempt;
            try {
                slot = resilience.enterCall(service, lane);
            } catch (CallRejectedException rejected) {
                throw new CallRejectedIOException(rejected);
            }
            try {
                attempt = resilience.enterAttempt(service, lane);
            } catch (CallRejectedException rejected) {
                slot.close();
                throw new CallRejectedIOException(rejected);
            }
            ClientHttpResponse response = null;
            boolean handedOver = false;
            try {
                response = execution.execute(request, body);
                recordStatus(attempt, response.getStatusCode());
                ClientHttpResponse holding = new SlotHoldingResponse(response, slot);
                handedOver = true;
                return holding;
            } catch (IOException | RuntimeException failure) {
                HttpFailures.category(failure).ifPresentOrElse(attempt::failed, attempt::ignored);
                throw failure;
            } finally {
                attempt.ignored();
                if (!handedOver) {
                    if (response != null) {
                        response.close();
                    }
                    slot.close();
                }
            }
        };
    }

    private static void recordStatus(AttemptPermit attempt, HttpStatusCode status) {
        if (HttpFailures.countsAsFailure(status.value())) {
            attempt.failed(OVERLOADED);
        } else {
            attempt.succeeded();
        }
    }

    private static String laneOf(Object attribute) {
        return attribute instanceof String lane ? lane : STABLE_LANE;
    }

    /** 响应式：LoadBalancer 重建地址之后（官方扩展点 {@link LoadBalancerClientRequestTransformer}）核对仍是 https。 */
    private static LoadBalancerClientRequestTransformer requireTls(String service) {
        return (request, instance) -> {
            requireHttps(service, request.url());
            return request;
        };
    }

    /** 阻塞式：同上，用 {@link LoadBalancerRequestTransformer}（{@code getURI()} 已是重建后的地址）。 */
    private static LoadBalancerRequestTransformer requireTlsBlocking(String service) {
        return (request, instance) -> {
            requireHttps(service, request.getURI());
            return request;
        };
    }

    private static void requireHttps(String service, URI uri) {
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            HttpIdentityDecisions.record("client", new HttpAccessDecision(service, HttpAccessReason.INSECURE_INSTANCE,
                    Optional.empty()), "rejected");
            throw new InsecureInstanceException(service);
        }
    }

    private static ExchangeFilterFunction identityMismatchFilter(String service) {
        return (request, next) -> next.exchange(request).doOnError(error -> recordIfIdentityMismatch(service, error));
    }

    private static ClientHttpRequestInterceptor identityMismatchInterceptor(String service) {
        return (request, body, execution) -> {
            try {
                return execution.execute(request, body);
            } catch (IOException e) {
                recordIfIdentityMismatch(service, e);
                throw e;
            }
        };
    }

    private static void recordIfIdentityMismatch(String service, Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof CertificateException) {
                HttpIdentityDecisions.record("client", new HttpAccessDecision(service, HttpAccessReason.SERVER_MISMATCH,
                        Optional.empty()), "rejected");
                return;
            }
        }
    }

    /**
     * 阻塞式调用的应答：关掉时连同并发名额一起归还（关两次也只还一次）。
     */
    private static final class SlotHoldingResponse implements ClientHttpResponse {

        private final ClientHttpResponse delegate;

        private final ConcurrencyPermit slot;

        SlotHoldingResponse(ClientHttpResponse delegate, ConcurrencyPermit slot) {
            this.delegate = delegate;
            this.slot = slot;
        }

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() throws IOException {
            return delegate.getBody();
        }

        @Override
        public void close() {
            try {
                delegate.close();
            } finally {
                slot.close();
            }
        }
    }

    /**
     * 只在类路径上有 reactor-netty 时才加载（引用了它的类型）。每个目标服务一个连接池，里面按实例地址各一个池：每个实例最多
     * {@code max-connections} 条连接，排队超过 {@code acquire-timeout} 就拒绝；TLS 用 {@link FleetTlsContexts#nettyClient}。
     */
    private static final class NettyConnectors {

        static ClientHttpConnector create(String service, WorkloadIdentitySource identity, String trustDomain,
                                          FleetInternalHttpProperties properties, List<Runnable> disposers) {
            reactor.netty.resources.ConnectionProvider provider =
                    reactor.netty.resources.ConnectionProvider.builder("fleet-internal-" + service)
                            .maxConnections(properties.maxConnections())
                            .pendingAcquireTimeout(properties.acquireTimeout())
                            .build();
            disposers.add(provider::dispose);
            reactor.netty.http.client.HttpClient http = reactor.netty.http.client.HttpClient.create(provider)
                    .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, millis(properties.connectTimeout()));
            if (identity != null) {
                io.netty.handler.ssl.SslContext ssl = FleetTlsContexts.nettyClient(identity,
                        FleetTlsContexts.exactly(SpiffeId.forService(trustDomain, service)));
                http = http.secure(spec -> spec.sslContext(ssl));
            }
            return new org.springframework.http.client.reactive.ReactorClientHttpConnector(http);
        }

        /** Netty 的连接超时是 int 毫秒，0 表示不限：不足 1 毫秒按 1 毫秒。 */
        private static int millis(Duration timeout) {
            return (int) Math.clamp(timeout.toMillis(), 1, Integer.MAX_VALUE);
        }
    }

    private static URI withHost(URI uri, String host) {
        return UriComponentsBuilder.fromUri(uri).host(host).build(true).toUri();
    }
}
