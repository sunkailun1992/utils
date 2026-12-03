package com.kellen.security.http;

import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 策略表 HTTP 部分的一条具名路由：某个服务上命中这些路径的请求，只允许这些调用方。
 *
 * @param name    路由名（判定指标的 {@code route} 标签）
 * @param service 提供方服务名（{@code spring.application.name}）
 * @param paths   路径模式（Spring {@code PathPatternParser} 语法，例如 {@code /api/agents/**}）
 * @param callers 允许的调用方服务名
 */
public record HttpRoute(String name, String service, List<String> paths, Set<String> callers) {

    private static final ConcurrentMap<String, PathPattern> PATTERNS = new ConcurrentHashMap<>();

    /**
     * 复制两个集合，缺省为空。
     */
    public HttpRoute {
        paths = paths == null ? List.of() : Collections.unmodifiableList(new java.util.ArrayList<>(paths));
        callers = callers == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(callers));
    }

    /**
     * @param path 请求路径（不含上下文路径）
     * @return 是否命中任一路径模式
     */
    public boolean matches(String path) {
        PathContainer container = PathContainer.parsePath(path);
        return paths.stream().anyMatch(pattern -> pattern(pattern).matches(container));
    }

    /**
     * 解析一个路径模式（缓存解析结果）。
     *
     * @param pattern 路径模式
     * @return 解析结果
     * @throws org.springframework.web.util.pattern.PatternParseException 写法不合法
     */
    static PathPattern pattern(String pattern) {
        return PATTERNS.computeIfAbsent(pattern, PathPatternParser.defaultInstance::parse);
    }
}
