package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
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
    private final JdbcClient jdbc;
    private AuthStateSync authState;

    public GatewayUserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
            return jdbc.sql(
                            "INSERT INTO gateway_users (username, email, phone, password_hash,"
                                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, 'NORMAL',"
                                + " ?, ?) RETURNING "
                                    + USER_COLS)
                    .params(
                            username,
                            email,
                            phone,
                            passwordHash,
                            JdbcRows.timestamp(now),
                            JdbcRows.timestamp(now))
                    .query(JdbcRows.mapperFor(UserRecord.class))
                    .single();
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("email, phone or username already exists", ex);
        }
    }

    public Optional<UserCredential> findCredentialByUsername(String username) {
        return jdbc.sql("SELECT " + CRED_COLS + " FROM gateway_users WHERE username = ?")
                .params(username)
                .query(JdbcRows.mapperFor(UserCredential.class))
                .optional();
    }

    public Optional<UserCredential> findCredentialByEmail(String email) {
        return jdbc.sql("SELECT " + CRED_COLS + " FROM gateway_users WHERE lower(email) = lower(?)")
                .params(email)
                .query(JdbcRows.mapperFor(UserCredential.class))
                .optional();
    }

    public Optional<UserCredential> findCredentialByPhone(String phone) {
        return jdbc.sql("SELECT " + CRED_COLS + " FROM gateway_users WHERE phone = ?")
                .params(phone)
                .query(JdbcRows.mapperFor(UserCredential.class))
                .optional();
    }

    public Optional<UserCredential> findCredentialByUserId(long userId) {
        return jdbc.sql("SELECT " + CRED_COLS + " FROM gateway_users WHERE user_id = ?")
                .params(userId)
                .query(JdbcRows.mapperFor(UserCredential.class))
                .optional();
    }

    public Optional<UserRecord> find(long userId) {
        return jdbc.sql("SELECT " + USER_COLS + " FROM gateway_users WHERE user_id = ?")
                .params(userId)
                .query(JdbcRows.mapperFor(UserRecord.class))
                .optional();
    }

    /** 与C2C设置/商家审核串行；只锁用户行，锁随调用方业务事务释放。 */
    public boolean lockForNoKeyUpdate(long userId) {
        return !jdbc.sql("SELECT user_id FROM gateway_users WHERE user_id = ? FOR NO KEY UPDATE")
                .params(userId)
                .query(Long.class)
                .list()
                .isEmpty();
    }

    public List<UserRecord> find(UserQueryFilter filter, int limit) {
        String q = likeParameter(filter.term());
        return jdbc.sql(FILTER_SQL + " ORDER BY created_at DESC, user_id DESC LIMIT ?")
                .params(
                        q,
                        q,
                        filter.exactUserIdText(),
                        q,
                        q,
                        filter.status(),
                        filter.status(),
                        limit)
                .query(JdbcRows.mapperFor(UserRecord.class))
                .list();
    }

    public AdminCursorPage.CursorPage<UserRecord> findPage(
            UserQueryFilter filter, AuthPageQuery pageQuery) {
        String q = likeParameter(filter.term());
        return AuthCursorQueries.query(
                jdbc,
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
                jdbc.sql(
                                "UPDATE gateway_users SET status = ?, status_reason = ?,"
                                        + " frozen_until = ?, updated_at = ? WHERE user_id = ?"
                                        + " RETURNING "
                                        + USER_COLS)
                        .params(
                                normalized,
                                normalizedReason,
                                JdbcRows.timestamp(
                                        "NORMAL".equals(normalized) ? null : frozenUntil),
                                JdbcRows.timestamp(now),
                                userId)
                        .query(JdbcRows.mapperFor(UserRecord.class))
                        .optional();
        if (updated.isPresent() && authState != null) authState.reloadUser(userId);
        return updated;
    }

    public int updatePasswordHash(long userId, String passwordHash, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_users SET password_hash = ?, updated_at = ? WHERE user_id ="
                                + " ?")
                .params(passwordHash, JdbcRows.timestamp(now), userId)
                .update();
    }

    public void recordSecurityChange(long userId, Instant restrictedUntil, Instant now) {
        jdbc.sql(
                        "UPDATE gateway_users SET withdrawal_restricted_until ="
                            + " GREATEST(COALESCE(withdrawal_restricted_until, ?), ?), updated_at ="
                            + " ? WHERE user_id = ?")
                .params(
                        JdbcRows.timestamp(restrictedUntil),
                        JdbcRows.timestamp(restrictedUntil),
                        JdbcRows.timestamp(now),
                        userId)
                .update();
    }

    public Optional<Instant> withdrawalRestrictedUntil(long userId) {
        return jdbc.sql("SELECT withdrawal_restricted_until FROM gateway_users WHERE user_id = ?")
                .params(userId)
                .query(JdbcRows.mapperFor(Instant.class))
                .optional();
    }

    public void markEmailVerified(long userId, Instant now) {
        jdbc.sql(
                        "UPDATE gateway_users SET email_verified_at = COALESCE(email_verified_at,"
                                + " ?), updated_at = ? WHERE user_id = ?")
                .params(JdbcRows.timestamp(now), JdbcRows.timestamp(now), userId)
                .update();
    }

    public void lockForUpdate(long userId) {
        jdbc.sql("SELECT user_id FROM gateway_users WHERE user_id = ? FOR UPDATE")
                .params(userId)
                .query(Long.class)
                .single();
    }

    public void updateVerifiedEmailContact(long userId, String email, Instant now) {
        jdbc.sql(
                        "UPDATE gateway_users SET email = ?, updated_at = ?, email_verified_at ="
                                + " CURRENT_TIMESTAMP WHERE user_id = ?")
                .params(email, JdbcRows.timestamp(now), userId)
                .update();
        if (authState != null) authState.reloadUser(userId);
    }

    public void updatePhoneContact(long userId, String phone, Instant now) {
        jdbc.sql("UPDATE gateway_users SET phone = ?, updated_at = ? WHERE user_id = ?")
                .params(phone, JdbcRows.timestamp(now), userId)
                .update();
    }

    public void updateNickname(long userId, String name, Instant now) {
        jdbc.sql("UPDATE gateway_users SET display_name = ?, updated_at = ? WHERE user_id = ?")
                .params(name, JdbcRows.timestamp(now), userId)
                .update();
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
