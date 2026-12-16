package com.kellen.resilience;

import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 告警和看板选的熔断指标，名字和标签与 {@link FleetResilience} 实际登记的一致：用真实的 Prometheus 注册表抓一次，
 * 逐个核对 {@code alerts.yaml} 两条熔断告警与 {@code fleet.json} 第 10–13 号面板里的选择器和 {@code by(...)} 标签。
 * 名字或标签对不上时，告警不响、面板没数据，又不会报错，所以在这里拦住。网关那条 Redis 告警的指标由网关登记，在网关仓库核对。
 */
class ResilienceMetricContractTest {

    private static final Path ALERTS = Path.of("ops/github-dev/observability/alerts.yaml");

    private static final Path DASHBOARD = Path.of("ops/github-dev/observability/grafana/dashboards/fleet.json");

    private static final List<String> ALERT_NAMES = List.of("FleetCircuitBreakerOpened", "FleetProviderConcurrencyLimited");

    private static final List<Integer> PANELS = List.of(10, 11, 12, 13);

    private static final Pattern SELECTOR = Pattern.compile("\\b((?:fleet_resilience|resilience4j_circuitbreaker)_[a-z_]+)(\\{([^}]*)})?");

    private static final Pattern GROUPING = Pattern.compile("\\bby\\s*\\(([^)]*)\\)");

    private static final String TARGET = "com.kellen.rpc.rag.RagRetrievalRpcService";

    @Test
    void alertsAndPanelsSelectWhatFleetResilienceRegisters() throws IOException {
        List<String> expressions = new ArrayList<>(alertExpressions());
        expressions.addAll(panelExpressions());
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            // 各服务的注册表都带 application 公共标签（utils 的观测配置）
            registry.config().commonTags("application", "ai");
            FleetResilience resilience = new FleetResilience(enforcing(), registry);
            for (int i = 0; i < 5; i++) {
                resilience.enterAttempt(TARGET, "stable").failed("timeout");
            }
            assertThatThrownBy(() -> resilience.enterAttempt(TARGET, "stable")).isInstanceOf(CallRejectedException.class);
            List<String> samples = registry.scrape().lines().filter(line -> !line.startsWith("#")).toList();

            for (String expression : expressions) {
                Set<String> grouping = grouping(expression);
                Matcher selector = SELECTOR.matcher(expression);
                assertThat(selector.find()).as("没有熔断指标：%s", expression).isTrue();
                do {
                    String name = selector.group(1);
                    List<String> wanted = new ArrayList<>(matchers(selector.group(3)));
                    grouping.forEach(label -> wanted.add(label + "=\""));
                    assertThat(samples).as("%s 带 %s", name, wanted)
                            .anySatisfy(line -> assertThat(line).startsWith(name + "{").contains(wanted));
                } while (selector.find());
            }
        } finally {
            registry.close();
        }
    }

    private static ResilienceSettings enforcing() {
        Limits limits = new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50);
        return new ResilienceSettings(ResilienceMode.ENFORCE, limits, 32, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static List<String> alertExpressions() throws IOException {
        Map<String, Object> alerts = new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(ALERTS));
        Map<String, String> expressions = new HashMap<>();
        for (Map<String, Object> group : (List<Map<String, Object>>) alerts.get("groups")) {
            for (Map<String, Object> rule : (List<Map<String, Object>>) group.get("rules")) {
                expressions.put((String) rule.get("alert"), (String) rule.get("expr"));
            }
        }
        assertThat(expressions).containsKeys(ALERT_NAMES.toArray(String[]::new));
        return ALERT_NAMES.stream().map(expressions::get).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<String> panelExpressions() {
        Map<String, Object> dashboard = JsonMapper.builder().build().readValue(DASHBOARD.toFile(), Map.class);
        List<String> expressions = new ArrayList<>();
        for (Map<String, Object> panel : (List<Map<String, Object>>) dashboard.get("panels")) {
            if (PANELS.contains(panel.get("id"))) {
                for (Map<String, Object> target : (List<Map<String, Object>>) panel.get("targets")) {
                    expressions.add((String) target.get("expr"));
                }
            }
        }
        assertThat(expressions).as("第 10–13 号面板").hasSizeGreaterThanOrEqualTo(PANELS.size());
        return expressions;
    }

    /** 选择器里的标签条件，只认 {@code 标签="值"}：抓到的样本里原样出现。 */
    private static List<String> matchers(String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        List<String> matchers = new ArrayList<>();
        for (String matcher : body.split(",")) {
            assertThat(matcher.strip()).as("只核对等号条件").matches("[a-z_]+=\"[^\"]*\"");
            matchers.add(matcher.strip());
        }
        return matchers;
    }

    /** 表达式里所有 {@code by(...)} 的标签：每个都得是样本上真有的标签。 */
    private static Set<String> grouping(String expression) {
        Set<String> labels = new LinkedHashSet<>();
        Matcher by = GROUPING.matcher(expression);
        while (by.find()) {
            for (String label : by.group(1).split(",")) {
                labels.add(label.strip());
            }
        }
        return labels;
    }
}
