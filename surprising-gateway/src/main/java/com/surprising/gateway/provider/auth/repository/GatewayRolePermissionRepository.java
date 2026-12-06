package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_role_permissions} 表；角色和权限详情由服务层聚合。 */
@Repository
public class GatewayRolePermissionRepository {
    private final JpaSqlOperations jdbcTemplate;
    private AuthStateSync authState;

    public GatewayRolePermissionRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public List<Long> findPermissionIds(long roleId) {
        return jdbcTemplate.query(
                "SELECT permission_id FROM gateway_role_permissions WHERE role_id = ? ORDER BY"
                        + " permission_id",
                Long.class,
                roleId);
    }

    public List<Long> findPermissionIdsByRoleIds(Collection<Long> roleIds) {
        if (Guards.isEmpty(roleIds)) return List.of();
        return jdbcTemplate.query(
                "SELECT DISTINCT permission_id FROM gateway_role_permissions WHERE role_id IN"
                        + " (:ids) ORDER BY permission_id",
                Map.of("ids", roleIds),
                Long.class);
    }

    public Map<Long, Integer> countByRoleIds(Collection<Long> roleIds) {
        if (Guards.isEmpty(roleIds)) return Map.of();
        Map<Long, Integer> counts = new LinkedHashMap<>();
        jdbcTemplate
                .query(
                        "SELECT role_id, COUNT(*) AS permission_count FROM gateway_role_permissions"
                                + " WHERE role_id IN (:ids) GROUP BY role_id",
                        Map.of("ids", roleIds),
                        RolePermissionCount.class)
                .forEach(row -> counts.put(row.roleId(), row.permissionCount()));
        return Map.copyOf(counts);
    }

    public void replace(long roleId, Collection<Long> permissionIds, Instant now) {
        jdbcTemplate.update("DELETE FROM gateway_role_permissions WHERE role_id = ?", roleId);
        if (!permissionIds.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "INSERT INTO gateway_role_permissions (role_id, permission_id, created_at)"
                            + " VALUES (?, ?, ?) ON CONFLICT (role_id, permission_id) DO NOTHING",
                    permissionIds.stream().map(pid -> new Object[] {roleId, pid, now}).toList());
        }
        if (authState != null) authState.roleChanged(roleId);
    }

    private record RolePermissionCount(long roleId, int permissionCount) {}
}
