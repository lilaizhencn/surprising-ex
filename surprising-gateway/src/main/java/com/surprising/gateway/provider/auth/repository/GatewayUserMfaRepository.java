package com.surprising.gateway.provider.auth.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_user_mfa} 表。 */
@Repository
public class GatewayUserMfaRepository {
    private final JpaSqlOperations jdbcTemplate;

    public GatewayUserMfaRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<MfaCredential> find(long userId) {
        return jdbcTemplate.queryOptional(
                "SELECT user_id, totp_secret_ciphertext, enabled, verified_at, created_at,"
                        + " updated_at FROM gateway_user_mfa WHERE user_id = ?",
                MfaCredential.class,
                userId);
    }

    public void upsertSecret(long userId, String secretCiphertext, Instant now) {
        int updated =
                jdbcTemplate.update(
                        """
                        INSERT INTO gateway_user_mfa (user_id, totp_secret_ciphertext, enabled, verified_at, created_at, updated_at)
                        VALUES (?, ?, FALSE, NULL, ?, ?)
                        ON CONFLICT (user_id) DO UPDATE
                           SET totp_secret_ciphertext = EXCLUDED.totp_secret_ciphertext, enabled = FALSE,
                               verified_at = NULL, updated_at = EXCLUDED.updated_at, last_login_step = -1
                         WHERE gateway_user_mfa.enabled = FALSE AND gateway_user_mfa.verified_at IS NULL
                        """,
                        userId,
                        secretCiphertext,
                        now,
                        now);
        Guards.rejectIf(updated == 0, "disable existing authenticator before enrolling a new one");
    }

    public void enable(long userId, Instant now) {
        Guards.rejectIf(
                jdbcTemplate.update(
                                "UPDATE gateway_user_mfa SET enabled = TRUE, verified_at = ?,"
                                        + " updated_at = ? WHERE user_id = ?",
                                now,
                                now,
                                userId)
                        == 0,
                "mfa enrollment not found");
    }

    public void disable(long userId, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_user_mfa SET enabled = FALSE, verified_at = NULL, updated_at = ?"
                        + " WHERE user_id = ?",
                Timestamp.from(now),
                userId);
    }

    public boolean consumeCode(long userId, long step) {
        return jdbcTemplate.update(
                        "UPDATE gateway_user_mfa SET last_login_step = ? WHERE user_id = ? AND"
                                + " last_login_step < ?",
                        step,
                        userId,
                        step)
                == 1;
    }

    public boolean consumeVerifiedLoginCode(long userId, long step) {
        return jdbcTemplate.update(
                        "UPDATE gateway_user_mfa SET last_login_step = ? WHERE user_id = ? AND"
                            + " enabled = true AND verified_at IS NOT NULL AND last_login_step < ?",
                        step,
                        userId,
                        step)
                == 1;
    }

    public record MfaCredential(
            long userId,
            String totpSecretCiphertext,
            boolean enabled,
            Instant verifiedAt,
            Instant createdAt,
            Instant updatedAt) {}
}
