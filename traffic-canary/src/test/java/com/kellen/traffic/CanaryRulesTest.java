package com.kellen.traffic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 灰度规则从环境读成一份快照：该归一的归一，不合法的只报键名，认不得的键点得出名字。
 */
class CanaryRulesTest {

    static final String KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    @Test
    void readsTheWholeGroup() {
        CanaryRules rules = CanaryRules.read(environment()
                .withProperty("traffic.governance.canary.services", "message,user")
                .withProperty("traffic.governance.canary.users", "alice,bob")
                .withProperty("traffic.governance.canary.percent", "20"));

        assertThat(rules).isEqualTo(new CanaryRules(true, false, "gateway", "gray", KEY,
                Set.of("message", "user"), Set.of("alice", "bob"), 20));
    }

    @Test
    void nothingConfiguredMeansOff() {
        CanaryRules rules = CanaryRules.read(new MockEnvironment().withProperty("spring.application.name", "message"));

        assertThat(rules).isEqualTo(CanaryRules.off("message"));
        assertThat(rules.enabled()).isFalse();
        assertThat(rules.instance()).isFalse();
        assertThat(rules.services()).isEmpty();
    }

    /** 模板里写的是空列表，运维清空名单时也可能把整行删掉；两种写法都是“没有人”。 */
    @Test
    void emptyListsAndMissingKeysBothMeanNobody() throws IOException {
        CanaryRules emptied = CanaryRules.read(yaml("""
                spring.application.name: gateway
                traffic:
                  governance:
                    canary:
                      enabled: true
                      tag: gray
                      signing-key: %s
                      services: []
                      users: []
                      percent: 0
                """.formatted(KEY)));
        CanaryRules missing = CanaryRules.read(environment());

        assertThat(emptied.services()).isEmpty();
        assertThat(emptied.users()).isEmpty();
        assertThat(emptied.percent()).isZero();
        assertThat(emptied).isEqualTo(missing);
    }

    /** Keycloak 的登录名不分大小写；从表格里粘过来常带空格。空行不算人。 */
    @Test
    void loginNamesAreNormalized() {
        CanaryRules rules = CanaryRules.read(environment()
                .withProperty("traffic.governance.canary.users[0]", "  Alice ")
                .withProperty("traffic.governance.canary.users[1]", "")
                .withProperty("traffic.governance.canary.users[2]", "BOB"));

        assertThat(rules.users()).containsExactlyInAnyOrder("alice", "bob");
    }

    /** 本实例是不是灰度实例只看它登记到注册中心的泳道，不另设开关。 */
    @Test
    void theInstanceIsCanaryWhenItsRegistrationSaysSo() {
        assertThat(CanaryRules.read(environment()
                .withProperty("spring.cloud.nacos.discovery.metadata.[traffic.lane]", "canary")).instance()).isTrue();
        assertThat(CanaryRules.read(environment()
                .withProperty("spring.cloud.nacos.discovery.metadata.traffic.lane", "stable")).instance()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tag=", "tag=stable", "tag=Gray", "tag=a.b", "signing-key=", "signing-key=not-a-key",
            "percent=-1", "percent=101", "percent=ten", "services=Message", "services=message;user", "enabled=maybe"})
    void anInvalidValueIsReportedByKeyOnly(String pair) {
        String key = "traffic.governance.canary." + pair.substring(0, pair.indexOf('='));
        String value = pair.substring(pair.indexOf('=') + 1);

        assertThatThrownBy(() -> CanaryRules.read(environment().withProperty(key, value)))
                .isInstanceOfSatisfying(InvalidCanaryRulesException.class, failure -> {
                    assertThat(failure.key()).startsWith(key);
                    if (!value.isEmpty()) {
                        assertThat(failure.getMessage().replace(key, "")).doesNotContain(value);
                    }
                    assertThat(failure).hasNoCause();
                });
    }

    /** 总开关关着时，没有密钥也能启动；写了就必须写对。 */
    @Test
    void theKeyIsOptionalOnlyWhileSwitchedOff() {
        MockEnvironment off = new MockEnvironment().withProperty("spring.application.name", "message")
                .withProperty("traffic.governance.canary.enabled", "false")
                .withProperty("traffic.governance.canary.tag", "gray");

        assertThat(CanaryRules.read(off).enabled()).isFalse();
        assertThatThrownBy(() -> CanaryRules.read(off.withProperty("traffic.governance.canary.signing-key", "broken")))
                .isInstanceOfSatisfying(InvalidCanaryRulesException.class,
                        failure -> assertThat(failure.key()).isEqualTo("traffic.governance.canary.signing-key"));
    }

    /** 灰度实例核对别人的凭据、给自己的后台任务打标记都要密钥，开关关着也不能缺。 */
    @Test
    void aCanaryInstanceAlwaysNeedsTheKeyAndTheTag() {
        MockEnvironment instance = new MockEnvironment().withProperty("spring.application.name", "message")
                .withProperty("spring.cloud.nacos.discovery.metadata.[traffic.lane]", "canary")
                .withProperty("traffic.governance.canary.enabled", "false")
                .withProperty("traffic.governance.canary.tag", "gray");

        assertThatThrownBy(() -> CanaryRules.read(instance)).isInstanceOfSatisfying(InvalidCanaryRulesException.class,
                failure -> assertThat(failure.key()).isEqualTo("traffic.governance.canary.signing-key"));
        assertThat(CanaryRules.read(instance.withProperty("traffic.governance.canary.signing-key", KEY)).instance()).isTrue();
    }

    @Test
    void misspelledAndRetiredKeysAreNamed() {
        assertThat(CanaryRules.unknownKeys(environment())).isEmpty();
        assertThat(CanaryRules.unknownKeys(environment()
                .withProperty("traffic.governance.canary.user", "alice")
                .withProperty("traffic.governance.canary.require-grant", "true")))
                .containsExactly("traffic.governance.canary.require-grant", "traffic.governance.canary.user");
    }

    /** 日志、调试器和异常里都可能带出对象的文字形式：不能有密钥，也不写登录名。 */
    @Test
    void theTextFormHidesTheKeyAndTheLoginNames() {
        CanaryRules rules = CanaryRules.read(environment()
                .withProperty("traffic.governance.canary.services", "message")
                .withProperty("traffic.governance.canary.users", "alice,bob")
                .withProperty("traffic.governance.canary.percent", "5"));

        assertThat(rules.toString()).doesNotContain(KEY).doesNotContain("alice").doesNotContain("bob")
                .contains("gray", "message", "名单 2 人", "5%");
    }

    @Test
    void theListsAreCopied() {
        assertThatThrownBy(() -> CanaryRules.read(environment()).services().add("user"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    static MockEnvironment environment() {
        return new MockEnvironment()
                .withProperty("spring.application.name", "gateway")
                .withProperty("traffic.governance.canary.enabled", "true")
                .withProperty("traffic.governance.canary.tag", "gray")
                .withProperty("traffic.governance.canary.signing-key", KEY);
    }

    private static StandardEnvironment yaml(String text) throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("canary.yaml", new ByteArrayResource(text.getBytes(StandardCharsets.UTF_8)));
        StandardEnvironment environment = new StandardEnvironment();
        sources.forEach(environment.getPropertySources()::addLast);
        return environment;
    }
}
