package com.surprising.gateway.provider.auth.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.surprising.jpa.JpaSqlOperations;
import org.springframework.stereotype.Repository;

/**
 * 只负责 {@code gateway_role_permissions} 表；角色和权限详情由服务层聚合。
 */
@Repository
public class GatewayRolePermissionRepository {

    private final JpaSqlOperations jdbcTemplate;

    public GatewayRolePermissionRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private com.surprising.gateway.provider.auth.state.AuthStateSync authState;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuthState(com.surprising.gateway.provider.auth.state.AuthStateSync authState) {
        this.authState = authState;
    }

    public List<Long> findPermissionIds(long roleId) {
        return jdbcTemplate.query("""
                SELECT permission_id
                  FROM gateway_role_permissions
                 WHERE role_id = ?
                 ORDER BY permission_id
                """, (rs, rowNum) -> rs.getLong("permission_id"), roleId);
    }

    public List<Long> findPermissionIdsByRoleIds(Collection<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(roleIds.size(), "?"));
        return jdbcTemplate.query("""
                SELECT DISTINCT permission_id
                  FROM gateway_role_permissions
                 WHERE role_id IN (%s)
                 ORDER BY permission_id
                """.formatted(placeholders), (rs, rowNum) -> rs.getLong("permission_id"), roleIds.toArray());
    }

    public Map<Long, Integer> countByRoleIds(Collection<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(roleIds.size(), "?"));
        Map<Long, Integer> counts = new LinkedHashMap<>();
        List<RolePermissionCount> rows = jdbcTemplate.query("""
                SELECT role_id, COUNT(*) AS permission_count
                  FROM gateway_role_permissions
                 WHERE role_id IN (%s)
                 GROUP BY role_id
                """.formatted(placeholders), (rs, rowNum) -> new RolePermissionCount(
                        rs.getLong("role_id"),
                        rs.getInt("permission_count")), roleIds.toArray());
        rows.forEach(row -> counts.put(row.roleId(), row.permissionCount()));
        return Map.copyOf(counts);
    }

    public void replace(long roleId, Collection<Long> permissionIds, Instant now) {
        jdbcTemplate.update("DELETE FROM gateway_role_permissions WHERE role_id = ?", roleId);
        if (!permissionIds.isEmpty()) {
            Timestamp createdAt = Timestamp.from(now);
            List<Object[]> batch = new java.util.ArrayList<>(permissionIds.size());
            for (Long permissionId : permissionIds) {
                batch.add(new Object[]{roleId, permissionId, createdAt});
            }
            jdbcTemplate.batchUpdate("""
                    INSERT INTO gateway_role_permissions (role_id, permission_id, created_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT (role_id, permission_id) DO NOTHING
                    """, batch);
        }
        if (authState != null) authState.roleChanged(roleId);
    }

    private record RolePermissionCount(long roleId, int permissionCount) {
    }
}
