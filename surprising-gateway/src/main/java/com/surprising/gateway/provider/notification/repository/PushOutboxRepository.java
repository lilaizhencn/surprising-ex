package com.surprising.gateway.provider.notification.repository;

import com.surprising.gateway.provider.notification.model.NotificationModels.PushOutboxItem;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PushOutboxRepository {
    private final JdbcClient jdbc;

    public PushOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean enqueue(
            UUID pushId,
            long userId,
            String deviceToken,
            String platform,
            String category,
            String title,
            String body,
            String route,
            String routeParams,
            String idempotencyKey,
            Instant now) {
        return jdbc.sql(
                                """
                                INSERT INTO gateway_push_notification_outbox (
                                    push_id, user_id, device_token, platform, category, title, body, route, route_params,
                                    status, attempts, next_attempt_at, idempotency_key, created_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, ?) ON CONFLICT (idempotency_key) DO NOTHING\
                                """)
                        .params(
                                pushId,
                                userId,
                                deviceToken,
                                platform,
                                category,
                                title,
                                body,
                                route,
                                routeParams,
                                JdbcRows.timestamp(now),
                                idempotencyKey,
                                JdbcRows.timestamp(now))
                        .update()
                > 0;
    }

    public List<PushOutboxItem> claimPending(Instant now, int limit) {
        return jdbc.sql(
                        """
                        WITH claimed AS (
                            SELECT push_id FROM gateway_push_notification_outbox
                             WHERE status = 'PENDING' AND next_attempt_at <= ?
                             ORDER BY next_attempt_at ASC LIMIT ? FOR UPDATE SKIP LOCKED
                        )
                        UPDATE gateway_push_notification_outbox outbox SET status = 'SENDING', attempts = attempts + 1
                          FROM claimed WHERE outbox.push_id = claimed.push_id
                        RETURNING outbox.push_id, outbox.user_id, outbox.device_token, outbox.platform,
                                  outbox.category, outbox.title, outbox.body, outbox.route, outbox.route_params,
                                  outbox.status, outbox.attempts, outbox.next_attempt_at, outbox.last_error,
                                  outbox.idempotency_key, outbox.created_at, outbox.sent_at\
                        """)
                .params(JdbcRows.timestamp(now), limit)
                .query(JdbcRows.mapperFor(PushOutboxItem.class))
                .list();
    }

    public void markSent(UUID pushId, Instant now) {
        jdbc.sql(
                        "UPDATE gateway_push_notification_outbox SET status = 'SENT', sent_at = ?"
                                + " WHERE push_id = ?")
                .params(JdbcRows.timestamp(now), pushId)
                .update();
    }

    public void markFailed(UUID pushId, Instant nextAttempt, String error, boolean permanent) {
        jdbc.sql(
                        "UPDATE gateway_push_notification_outbox SET status = ?, next_attempt_at ="
                                + " ?, last_error = ? WHERE push_id = ?")
                .params(
                        permanent ? "FAILED" : "PENDING",
                        JdbcRows.timestamp(nextAttempt),
                        error,
                        pushId)
                .update();
    }

    public int deleteSentBefore(Instant before) {
        return jdbc.sql(
                        "DELETE FROM gateway_push_notification_outbox WHERE status = 'SENT' AND"
                                + " sent_at < ?")
                .params(JdbcRows.timestamp(before))
                .update();
    }
}
