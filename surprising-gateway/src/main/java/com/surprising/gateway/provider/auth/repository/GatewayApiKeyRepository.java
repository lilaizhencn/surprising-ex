package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayApiKeyRepository {
    private static final String COLS =
            "api_key_id, user_id, api_key, secret_ciphertext, label, permissions, ip_allowlist,"
                    + " status, created_at, revoked_at";
    private final JpaSqlOperations jdbcTemplate;
    private AuthStateSync authState;

    public GatewayApiKeyRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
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
                jdbcTemplate.queryForObject(
                        """
                        INSERT INTO gateway_api_keys (api_key_id, user_id, api_key, secret_ciphertext, label, permissions, ip_allowlist, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING\
                        """
                                + " "
                                + COLS,
                        ApiKeyRecord.class,
                        apiKeyId,
                        userId,
                        apiKey,
                        secretCiphertext,
                        label,
                        permissions,
                        ipAllowlist,
                        now);
        if (authState != null) authState.apiKeyChanged(apiKey);
        return created;
    }

    public Optional<ApiKeyRecord> active(String apiKey) {
        return jdbcTemplate.queryOptional(
                "SELECT " + COLS + " FROM gateway_api_keys WHERE api_key = ? AND status = 'ACTIVE'",
                ApiKeyRecord.class,
                apiKey);
    }

    public List<ApiKeyRecord> list(long userId) {
        return listForUsers(List.of(userId));
    }

    public List<ApiKeyRecord> listForUsers(List<Long> userIds) {
        if (Guards.isEmpty(userIds)) return List.of();
        return jdbcTemplate.query(
                "SELECT "
                        + COLS
                        + " FROM gateway_api_keys WHERE user_id = ANY(?) ORDER BY created_at DESC,"
                        + " api_key_id DESC",
                ApiKeyRecord.class,
                (Object) userIds.toArray(Long[]::new));
    }

    public boolean revoke(long userId, String apiKey, Instant now) {
        return revokeForUsers(List.of(userId), apiKey, now);
    }

    public boolean revokeForUsers(List<Long> userIds, String apiKey, Instant now) {
        if (Guards.isEmpty(userIds)) return false;
        boolean revoked =
                jdbcTemplate.update(
                                "UPDATE gateway_api_keys SET status = 'REVOKED', revoked_at = ?"
                                        + " WHERE user_id = ANY(?) AND api_key = ? AND status ="
                                        + " 'ACTIVE'",
                                now,
                                (Object) userIds.toArray(Long[]::new),
                                apiKey)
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
                jdbcTemplate.update(
                                "UPDATE gateway_api_keys SET label = ?, permissions = ?,"
                                    + " ip_allowlist = ? WHERE user_id = ANY(?) AND api_key = ? AND"
                                    + " status = 'ACTIVE'",
                                label,
                                permissions,
                                ipAllowlist,
                                (Object) userIds.toArray(Long[]::new),
                                apiKey)
                        == 1;
        if (updated && authState != null) authState.apiKeyChanged(apiKey);
        return updated;
    }

    public Optional<ApiKeyRecord> findActiveForUsers(List<Long> userIds, String apiKey) {
        if (Guards.isEmpty(userIds) || Guards.isBlank(apiKey)) return Optional.empty();
        return jdbcTemplate.queryOptional(
                "SELECT "
                        + COLS
                        + " FROM gateway_api_keys WHERE user_id = ANY(?) AND api_key = ? AND status"
                        + " = 'ACTIVE'",
                ApiKeyRecord.class,
                (Object) userIds.toArray(Long[]::new),
                apiKey);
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
