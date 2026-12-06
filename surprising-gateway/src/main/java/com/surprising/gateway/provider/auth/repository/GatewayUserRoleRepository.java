package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_user_roles} 表；角色编码由服务层通过角色仓储解析。 */
@Repository
public class GatewayUserRoleRepository {
    private final JpaSqlOperations jdbcTemplate;
    private AuthStateSync authState;

    public GatewayUserRoleRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public List<Long> findRoleIds(long userId) {
        return jdbcTemplate.query(
                "SELECT role_id FROM gateway_user_roles WHERE user_id = ? ORDER BY role_id",
                Long.class,
                userId);
    }

    public Map<Long, List<Long>> findRoleIdsByUserIds(Collection<Long> userIds) {
        if (Guards.isEmpty(userIds)) return Map.of();
        Map<Long, List<Long>> roleIdsByUser = new LinkedHashMap<>();
        jdbcTemplate
                .query(
                        "SELECT user_id, role_id FROM gateway_user_roles WHERE user_id IN (:ids)"
                                + " ORDER BY user_id, role_id",
                        Map.of("ids", userIds),
                        UserRoleLink.class)
                .forEach(link ->
                        roleIdsByUser
                                .computeIfAbsent(link.userId(), ignored -> new ArrayList<>())
                                .add(link.roleId()));
        return Map.copyOf(roleIdsByUser);
    }

    public void add(long userId, long roleId, Instant now) {
        jdbcTemplate.update(
                "INSERT INTO gateway_user_roles (user_id, role_id, created_at) VALUES (?, ?, ?) ON"
                        + " CONFLICT (user_id, role_id) DO NOTHING",
                userId,
                roleId,
                now);
    }

    public void replace(long userId, Collection<Long> roleIds, Instant now) {
        jdbcTemplate.update("DELETE FROM gateway_user_roles WHERE user_id = ?", userId);
        if (!roleIds.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "INSERT INTO gateway_user_roles (user_id, role_id, created_at) VALUES (?, ?, ?)"
                            + " ON CONFLICT (user_id, role_id) DO NOTHING",
                    roleIds.stream().map(roleId -> new Object[] {userId, roleId, now}).toList());
        }
        if (authState != null) authState.reloadUser(userId);
    }

    private record UserRoleLink(long userId, long roleId) {}
}
