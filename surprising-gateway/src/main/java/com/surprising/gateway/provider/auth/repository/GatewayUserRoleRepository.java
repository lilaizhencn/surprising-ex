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

/** 只负责 {@code gateway_user_roles} 表；角色编码由服务层通过角色仓储解析。 */
@Repository
public class GatewayUserRoleRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;
    private AuthStateSync authState;

    public GatewayUserRoleRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public List<Long> findRoleIds(long userId) {
        return jdbc.sql("SELECT role_id FROM gateway_user_roles WHERE user_id = ? ORDER BY role_id")
                .params(userId)
                .query(Long.class)
                .list();
    }

    public Map<Long, List<Long>> findRoleIdsByUserIds(Collection<Long> userIds) {
        if (Guards.isEmpty(userIds)) return Map.of();
        Map<Long, List<Long>> roleIdsByUser = new LinkedHashMap<>();
        jdbc.sql(
                        "SELECT user_id, role_id FROM gateway_user_roles WHERE user_id IN (:ids)"
                                + " ORDER BY user_id, role_id")
                .param("ids", userIds)
                .query(JdbcRows.mapperFor(UserRoleLink.class))
                .list()
                .forEach(link ->
                        roleIdsByUser
                                .computeIfAbsent(link.userId(), ignored -> new ArrayList<>())
                                .add(link.roleId()));
        return Map.copyOf(roleIdsByUser);
    }

    public void add(long userId, long roleId, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_user_roles (user_id, role_id, created_at) VALUES (?,"
                                + " ?, ?) ON CONFLICT (user_id, role_id) DO NOTHING")
                .params(userId, roleId, JdbcRows.timestamp(now))
                .update();
    }

    public void replace(long userId, Collection<Long> roleIds, Instant now) {
        jdbc.sql("DELETE FROM gateway_user_roles WHERE user_id = ?").params(userId).update();
        if (!roleIds.isEmpty()) {
            batches.batchUpdate(
                    "INSERT INTO gateway_user_roles (user_id, role_id, created_at) VALUES (?, ?, ?)"
                            + " ON CONFLICT (user_id, role_id) DO NOTHING",
                    roleIds.stream()
                            .map(roleId -> new Object[] {userId, roleId, JdbcRows.timestamp(now)})
                            .toList());
        }
        if (authState != null) authState.reloadUser(userId);
    }

    private record UserRoleLink(long userId, long roleId) {}
}
