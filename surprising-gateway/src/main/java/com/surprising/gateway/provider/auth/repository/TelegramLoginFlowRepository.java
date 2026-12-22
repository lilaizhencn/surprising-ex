package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.TelegramLoginRows.*;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Shared database state makes callbacks and redemption work across gateway instances. */
@Repository
public class TelegramLoginFlowRepository {
    private final JdbcClient jdbc;

    public TelegramLoginFlowRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 同设备新建流水需在调用方事务中串行，避免COUNT后并发INSERT突破五个未完成尝试的限制。 */
    public void lockDevice(String deviceId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("telegram-login-device:" + deviceId)
                .query(rs -> {});
    }

    public void removeExpired() {
        jdbc.sql("DELETE FROM gateway_telegram_login_flows WHERE expires_at < now()").update();
    }

    public int activeCount(String deviceId) {
        return jdbc.sql("SELECT count(*) FROM gateway_telegram_login_flows WHERE device_id = ?")
                .params(deviceId)
                .query(Integer.class)
                .single();
    }

    public void create(
            String stateHash,
            String verifierHash,
            String nonce,
            String pkce,
            String deviceId,
            Instant expiresAt,
            boolean returnToApp) {
        jdbc.sql(
                        """
                        INSERT INTO gateway_telegram_login_flows (state_hash, verifier_hash, nonce, code_verifier, device_id, expires_at, return_to_app)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        stateHash,
                        verifierHash,
                        nonce,
                        pkce,
                        deviceId,
                        JdbcRows.timestamp(expiresAt),
                        returnToApp)
                .update();
    }

    public Optional<Flow> claimCallback(String stateHash, Instant now) {
        return jdbc.sql(
                        """
                        UPDATE gateway_telegram_login_flows SET callback_claimed = true
                         WHERE state_hash = ? AND expires_at > ? AND NOT callback_claimed
                        RETURNING nonce, code_verifier, return_to_app
                        """)
                .params(stateHash, JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(Flow.class))
                .optional();
    }

    public void authorized(String stateHash, String subject, String displayName) {
        jdbc.sql(
                        "UPDATE gateway_telegram_login_flows SET subject = ?, display_name = ?"
                                + " WHERE state_hash = ? AND callback_claimed AND NOT failed")
                .params(subject, displayName, stateHash)
                .update();
    }

    public void failed(String stateHash) {
        jdbc.sql("UPDATE gateway_telegram_login_flows SET failed = true WHERE state_hash = ?")
                .params(stateHash)
                .update();
    }

    /** Caller holds the row lock until account creation and session issuance commit. */
    public Optional<Result> lockResult(
            String stateHash, String verifierHash, String deviceId, Instant now) {
        return jdbc.sql(
                        "SELECT subject, display_name, failed FROM gateway_telegram_login_flows"
                            + " WHERE state_hash = ? AND verifier_hash = ? AND device_id = ? AND"
                            + " expires_at > ? FOR UPDATE")
                .params(stateHash, verifierHash, deviceId, JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(Result.class))
                .optional();
    }

    public void consume(String stateHash) {
        jdbc.sql("DELETE FROM gateway_telegram_login_flows WHERE state_hash = ?")
                .params(stateHash)
                .update();
    }
}
