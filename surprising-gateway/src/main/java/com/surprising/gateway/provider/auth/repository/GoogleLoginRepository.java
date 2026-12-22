package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class GoogleLoginRepository {
    private final JdbcClient jdbc;

    public GoogleLoginRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void createChallenge(String nonceHash, String device, Instant expires) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("google-device:" + device)
                .query(rs -> {});
        jdbc.sql("DELETE FROM gateway_google_login_challenges WHERE expires_at <= now()").update();
        // One Tap starts automatically. Keep a bounded set across tabs without locking out page
        // refreshes.
        jdbc.sql(
                        """
                        DELETE FROM gateway_google_login_challenges WHERE nonce_hash IN (
                            SELECT nonce_hash FROM gateway_google_login_challenges WHERE device_id = ?
                            ORDER BY expires_at DESC, nonce_hash OFFSET 4)
                        """)
                .params(device)
                .update();
        jdbc.sql(
                        "INSERT INTO gateway_google_login_challenges(nonce_hash, device_id,"
                                + " expires_at) VALUES (?, ?, ?)")
                .params(nonceHash, device, JdbcRows.timestamp(expires))
                .update();
    }

    public boolean consumeChallenge(String nonceHash, String device, Instant now) {
        return jdbc.sql(
                                "DELETE FROM gateway_google_login_challenges WHERE nonce_hash = ?"
                                        + " AND device_id = ? AND expires_at > ?")
                        .params(nonceHash, device, JdbcRows.timestamp(now))
                        .update()
                == 1;
    }

    public Optional<Long> lockIdentity(String subject) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("google-subject:" + subject)
                .query(rs -> {});
        return jdbc.sql("SELECT user_id FROM gateway_google_identities WHERE subject = ?")
                .params(subject)
                .query(Long.class)
                .optional();
    }

    public void bind(String subject, long userId, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_google_identities(subject, user_id, created_at) VALUES"
                                + " (?, ?, ?)")
                .params(subject, userId, JdbcRows.timestamp(now))
                .update();
    }
}
