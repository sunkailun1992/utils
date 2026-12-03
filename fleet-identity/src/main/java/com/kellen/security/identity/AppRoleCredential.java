package com.kellen.security.identity;

/**
 * OpenBao 的 AppRole 凭据，用于首次登记与证书过期后取证（设计第一期第 2 节）。{@link #toString()} 不输出 {@code secretId}。
 *
 * @param roleId   角色 ID
 * @param secretId 机密 ID
 */
public record AppRoleCredential(String roleId, String secretId) {

    @Override
    public String toString() {
        return "AppRoleCredential[roleId=" + roleId + "]";
    }
}
