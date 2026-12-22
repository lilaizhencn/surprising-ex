package com.surprising.gateway.provider.repository;

import com.surprising.gateway.provider.model.GatewayModels.SecurityEmailDelivery;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 gateway_security_email_notifications；意图随业务提交，任务按可过期租约续办。 */
@Repository
public class SecurityEmailNotificationRepository {
    private final JdbcClient jdbc;

    public SecurityEmailNotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(
            String eventKey, String recipient, String subject, String body, Instant now) {
        var ids =
                jdbc.sql(
                                """
                                INSERT INTO gateway_security_email_notifications (notification_id, event_key, recipient, subject, body, next_attempt_at, created_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                                ON CONFLICT(event_key) DO UPDATE SET event_key = EXCLUDED.event_key
                                WHERE gateway_security_email_notifications.recipient = EXCLUDED.recipient
                                  AND gateway_security_email_notifications.subject = EXCLUDED.subject
                                  AND gateway_security_email_notifications.body = EXCLUDED.body
                                RETURNING notification_id
                                """)
                        .params(
                                UUID.randomUUID(),
                                eventKey,
                                recipient,
                                subject,
                                body,
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now))
                        .query(UUID.class)
                        .list();
        Guards.rejectStateIf(ids.isEmpty(), "security notification event has different content");
    }

    public List<SecurityEmailDelivery> claim(Instant now) {
        UUID lease = UUID.randomUUID();
        return jdbc.sql(
                        """
                        WITH due AS (
                            SELECT notification_id FROM gateway_security_email_notifications
                            WHERE (status = 'PENDING' AND next_attempt_at <= ?) OR (status = 'SENDING' AND lease_until <= ?)
                            ORDER BY next_attempt_at, notification_id LIMIT 1 FOR UPDATE SKIP LOCKED
                        )
                        UPDATE gateway_security_email_notifications n
                        SET status = 'SENDING', lease_id = ?, lease_until = ?, attempts = n.attempts + 1
                        FROM due WHERE n.notification_id = due.notification_id
                        RETURNING n.notification_id, n.lease_id, n.recipient, n.subject, n.body, n.attempts
                        """)
                .params(
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now),
                        lease,
                        JdbcRows.timestamp(now.plusSeconds(60)))
                .query(JdbcRows.mapperFor(SecurityEmailDelivery.class))
                .list();
    }

    public void complete(SecurityEmailDelivery delivery, Instant now) {
        jdbc.sql(
                        """
                        UPDATE gateway_security_email_notifications
                        SET status = 'SENT', sent_at = ?, lease_id = NULL, lease_until = NULL, last_failure = NULL
                        WHERE notification_id = ? AND status = 'SENDING' AND lease_id = ?
                        """)
                .params(JdbcRows.timestamp(now), delivery.notificationId(), delivery.leaseId())
                .update();
    }

    public void retry(SecurityEmailDelivery delivery, Instant nextAttempt, String failureType) {
        jdbc.sql(
                        """
                        UPDATE gateway_security_email_notifications
                        SET status = 'PENDING', next_attempt_at = ?, lease_id = NULL, lease_until = NULL, last_failure = ?
                        WHERE notification_id = ? AND status = 'SENDING' AND lease_id = ?
                        """)
                .params(
                        JdbcRows.timestamp(nextAttempt),
                        failureType,
                        delivery.notificationId(),
                        delivery.leaseId())
                .update();
    }

    public void deleteDeliveredBefore(Instant cutoff) {
        jdbc.sql(
                        """
                        DELETE FROM gateway_security_email_notifications WHERE notification_id IN (
                            SELECT notification_id FROM gateway_security_email_notifications
                            WHERE status = 'SENT' AND sent_at < ? ORDER BY sent_at, notification_id LIMIT 128)
                        """)
                .params(JdbcRows.timestamp(cutoff))
                .update();
    }
}
