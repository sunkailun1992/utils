package com.kellen.security.oauth2;

import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.utils.context.TenantContextHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 业务上下文过滤器（计划任务 8）：认证结果可用时，请求期间把用户、租户与本请求的事务令牌会话绑在线程上，请求结束（含出错）都解除。
 */
class FleetSecurityContextFilterTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        UserContextHolder.clear();
        TenantContextHolder.clear();
    }

    /**
     * 请求期间 {@link TxnTokenBinding#current()} 就是认证结果带的会话；结束后为空。
     */
    @Test
    void sessionIsBoundForTheRequestAndGoneAfterwards() throws Exception {
        TxnTokenSession session = session();
        authenticate(SecurityContextResult.ok(user()), session);
        List<Optional<TxnTokenSession>> seen = new ArrayList<>();

        filter((request, response) -> seen.add(TxnTokenBinding.current()));

        assertThat(seen).singleElement().satisfies(bound -> assertThat(bound).containsSame(session));
        assertThat(TxnTokenBinding.current()).isEmpty();
    }

    /**
     * 现有行为的守护：请求期间用户与租户取自认证结果，请求结束后 {@link UserContextHolder}、{@link TenantContextHolder} 都为空。
     */
    @Test
    void userAndTenantHoldersAreClearedAsBefore() throws Exception {
        authenticate(SecurityContextResult.ok(user()), session());
        List<String> seen = new ArrayList<>();

        filter((request, response) -> seen.add(UserContextHolder.get().getUserId() + "@" + TenantContextHolder.getTenantId()));

        assertThat(seen).containsExactly("u1@t1");
        assertThat(UserContextHolder.get()).isNull();
        assertThat(TenantContextHolder.getTenantId()).isNull();
    }

    /**
     * 业务上下文不可用（账号停用、事务令牌被拒等）时什么都不绑：授权阶段会回 403。
     */
    @Test
    void inactiveResultsBindNothing() throws Exception {
        authenticate(SecurityContextResult.of(SecurityContextResult.Status.DISABLED), session());
        List<Object> seen = new ArrayList<>();

        filter((request, response) -> {
            seen.add(TxnTokenBinding.current());
            seen.add(Optional.ofNullable(UserContextHolder.get()));
        });

        assertThat(seen).containsExactly(Optional.empty(), Optional.empty());
    }

    /**
     * 处理请求时抛出也解除绑定，线程复用不会串到下一个请求。
     */
    @Test
    void bindingsAreGoneEvenWhenTheRequestFails() {
        authenticate(SecurityContextResult.ok(user()), session());

        assertThatThrownBy(() -> filter((request, response) -> {
            throw new ServletException("处理失败");
        })).isInstanceOf(ServletException.class);

        assertThat(TxnTokenBinding.current()).isEmpty();
        assertThat(UserContextHolder.get()).isNull();
        assertThat(TenantContextHolder.getTenantId()).isNull();
    }

    private static void filter(FilterChain chain) throws ServletException, IOException {
        new FleetSecurityContextFilter().doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), chain);
    }

    private static void authenticate(SecurityContextResult result, TxnTokenSession session) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").subject("kc-1").claim("user_id", "u1").build();
        SecurityContextHolder.getContext().setAuthentication(new FleetAuthenticationToken(jwt, result,
                List.of(new SimpleGrantedAuthority("a:b")), "u1", session));
    }

    private static TxnTokenSession session() {
        return TxnTokenSession.acquiring(new TxnTokenRequest("access", "t1", null, "https", null), request -> "txn-token");
    }

    private static SecurityUser user() {
        return SecurityUser.builder().userId("u1").username("name-u1").tenantId("t1").authorities(List.of("a:b")).enabled(true)
                .tenantIds(List.of("t1")).idpSubject("kc-1").build();
    }
}
