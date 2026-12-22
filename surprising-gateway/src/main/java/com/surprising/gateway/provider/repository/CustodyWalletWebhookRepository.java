package com.surprising.gateway.provider.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CustodyWalletWebhookRepository {
    private final JdbcClient jdbc;

    public CustodyWalletWebhookRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public ClaimResult claim(String eventId, String eventType, String bodySha256, Instant now) {
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO gateway_wallet_webhook_events (event_id, event_type, body_sha256, status, attempts, received_at, updated_at)
                                VALUES (?, ?, ?, 'PROCESSING', 1, ?, ?) ON CONFLICT (event_id) DO NOTHING
                                """)
                        .params(
                                eventId,
                                eventType,
                                bodySha256,
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now))
                        .update();
        if (inserted == 1) return ClaimResult.CLAIMED;
        EventState state =
                jdbc.sql(
                                "SELECT event_type, body_sha256, status FROM"
                                        + " gateway_wallet_webhook_events WHERE event_id = ?")
                        .params(eventId)
                        .query(JdbcRows.mapperFor(EventState.class))
                        .optional()
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "wallet webhook event disappeared during claim"));
        Guards.rejectIf(
                !state.bodySha256().equals(bodySha256) || !state.eventType().equals(eventType),
                "wallet webhook event payload changed");
        if ("PROCESSED".equals(state.status())) return ClaimResult.PROCESSED;
        int reclaimed =
                jdbc.sql(
                                """
                                UPDATE gateway_wallet_webhook_events
                                   SET status = 'PROCESSING', attempts = attempts + 1, error_message = NULL, updated_at = ?
                                 WHERE event_id = ? AND (status = 'FAILED' OR (status = 'PROCESSING' AND updated_at < now() - interval '5 minutes'))
                                """)
                        .params(JdbcRows.timestamp(now), eventId)
                        .update();
        return reclaimed == 1 ? ClaimResult.CLAIMED : ClaimResult.IN_PROGRESS;
    }

    public void markProcessed(String eventId, Instant now) {
        jdbc.sql(
                        "UPDATE gateway_wallet_webhook_events SET status = 'PROCESSED',"
                                + " error_message = NULL, processed_at = ?, updated_at = ? WHERE"
                                + " event_id = ?")
                .params(JdbcRows.timestamp(now), JdbcRows.timestamp(now), eventId)
                .update();
    }

    public void markFailed(String eventId, String errorMessage, Instant now) {
        String msg =
                errorMessage == null
                        ? "wallet webhook processing failed"
                        : errorMessage.substring(0, Math.min(errorMessage.length(), 500));
        jdbc.sql(
                        "UPDATE gateway_wallet_webhook_events SET status = 'FAILED', error_message"
                                + " = ?, updated_at = ? WHERE event_id = ?")
                .params(msg, JdbcRows.timestamp(now), eventId)
                .update();
    }

    public enum ClaimResult {
        CLAIMED,
        PROCESSED,
        IN_PROGRESS
    }

    private record EventState(String eventType, String bodySha256, String status) {}
}
