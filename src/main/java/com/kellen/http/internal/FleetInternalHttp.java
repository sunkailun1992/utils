package com.kellen.http.internal;

import com.kellen.http.internal.CanaryTargetResolver.CanaryRoutingException;
import com.kellen.observability.fleet.TrafficRouteObservation;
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
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.http.client.support.HttpRequestWrapper;
import org.springframework.util.ClassUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 服务之间的内部 HTTP 客户端（设计第二期；第二期计划取舍 6）：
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
 *   <li>{@link #webClient} 在服务带 reactor-netty（WebFlux）时用 Netty 连接器（取消流式响应会真正关掉上游连接，上游随之停下），
 *   没有时用 JDK 连接器；{@link #restClient} 用 JDK 客户端。调用方再按需叠加 {@code FleetOAuth2Clients#webClientFilter} 或
 *   {@code #interceptor}。关闭时不等在途请求（流式响应可能永不结束）。</li>
 * </ul>
 *
 * <p>响应式调用在订阅时可能已换线程：调用方在建请求时用 {@link #CANARY_ATTRIBUTE} 带上 {@link CanaryContext#get()} 的快照；没带时取
 * 订阅线程上的灰度授权。</p>
 */
public class FleetInternalHttp implements AutoCloseable {

    /** 请求属性：调用方带来的灰度授权快照（{@link CanaryContext.Snapshot}）。 */
    public static final String CANARY_ATTRIBUTE = FleetInternalHttp.class.getName() + ".canary";

    private static final String HOP = "http_consumer";

    private final CanaryTargetResolver canary;

    private final ReactiveLoadBalancer.Factory<ServiceInstance> loadBalancers;

    private final LoadBalancerClient loadBalancer;

    private final WorkloadIdentitySource identity;

    private final String trustDomain;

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
     */
    public FleetInternalHttp(CanaryTargetResolver canary, ReactiveLoadBalancer.Factory<ServiceInstance> loadBalancers,
                             LoadBalancerClient loadBalancer, WorkloadIdentitySource identity, String trustDomain) {
        this.canary = Objects.requireNonNull(canary, "canary");
        this.loadBalancers = Objects.requireNonNull(loadBalancers, "loadBalancers");
        this.loadBalancer = Objects.requireNonNull(loadBalancer, "loadBalancer");
        this.identity = identity;
        this.trustDomain = trustDomain;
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
                .filter(canaryFilter(service))
                .filter(new ReactorLoadBalancerExchangeFilterFunction(loadBalancers,
                        identity == null ? List.of() : List.of(requireTls(service))))
                .filter(identityMismatchFilter(service));
    }

    /**
     * @param service 目标服务名（{@code spring.application.name}）
     * @return 调用这个服务的 RestClient 构造器
     */
    public RestClient.Builder restClient(String service) {
        return restClient(service, null);
    }

    /**
     * 同 {@link #restClient(String)}，另给每次调用一个总时限：从发出请求到读完应答（关掉应答正文）超过它，就断开并抛
     * {@code ResourceAccessException}（原因是 {@link java.net.http.HttpTimeoutException}）。连接超时 5 秒照旧。
     *
     * @param service 目标服务名（{@code spring.application.name}）
     * @param timeout 每次调用的总时限；为空时不限，与 {@link #restClient(String)} 相同
     * @return 调用这个服务的 RestClient 构造器
     */
    public RestClient.Builder restClient(String service, Duration timeout) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(client(service));
        if (timeout != null) {
            requestFactory.setReadTimeout(timeout);
        }
        return RestClient.builder()
                .baseUrl(baseUrl(service))
                .requestFactory(requestFactory)
                .requestInterceptor(canaryInterceptor(service))
                .requestInterceptor(new LoadBalancerInterceptor(loadBalancer, new LoadBalancerRequestFactory(loadBalancer,
                        identity == null ? List.of() : List.of(requireTlsBlocking(service)))))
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
                ? NettyConnectors.create(name, identity, trustDomain, disposers)
                : new JdkClientHttpConnector(client(name)));
    }

    private HttpClient client(String service) {
        return clients.computeIfAbsent(service, name -> {
            HttpClient.Builder builder = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5));
            if (identity != null) {
                builder.sslContext(FleetTlsContexts.jdkClient(identity,
                        FleetTlsContexts.exactly(SpiffeId.forService(trustDomain, name))));
            }
            return builder.build();
        });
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
                    }).build();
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
     * 只在类路径上有 reactor-netty 时才加载（引用了它的类型）。每个目标服务一个连接池，TLS 用 {@link FleetTlsContexts#nettyClient}。
     */
    private static final class NettyConnectors {

        static ClientHttpConnector create(String service, WorkloadIdentitySource identity, String trustDomain,
                                          List<Runnable> disposers) {
            reactor.netty.resources.ConnectionProvider provider =
                    reactor.netty.resources.ConnectionProvider.create("fleet-internal-" + service);
            disposers.add(provider::dispose);
            reactor.netty.http.client.HttpClient http = reactor.netty.http.client.HttpClient.create(provider)
                    .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000);
            if (identity != null) {
                io.netty.handler.ssl.SslContext ssl = FleetTlsContexts.nettyClient(identity,
                        FleetTlsContexts.exactly(SpiffeId.forService(trustDomain, service)));
                http = http.secure(spec -> spec.sslContext(ssl));
            }
            return new org.springframework.http.client.reactive.ReactorClientHttpConnector(http);
        }
    }

    private static URI withHost(URI uri, String host) {
        return UriComponentsBuilder.fromUri(uri).host(host).build(true).toUri();
    }
}
