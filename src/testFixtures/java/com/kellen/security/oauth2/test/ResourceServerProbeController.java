package com.kellen.security.oauth2.test;

import com.kellen.security.SecurityUser;
import com.kellen.security.UserContextHolder;
import com.kellen.utils.context.TenantContextHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 资源服务器测试的探针接口：把处理器里读到的认证、用户与租户上下文原样返回。
 *
 * <p>单元测试（FleetResourceServerTest 等）与容器集成测试（KeycloakEndToEndTestSupport）共用，放在测试夹具里。</p>
 */
@RestController
public class ResourceServerProbeController {

    @GetMapping("/api/probe")
    public Map<String, Object> probe() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        SecurityUser user = UserContextHolder.get();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("type", authentication.getClass().getSimpleName());
        view.put("name", authentication.getName());
        if (user != null) {
            view.put("userId", user.getUserId());
            view.put("deptId", user.getDeptId());
        }
        if (TenantContextHolder.getTenantId() != null) {
            view.put("tenantId", TenantContextHolder.getTenantId());
        }
        view.put("authorities", authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).sorted().toList());
        return view;
    }

    @PreAuthorize("hasAuthority('a:b')")
    @GetMapping("/api/needs-ab")
    public String needsAb() {
        return "ok";
    }

    @GetMapping("/actuator/health")
    public String health() {
        return "UP";
    }

    @GetMapping("/v3/api-docs")
    public String apiDocs() {
        return "{}";
    }
}
