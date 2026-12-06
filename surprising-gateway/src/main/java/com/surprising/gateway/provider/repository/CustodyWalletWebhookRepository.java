package com.surprising.gateway.provider.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import org.springframework.stereotype.Repository;

@Repository
public class CustodyWalletWebhookRepository {
    private final JpaSqlOperations jdbcTemplate;

    public CustodyWalletWebhookRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public ClaimResult claim(String eventId, String eventType, String bodySha256, Instant now) {
        int inserted =
                jdbcTemplate.update(
                        """
                        INSERT INTO gateway_wallet_webhook_events (event_id, event_type, body_sha256, status, attempts, received_at, updated_at)
                        VALUES (?, ?, ?, 'PROCESSING', 1, ?, ?) ON CONFLICT (event_id) DO NOTHING
                        """,
                        eventId,
                        eventType,
                        bodySha256,
                        now,
                        now);
        if (inserted == 1) return ClaimResult.CLAIMED;
        EventState state =
                jdbcTemplate
                        .queryOptional(
                                "SELECT event_type, body_sha256, status FROM"
                                        + " gateway_wallet_webhook_events WHERE event_id = ?",
                                EventState.class,
                                eventId)
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "wallet webhook event disappeared during claim"));
        Guards.rejectIf(
                !state.bodySha256().equals(bodySha256) || !state.eventType().equals(eventType),
                "wallet webhook event payload changed");
        if ("PROCESSED".equals(state.status())) return ClaimResult.PROCESSED;
        int reclaimed =
                jdbcTemplate.update(
                        """
                        UPDATE gateway_wallet_webhook_events
                           SET status = 'PROCESSING', attempts = attempts + 1, error_message = NULL, updated_at = ?
                         WHERE event_id = ? AND (status = 'FAILED' OR (status = 'PROCESSING' AND updated_at < now() - interval '5 minutes'))
                        """,
                        now,
                        eventId);
        return reclaimed == 1 ? ClaimResult.CLAIMED : ClaimResult.IN_PROGRESS;
    }

    public void markProcessed(String eventId, Instant now) {
        jdbcTemplate.update(
                "UPDATE gateway_wallet_webhook_events SET status = 'PROCESSED', error_message ="
                        + " NULL, processed_at = ?, updated_at = ? WHERE event_id = ?",
                now,
                now,
                eventId);
    }

    public void markFailed(String eventId, String errorMessage, Instant now) {
        String msg =
                errorMessage == null
                        ? "wallet webhook processing failed"
                        : errorMessage.substring(0, Math.min(errorMessage.length(), 500));
        jdbcTemplate.update(
                "UPDATE gateway_wallet_webhook_events SET status = 'FAILED', error_message = ?,"
                        + " updated_at = ? WHERE event_id = ?",
                msg,
                now,
                eventId);
    }

    public enum ClaimResult {
        CLAIMED,
        PROCESSED,
        IN_PROGRESS
    }

    private record EventState(String eventType, String bodySha256, String status) {}
}
