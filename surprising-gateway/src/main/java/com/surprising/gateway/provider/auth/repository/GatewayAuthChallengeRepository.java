package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.AuthChallenge;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayAuthChallengeRepository {
    private static final String COLS =
            "challenge_id, user_id, purpose, channel, destination, code_hash, expires_at, attempts,"
                    + " consumed_at";
    private final JdbcClient jdbc;

    public GatewayAuthChallengeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AuthChallenge create(
            long userId,
            String purpose,
            String channel,
            String destination,
            String codeHash,
            Instant expiresAt,
            String requestIp,
            Instant now) {
        return jdbc.sql(
                        """
                        INSERT INTO gateway_auth_challenges (user_id, purpose, channel, destination, code_hash, expires_at, attempts, request_ip, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, 0, CAST(? AS inet), ?) RETURNING\
                        """
                                + " "
                                + COLS)
                .params(
                        userId,
                        purpose,
                        channel,
                        destination,
                        codeHash,
                        JdbcRows.timestamp(expiresAt),
                        requestIp,
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(AuthChallenge.class))
                .single();
    }

    public Optional<AuthChallenge> findActive(
            long userId, String purpose, String destination, Instant now) {
        return jdbc.sql(
                        """
                        SELECT\
                        """
                                + " "
                                + COLS
                                + """
                                 FROM gateway_auth_challenges
                                WHERE user_id = ? AND purpose = ? AND destination = ? AND consumed_at IS NULL AND expires_at > ?
                                ORDER BY created_at DESC, challenge_id DESC LIMIT 1\
                                """)
                .params(userId, purpose, destination, JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(AuthChallenge.class))
                .optional();
    }

    public Optional<AuthChallenge> findActive(
            long challengeId, long userId, String purpose, Instant now) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_auth_challenges WHERE challenge_id = ? AND user_id"
                                + " = ? AND purpose = ? AND consumed_at IS NULL AND expires_at > ?"
                                + " AND attempts < 5")
                .params(challengeId, userId, purpose, JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(AuthChallenge.class))
                .optional();
    }

    public boolean incrementAttempts(long challengeId, long userId, Instant now) {
        return jdbc.sql(
                                "UPDATE gateway_auth_challenges SET attempts = attempts + 1,"
                                    + " updated_at = ? WHERE challenge_id = ? AND user_id = ? AND"
                                    + " consumed_at IS NULL AND expires_at > ? AND attempts < 5")
                        .params(
                                JdbcRows.timestamp(now),
                                challengeId,
                                userId,
                                JdbcRows.timestamp(now))
                        .update()
                > 0;
    }

    public boolean consume(long challengeId, long userId, Instant now) {
        return jdbc.sql(
                                "UPDATE gateway_auth_challenges SET consumed_at = ?, updated_at = ?"
                                    + " WHERE challenge_id = ? AND user_id = ? AND consumed_at IS"
                                    + " NULL AND expires_at > ? AND attempts < 5")
                        .params(
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now),
                                challengeId,
                                userId,
                                JdbcRows.timestamp(now))
                        .update()
                > 0;
    }
}
