package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cPriceAlertTrigger;
import com.surprising.gateway.c2c.model.C2cProfileRows.Notification;
import com.surprising.jpa.JpaSqlOperations;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 只访问c2c_notifications；通知字段保持int64/标识/金额的字符串协议。 */
@Repository
public class C2cNotificationRepository {
    private final JpaSqlOperations jdbc;
    private final ObjectMapper json;

    public C2cNotificationRepository(JpaSqlOperations jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insertPriceAlerts(List<C2cPriceAlertTrigger> alerts) {
        if (alerts.isEmpty()) return;
        jdbc.batchUpdate(
                "INSERT INTO c2c_notifications(user_id, kind, entity_id, details) VALUES(?,"
                    + " 'PRICE_ALERT', ?, jsonb_build_object('marketId', CAST(? AS text), 'asset',"
                    + " CAST(? AS text), 'fiat', CAST(? AS text), 'side', CAST(? AS text),"
                    + " 'targetPrice', CAST(? AS text)))",
                alerts.stream()
                        .map(a ->
                                new Object[] {
                                    a.userId(),
                                    a.id(),
                                    a.marketId().toString(),
                                    a.asset(),
                                    a.fiat(),
                                    a.side(),
                                    a.targetPrice().toPlainString()
                                })
                        .toList());
    }

    public void insertOrderEvent(long userId, UUID orderId, String status, String message) {
        jdbc.update(
                "INSERT INTO c2c_notifications(user_id, kind, entity_id, details) VALUES(?,"
                    + " 'ORDER_STATUS', ?, jsonb_build_object('orderId', CAST(? AS text), 'status',"
                    + " CAST(? AS text), 'message', CAST(? AS text)))",
                userId,
                orderId,
                orderId.toString(),
                status,
                message);
    }

    public List<Notification> byUser(long userId, Long before, int count) {
        return jdbc.query(
                "SELECT * FROM c2c_notifications WHERE user_id=? AND (CAST(? AS bigint) IS NULL OR"
                        + " notification_id<?) ORDER BY notification_id DESC LIMIT ?",
                (r, n) ->
                        new Notification(
                                r.getLong("notification_id"),
                                r.getString("kind"),
                                r.getObject("entity_id", UUID.class),
                                json.readTree(r.getString("details")),
                                r.getTimestamp("read_at") != null,
                                JpaSqlOperations.toInstant(r, "created_at")),
                userId,
                before,
                before,
                count);
    }

    public long unreadCount(long userId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM c2c_notifications WHERE user_id=? AND read_at IS NULL",
                Long.class,
                userId);
    }

    public void readThrough(long userId, long through) {
        jdbc.update(
                "UPDATE c2c_notifications SET read_at=now() WHERE user_id=? AND read_at IS NULL AND"
                        + " notification_id<=?",
                userId,
                through);
    }
}
