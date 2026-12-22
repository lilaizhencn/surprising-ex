package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 gateway_user_access_blocks，保存账号所有者的设备/IP 访问限制。 */
@Repository
public class GatewayUserAccessBlockRepository {
    private final JdbcClient jdbc;
    private AuthStateSync authState;

    public GatewayUserAccessBlockRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public boolean blocked(long userId, String type, String value) {
        if (Guards.isBlank(value)) return false;
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM gateway_user_access_blocks WHERE"
                                        + " user_id = ? AND block_type = ? AND block_value = ? AND"
                                        + " revoked_at IS NULL)")
                        .params(userId, type, value)
                        .query(Boolean.class)
                        .single());
    }

    public void block(long userId, String type, String value, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_user_access_blocks (user_id, block_type, block_value,"
                            + " created_at) VALUES (?, ?, ?, ?) ON CONFLICT (user_id, block_type,"
                            + " block_value) WHERE revoked_at IS NULL DO NOTHING")
                .params(userId, type, value, JdbcRows.timestamp(now))
                .update();
        if (authState != null) authState.reloadUser(userId);
    }

    public int unblock(long userId, String type, String value, Instant now) {
        int changed =
                jdbc.sql(
                                "UPDATE gateway_user_access_blocks SET revoked_at = ? WHERE user_id"
                                    + " = ? AND block_type = ? AND block_value = ? AND revoked_at"
                                    + " IS NULL")
                        .params(JdbcRows.timestamp(now), userId, type, value)
                        .update();
        if (changed > 0 && authState != null) authState.reloadUser(userId);
        return changed;
    }

    public List<BlockedAccess> active(long userId, String type) {
        return jdbc.sql(
                        "SELECT block_value AS value, created_at FROM gateway_user_access_blocks"
                            + " WHERE user_id = ? AND block_type = ? AND revoked_at IS NULL ORDER"
                            + " BY created_at DESC")
                .params(userId, type)
                .query(JdbcRows.mapperFor(BlockedAccess.class))
                .list();
    }

    public Set<String> activeValues(long userId, String type, List<String> values) {
        if (values.isEmpty()) return Set.of();
        return new HashSet<>(
                jdbc.sql(
                                "SELECT block_value FROM gateway_user_access_blocks WHERE user_id ="
                                    + " :userId AND block_type = :type AND revoked_at IS NULL AND"
                                    + " block_value IN (:values)")
                        .params(Map.of("userId", userId, "type", type, "values", values))
                        .query(String.class)
                        .list());
    }

    public record BlockedAccess(String value, Instant createdAt) {}
}
