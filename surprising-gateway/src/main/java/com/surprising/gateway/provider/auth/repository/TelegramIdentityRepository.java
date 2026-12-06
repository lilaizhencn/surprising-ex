package com.surprising.gateway.provider.auth.repository;

import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** 只访问 gateway_telegram_identities。读取是普通查询，不持有行锁或咨询锁。 */
@Repository
public class TelegramIdentityRepository {
    private final JpaSqlOperations jdbc;

    public TelegramIdentityRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Long> find(String subject) {
        return jdbc.queryOptional(
                "SELECT user_id FROM gateway_telegram_identities WHERE subject = ? AND revoked_at"
                        + " IS NULL",
                Long.class,
                subject);
    }

    public boolean revoked(String subject) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM gateway_telegram_identities WHERE subject = ?"
                                + " AND revoked_at IS NOT NULL)",
                        Boolean.class,
                        subject));
    }

    public Optional<Long> revoke(String subject, Instant now) {
        return jdbc.queryOptional(
                "UPDATE gateway_telegram_identities SET revoked_at = ? WHERE subject = ? AND"
                        + " revoked_at IS NULL RETURNING user_id",
                Long.class,
                now,
                subject);
    }

    public void bind(String subject, long userId, Instant now) {
        jdbc.update(
                "INSERT INTO gateway_telegram_identities(subject, user_id, created_at) VALUES (?,"
                        + " ?, ?)",
                subject,
                userId,
                now);
    }
}
