package com.kellen.security.identity.openbao;

import java.util.Collections;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Transit 里一把钥的各个版本（只有公钥与创建时间，私钥不出库）。
 *
 * @param name          钥名
 * @param latestVersion 最新版本
 * @param versions      各版本，按版本号排序，只读
 */
public record TransitKey(String name, int latestVersion, SortedMap<Integer, TransitKeyVersion> versions) {

    /**
     * 校验参数并复制成只读的有序表。
     */
    public TransitKey {
        Objects.requireNonNull(name, "name");
        versions = Collections.unmodifiableSortedMap(new TreeMap<>(Objects.requireNonNull(versions, "versions")));
    }
}
