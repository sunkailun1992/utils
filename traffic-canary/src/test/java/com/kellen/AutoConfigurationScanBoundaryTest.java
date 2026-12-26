package com.kellen;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * traffic-canary 登记的自动配置不能成为消费服务组件扫描的目标（同 utils、fleet-resilience 的同名测试；网关与各服务的主类都在
 * {@code com.kellen} 包，嵌套的 {@code @Configuration} 会被扫描提前加载）。
 */
class AutoConfigurationScanBoundaryTest {

    @Test
    void registeredAutoConfigurationsAndTheirNestedClassesAreNotComponentScanCandidates() {
        ClassLoader loader = getClass().getClassLoader();
        List<String> autoConfigurations = ImportCandidates.load(AutoConfiguration.class, loader).getCandidates().stream()
                .filter(name -> name.startsWith("com.kellen.")).toList();
        assertThat(autoConfigurations).isNotEmpty();
        AutoConfigurationExcludeFilter excludeFilter = new AutoConfigurationExcludeFilter();
        excludeFilter.setBeanClassLoader(loader);
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(true);
        scanner.addExcludeFilter(excludeFilter);
        Set<String> packages = autoConfigurations.stream()
                .map(name -> name.substring(0, name.lastIndexOf('.'))).collect(Collectors.toSet());
        List<String> scannedAutoConfigurationClasses = packages.stream()
                .flatMap(base -> scanner.findCandidateComponents(base).stream())
                .map(BeanDefinition::getBeanClassName)
                .filter(name -> autoConfigurations.stream().anyMatch(autoConfiguration ->
                        name.equals(autoConfiguration) || name.startsWith(autoConfiguration + "$")))
                .distinct().sorted().toList();
        assertThat(scannedAutoConfigurationClasses).isEmpty();
    }
}
