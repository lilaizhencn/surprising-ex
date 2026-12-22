package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_role_permissions} 表；角色和权限详情由服务层聚合。 */
@Repository
public class GatewayRolePermissionRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;
    private AuthStateSync authState;

    public GatewayRolePermissionRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public List<Long> findPermissionIds(long roleId) {
        return jdbc.sql(
                        "SELECT permission_id FROM gateway_role_permissions WHERE role_id = ? ORDER"
                                + " BY permission_id")
                .params(roleId)
                .query(Long.class)
                .list();
    }

    public List<Long> findPermissionIdsByRoleIds(Collection<Long> roleIds) {
        if (Guards.isEmpty(roleIds)) return List.of();
        return jdbc.sql(
                        "SELECT DISTINCT permission_id FROM gateway_role_permissions WHERE role_id"
                                + " IN (:ids) ORDER BY permission_id")
                .param("ids", roleIds)
                .query(Long.class)
                .list();
    }

    public Map<Long, Integer> countByRoleIds(Collection<Long> roleIds) {
        if (Guards.isEmpty(roleIds)) return Map.of();
        Map<Long, Integer> counts = new LinkedHashMap<>();
        jdbc.sql(
                        "SELECT role_id, COUNT(*) AS permission_count FROM gateway_role_permissions"
                                + " WHERE role_id IN (:ids) GROUP BY role_id")
                .param("ids", roleIds)
                .query(JdbcRows.mapperFor(RolePermissionCount.class))
                .list()
                .forEach(row -> counts.put(row.roleId(), row.permissionCount()));
        return Map.copyOf(counts);
    }

    public void replace(long roleId, Collection<Long> permissionIds, Instant now) {
        jdbc.sql("DELETE FROM gateway_role_permissions WHERE role_id = ?").params(roleId).update();
        if (!permissionIds.isEmpty()) {
            batches.batchUpdate(
                    "INSERT INTO gateway_role_permissions (role_id, permission_id, created_at)"
                            + " VALUES (?, ?, ?) ON CONFLICT (role_id, permission_id) DO NOTHING",
                    permissionIds.stream()
                            .map(pid -> new Object[] {roleId, pid, JdbcRows.timestamp(now)})
                            .toList());
        }
        if (authState != null) authState.roleChanged(roleId);
    }

    private record RolePermissionCount(long roleId, int permissionCount) {}
}
