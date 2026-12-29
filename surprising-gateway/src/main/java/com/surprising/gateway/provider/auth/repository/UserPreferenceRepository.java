package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 用户跨设备显示偏好（语言与计价法币）持久化仓储。 */
@Repository
public class UserPreferenceRepository {
    public record UserPreferences(String language, String currency, Instant updatedAt) {}

    private final JdbcClient jdbc;
    private final AtomicBoolean tableEnsured = new AtomicBoolean(false);

    public UserPreferenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private void ensureTable() {
        if (tableEnsured.get()) return;
        jdbc.sql(
                        """
                        CREATE TABLE IF NOT EXISTS gateway_user_preferences (
                            user_id BIGINT PRIMARY KEY,
                            language VARCHAR(16),
                            currency VARCHAR(16),
                            updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                        )\
                        """)
                .update();
        tableEnsured.set(true);
    }

    public Optional<UserPreferences> find(long userId) {
        ensureTable();
        return jdbc.sql(
                        "SELECT language, currency, updated_at FROM gateway_user_preferences WHERE"
                                + " user_id = ?")
                .params(userId)
                .query(JdbcRows.mapperFor(UserPreferences.class))
                .optional();
    }

    public UserPreferences upsert(long userId, String language, String currency, Instant now) {
        ensureTable();
        return jdbc.sql(
                        """
                        INSERT INTO gateway_user_preferences (user_id, language, currency, updated_at)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT (user_id) DO UPDATE SET
                            language = COALESCE(EXCLUDED.language, gateway_user_preferences.language),
                            currency = COALESCE(EXCLUDED.currency, gateway_user_preferences.currency),
                            updated_at = EXCLUDED.updated_at
                        RETURNING language, currency, updated_at\
                        """)
                .params(userId, language, currency, JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(UserPreferences.class))
                .single();
    }
}
