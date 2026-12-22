package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayApiKeyRepository {
    private static final String COLS =
            "api_key_id, user_id, api_key, secret_ciphertext, label, permissions, ip_allowlist,"
                    + " status, created_at, revoked_at";
    private final JdbcClient jdbc;
    private AuthStateSync authState;

    public GatewayApiKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public ApiKeyRecord create(
            UUID apiKeyId,
            long userId,
            String apiKey,
            String secretCiphertext,
            String label,
            String permissions,
            String ipAllowlist,
            Instant now) {
        ApiKeyRecord created =
                jdbc.sql(
                                """
                                INSERT INTO gateway_api_keys (api_key_id, user_id, api_key, secret_ciphertext, label, permissions, ip_allowlist, created_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING\
                                """
                                        + " "
                                        + COLS)
                        .params(
                                apiKeyId,
                                userId,
                                apiKey,
                                secretCiphertext,
                                label,
                                permissions,
                                ipAllowlist,
                                JdbcRows.timestamp(now))
                        .query(JdbcRows.mapperFor(ApiKeyRecord.class))
                        .single();
        if (authState != null) authState.apiKeyChanged(apiKey);
        return created;
    }

    public Optional<ApiKeyRecord> active(String apiKey) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_api_keys WHERE api_key = ? AND status = 'ACTIVE'")
                .params(apiKey)
                .query(JdbcRows.mapperFor(ApiKeyRecord.class))
                .optional();
    }

    public List<ApiKeyRecord> list(long userId) {
        return listForUsers(List.of(userId));
    }

    public List<ApiKeyRecord> listForUsers(List<Long> userIds) {
        if (Guards.isEmpty(userIds)) return List.of();
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_api_keys WHERE user_id = ANY(?) ORDER BY"
                                + " created_at DESC, api_key_id DESC")
                .params((Object) userIds.toArray(Long[]::new))
                .query(JdbcRows.mapperFor(ApiKeyRecord.class))
                .list();
    }

    public boolean revoke(long userId, String apiKey, Instant now) {
        return revokeForUsers(List.of(userId), apiKey, now);
    }

    public boolean revokeForUsers(List<Long> userIds, String apiKey, Instant now) {
        if (Guards.isEmpty(userIds)) return false;
        boolean revoked =
                jdbc.sql(
                                        "UPDATE gateway_api_keys SET status = 'REVOKED', revoked_at"
                                                + " = ? WHERE user_id = ANY(?) AND api_key = ? AND"
                                                + " status = 'ACTIVE'")
                                .params(
                                        JdbcRows.timestamp(now),
                                        (Object) userIds.toArray(Long[]::new),
                                        apiKey)
                                .update()
                        == 1;
        if (revoked && authState != null) authState.apiKeyChanged(apiKey);
        return revoked;
    }

    public boolean update(
            long userId, String apiKey, String label, String permissions, String ipAllowlist) {
        return updateForUsers(List.of(userId), apiKey, label, permissions, ipAllowlist);
    }

    public boolean updateForUsers(
            List<Long> userIds,
            String apiKey,
            String label,
            String permissions,
            String ipAllowlist) {
        if (Guards.isEmpty(userIds)) return false;
        boolean updated =
                jdbc.sql(
                                        "UPDATE gateway_api_keys SET label = ?, permissions = ?,"
                                            + " ip_allowlist = ? WHERE user_id = ANY(?) AND api_key"
                                            + " = ? AND status = 'ACTIVE'")
                                .params(
                                        label,
                                        permissions,
                                        ipAllowlist,
                                        (Object) userIds.toArray(Long[]::new),
                                        apiKey)
                                .update()
                        == 1;
        if (updated && authState != null) authState.apiKeyChanged(apiKey);
        return updated;
    }

    public Optional<ApiKeyRecord> findActiveForUsers(List<Long> userIds, String apiKey) {
        if (Guards.isEmpty(userIds) || Guards.isBlank(apiKey)) return Optional.empty();
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_api_keys WHERE user_id = ANY(?) AND api_key = ?"
                                + " AND status = 'ACTIVE'")
                .params((Object) userIds.toArray(Long[]::new), apiKey)
                .query(JdbcRows.mapperFor(ApiKeyRecord.class))
                .optional();
    }

    public record ApiKeyRecord(
            UUID apiKeyId,
            long userId,
            String apiKey,
            String secretCiphertext,
            String label,
            String permissions,
            String ipAllowlist,
            String status,
            Instant createdAt,
            Instant revokedAt) {}
}
