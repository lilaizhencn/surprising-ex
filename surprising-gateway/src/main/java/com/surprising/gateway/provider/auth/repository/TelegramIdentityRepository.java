package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 gateway_telegram_identities。读取是普通查询，不持有行锁或咨询锁。 */
@Repository
public class TelegramIdentityRepository {
    private final JdbcClient jdbc;

    public TelegramIdentityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Long> find(String subject) {
        return jdbc.sql(
                        "SELECT user_id FROM gateway_telegram_identities WHERE subject = ? AND"
                                + " revoked_at IS NULL")
                .params(subject)
                .query(Long.class)
                .optional();
    }

    public boolean revoked(String subject) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM gateway_telegram_identities WHERE"
                                        + " subject = ? AND revoked_at IS NOT NULL)")
                        .params(subject)
                        .query(Boolean.class)
                        .single());
    }

    public Optional<Long> revoke(String subject, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_telegram_identities SET revoked_at = ? WHERE subject = ?"
                                + " AND revoked_at IS NULL RETURNING user_id")
                .params(JdbcRows.timestamp(now), subject)
                .query(Long.class)
                .optional();
    }

    public void bind(String subject, long userId, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_telegram_identities(subject, user_id, created_at)"
                                + " VALUES (?, ?, ?)")
                .params(subject, userId, JdbcRows.timestamp(now))
                .update();
    }
}
