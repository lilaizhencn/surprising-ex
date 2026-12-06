package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_users} 表，角色等关联数据由服务层聚合。 */
@Repository
public class GatewayUserRepository {
    private static final String USER_COLS =
            "user_id, username, email, phone, status, created_at, display_name, status_reason,"
                    + " frozen_until";
    private static final String CRED_COLS =
            "user_id, username, email, phone, password_hash, status, created_at, status_reason,"
                    + " frozen_until";
    private static final String FILTER_SQL =
            "SELECT "
                    + USER_COLS
                    + " FROM gateway_users WHERE (CAST(? AS text) IS NULL OR username LIKE ? OR"
                    + " CAST(user_id AS TEXT) = ? OR lower(email) LIKE ? OR phone LIKE ?) AND"
                    + " (CAST(? AS text) IS NULL OR status = ?)";
    private static final List<AdminCursorPage.SortSpec> SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "user_id", true),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "user_id", false));
    private static final List<String> VALID_STATUSES =
            List.of("NORMAL", "FROZEN", "TRADE_DISABLED", "WITHDRAW_DISABLED");
    private final JpaSqlOperations jdbcTemplate;
    private AuthStateSync authState;

    public GatewayUserRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Autowired(required = false)
    public void setAuthState(AuthStateSync authState) {
        this.authState = authState;
    }

    public UserRecord create(String username, String email, String passwordHash, Instant now) {
        return create(username, email, null, passwordHash, now);
    }

    public UserRecord create(
            String username, String email, String phone, String passwordHash, Instant now) {
        try {
            return jdbcTemplate.queryForObject(
                    "INSERT INTO gateway_users (username, email, phone, password_hash, status,"
                        + " created_at, updated_at) VALUES (?, ?, ?, ?, 'NORMAL', ?, ?) RETURNING "
                            + USER_COLS,
                    UserRecord.class,
                    username,
                    email,
                    phone,
                    passwordHash,
                    now,
                    now);
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("email, phone or username already exists", ex);
        }
    }

    public Optional<UserCredential> findCredentialByUsername(String username) {
        return jdbcTemplate.queryOptional(
                "SELECT " + CRED_COLS + " FROM gateway_users WHERE username = ?",
                UserCredential.class,
                username);
    }

    public Optional<UserCredential> findCredentialByEmail(String email) {
        return jdbcTemplate.queryOptional(
                "SELECT " + CRED_COLS + " FROM gateway_users WHERE lower(email) = lower(?)",
                UserCredential.class,
                email);
    }

    public Optional<UserCredential> findCredentialByPhone(String phone) {
        return jdbcTemplate.queryOptional(
                "SELECT " + CRED_COLS + " FROM gateway_users WHERE phone = ?",
                UserCredential.class,
                phone);
    }

    public Optional<UserCredential> findCredentialByUserId(long userId) {
        return jdbcTemplate.queryOptional(
                "SELECT " + CRED_COLS + " FROM gateway_users WHERE user_id = ?",
                UserCredential.class,
                userId);
    }

    public Optional<UserRecord> find(long userId) {
        return jdbcTemplate.queryOptional(
                "SELECT " + USER_COLS + " FROM gateway_users WHERE user_id = ?",
                UserRecord.class,
                userId);
    }

    /** 与C2C设置/商家审核串行；只锁用户行，锁随调用方业务事务释放。 */
    public boolean lockForNoKeyUpdate(long userId) {
        return !jdbcTemplate
                .query(
                        "SELECT user_id FROM gateway_users WHERE user_id = ? FOR NO KEY UPDATE",
                        Long.class,
                        userId)
                .isEmpty();
    }

    public List<UserRecord> find(UserQueryFilter filter, int limit) {
        String q = likeParameter(filter.term());
        return jdbcTemplate.query(
                FILTER_SQL + " ORDER BY created_at DESC, user_id DESC LIMIT ?",
                UserRecord.class,
                q,
                q,
                filter.exactUserIdText(),
                q,
                q,
                filter.status(),
                filter.status(),
                limit);
    }

    public AdminCursorPage.CursorPage<UserRecord> findPage(
            UserQueryFilter filter, AuthPageQuery pageQuery) {
        String q = likeParameter(filter.term());
        return AuthCursorQueries.query(
                jdbcTemplate,
                FILTER_SQL,
                AuthCursorQueries.resolveSort(SORTS, pageQuery),
                pageQuery.after(),
                pageQuery.limit(),
                UserRecord.class,
                UserRecord::createdAt,
                UserRecord::userId,
                q,
                q,
                filter.exactUserIdText(),
                q,
                q,
                filter.status(),
                filter.status());
    }

    public Optional<UserRecord> updateStatus(long userId, String status, Instant now) {
        return updateStatus(userId, status, null, null, now);
    }

    public Optional<UserRecord> updateStatus(
            long userId, String status, String reason, Instant frozenUntil, Instant now) {
        String normalized = normalizeStatus(status);
        String normalizedReason =
                "NORMAL".equals(normalized) || Guards.isBlank(reason) ? null : reason.trim();
        Optional<UserRecord> updated =
                jdbcTemplate.queryOptional(
                        "UPDATE gateway_users SET status = ?, status_reason = ?, frozen_until = ?,"
                                + " updated_at = ? WHERE user_id = ? RETURNING "
                                + USER_COLS,
                        UserRecord.class,
                        normalized,
                        normalizedReason,
                        "NORMAL".equals(normalized) ? null : frozenUntil,
                        now,
                        userId);
        if (updated.isPresent() && authState != null) authState.reloadUser(userId);
        return updated;
    }

    public int updatePasswordHash(long userId, String passwordHash, Instant now) {
        return jdbcTemplate.update(
                "UPDATE gateway_users SET password_hash = ?, updated_at = ? WHERE user_id = ?",
                passwordHash,
                now,
                userId);
    }

    public void recordSecurityChange(long userId, Instant restrictedUntil, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_users SET withdrawal_restricted_until ="
                    + " GREATEST(COALESCE(withdrawal_restricted_until, ?), ?), updated_at = ? WHERE"
                    + " user_id = ?",
                restrictedUntil,
                restrictedUntil,
                now,
                userId);
    }

    public Optional<Instant> withdrawalRestrictedUntil(long userId) {
        return jdbcTemplate.queryOptional(
                "SELECT withdrawal_restricted_until FROM gateway_users WHERE user_id = ?",
                Instant.class,
                userId);
    }

    public void markEmailVerified(long userId, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_users SET email_verified_at = COALESCE(email_verified_at, ?),"
                        + " updated_at = ? WHERE user_id = ?",
                now,
                now,
                userId);
    }

    public void lockForUpdate(long userId) {
        jdbcTemplate.queryForObject(
                "SELECT user_id FROM gateway_users WHERE user_id = ? FOR UPDATE",
                Long.class,
                userId);
    }

    public void updateVerifiedEmailContact(long userId, String email, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_users SET email = ?, updated_at = ?, email_verified_at ="
                        + " CURRENT_TIMESTAMP WHERE user_id = ?",
                email,
                now,
                userId);
        if (authState != null) authState.reloadUser(userId);
    }

    public void updatePhoneContact(long userId, String phone, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_users SET phone = ?, updated_at = ? WHERE user_id = ?",
                phone,
                now,
                userId);
    }

    public void updateNickname(long userId, String name, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_users SET display_name = ?, updated_at = ? WHERE user_id = ?",
                name,
                now,
                userId);
        if (authState != null) authState.reloadUser(userId);
    }

    private static String likeParameter(String term) {
        return term == null ? null : "%" + term.replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static String normalizeStatus(String status) {
        String normalized = Guards.isBlank(status) ? null : status.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                normalized == null || !VALID_STATUSES.contains(normalized), "invalid user status");
        return normalized;
    }

    public record UserRecord(
            long userId,
            String username,
            String email,
            String phone,
            String status,
            Instant createdAt,
            String displayName,
            String statusReason,
            Instant frozenUntil) {
        public UserRecord(
                long userId,
                String username,
                String email,
                String phone,
                String status,
                Instant createdAt,
                String displayName) {
            this(userId, username, email, phone, status, createdAt, displayName, null, null);
        }

        public UserRecord(
                long userId,
                String username,
                String email,
                String phone,
                String status,
                Instant createdAt) {
            this(userId, username, email, phone, status, createdAt, null, null, null);
        }

        public UserRecord(
                long userId, String username, String email, String status, Instant createdAt) {
            this(userId, username, email, null, status, createdAt, null, null, null);
        }
    }

    public record UserCredential(
            long userId,
            String username,
            String email,
            String phone,
            String passwordHash,
            String status,
            Instant createdAt,
            String statusReason,
            Instant frozenUntil) {
        public UserCredential(
                long userId,
                String username,
                String email,
                String phone,
                String passwordHash,
                String status,
                Instant createdAt) {
            this(userId, username, email, phone, passwordHash, status, createdAt, null, null);
        }

        public UserCredential(
                long userId,
                String username,
                String email,
                String passwordHash,
                String status,
                Instant createdAt) {
            this(userId, username, email, null, passwordHash, status, createdAt, null, null);
        }
    }
}
