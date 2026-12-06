package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.AuthChallenge;
import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayAuthChallengeRepository {
    private static final String COLS =
            "challenge_id, user_id, purpose, channel, destination, code_hash, expires_at, attempts,"
                    + " consumed_at";
    private final JpaSqlOperations jdbcTemplate;

    public GatewayAuthChallengeRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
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
        return jdbcTemplate.queryForObject(
                """
                INSERT INTO gateway_auth_challenges (user_id, purpose, channel, destination, code_hash, expires_at, attempts, request_ip, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 0, CAST(? AS inet), ?) RETURNING\
                """
                        + " "
                        + COLS,
                AuthChallenge.class,
                userId,
                purpose,
                channel,
                destination,
                codeHash,
                expiresAt,
                requestIp,
                now);
    }

    public Optional<AuthChallenge> findActive(
            long userId, String purpose, String destination, Instant now) {
        return jdbcTemplate.queryOptional(
                """
                SELECT\
                """
                        + " "
                        + COLS
                        + """
                         FROM gateway_auth_challenges
                        WHERE user_id = ? AND purpose = ? AND destination = ? AND consumed_at IS NULL AND expires_at > ?
                        ORDER BY created_at DESC, challenge_id DESC LIMIT 1\
                        """,
                AuthChallenge.class,
                userId,
                purpose,
                destination,
                now);
    }

    public Optional<AuthChallenge> findActive(
            long challengeId, long userId, String purpose, Instant now) {
        return jdbcTemplate.queryOptional(
                "SELECT "
                        + COLS
                        + " FROM gateway_auth_challenges WHERE challenge_id = ? AND user_id = ? AND"
                        + " purpose = ? AND consumed_at IS NULL AND expires_at > ? AND attempts <"
                        + " 5",
                AuthChallenge.class,
                challengeId,
                userId,
                purpose,
                now);
    }

    public boolean incrementAttempts(long challengeId, long userId, Instant now) {
        return jdbcTemplate.update(
                        "UPDATE gateway_auth_challenges SET attempts = attempts + 1, updated_at = ?"
                            + " WHERE challenge_id = ? AND user_id = ? AND consumed_at IS NULL AND"
                            + " expires_at > ? AND attempts < 5",
                        now,
                        challengeId,
                        userId,
                        now)
                > 0;
    }

    public boolean consume(long challengeId, long userId, Instant now) {
        return jdbcTemplate.update(
                        "UPDATE gateway_auth_challenges SET consumed_at = ?, updated_at = ? WHERE"
                                + " challenge_id = ? AND user_id = ? AND consumed_at IS NULL AND"
                                + " expires_at > ? AND attempts < 5",
                        now,
                        now,
                        challengeId,
                        userId,
                        now)
                > 0;
    }
}
