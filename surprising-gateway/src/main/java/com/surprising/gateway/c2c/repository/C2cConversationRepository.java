package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cChatRows.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.jdbc.JdbcRows;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只写c2c_conversations；本人收件箱/通知信号的必要只读关联见各方法，不维护第二份消息状态。 */
@Repository
public class C2cConversationRepository {
    private final JdbcClient jdbc;

    public C2cConversationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID ensure(UUID id, long low, long high, UUID order) {
        jdbc.sql(
                        "INSERT INTO c2c_conversations(conversation_id, low_user_id, high_user_id,"
                                + " order_id) VALUES(?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(id, low, high, order)
                .update();
        return jdbc.sql(
                        "SELECT conversation_id FROM c2c_conversations WHERE low_user_id=? AND"
                            + " high_user_id=? AND order_id IS NOT DISTINCT FROM CAST(? AS uuid)")
                .params(low, high, order)
                .query(UUID.class)
                .single();
    }

    public Optional<C2cConversation> find(UUID id, boolean lock) {
        return jdbc.sql(
                        "SELECT conversation_id AS id, low_user_id AS low, high_user_id AS high,"
                                + " order_id FROM c2c_conversations WHERE conversation_id=?"
                                + (lock ? " FOR UPDATE" : ""))
                .params(id)
                .query(JdbcRows.mapperFor(C2cConversation.class))
                .optional();
    }

    public Optional<UUID> forOrder(UUID order) {
        return jdbc.sql("SELECT conversation_id FROM c2c_conversations WHERE order_id=?")
                .params(order)
                .query(UUID.class)
                .optional();
    }

    public void touch(UUID id) {
        jdbc.sql("UPDATE c2c_conversations SET updated_at=now() WHERE conversation_id=?")
                .params(id)
                .update();
    }

    public List<Inbox> page(long user, String search, int count, int offset) {
        return inbox(user, null, search, count, offset);
    }

    public Optional<Inbox> inbox(long user, UUID id) {
        return inbox(user, id, "", 1, 0).stream().findFirst();
    }

    /** 本人会话为稳定分页根，CTE先限定有界页；唯一档案/订单提供脱敏摘要，LATERAL只取最后消息及聚合未读数。 */
    private List<Inbox> inbox(long user, UUID id, String search, int count, int offset) {
        String pattern =
                "%"
                        + search.trim()
                                .replace("\\", "\\\\")
                                .replace("%", "\\%")
                                .replace("_", "\\_")
                        + "%";
        return jdbc.sql(
                        """
                        WITH page AS (
                            SELECT c.*, COALESCE(p.nickname,'用户') AS peer_nickname,
                                GREATEST(c.updated_at, COALESCE((SELECT max(e.created_at) FROM c2c_order_events e WHERE e.order_id=c.order_id), c.updated_at)) AS inbox_updated
                            FROM c2c_conversations c LEFT JOIN c2c_profiles p
                                ON p.user_id=CASE WHEN c.low_user_id=? THEN c.high_user_id ELSE c.low_user_id END
                            WHERE (c.low_user_id=? OR c.high_user_id=?) AND (CAST(? AS uuid) IS NULL OR c.conversation_id=?)
                                AND (COALESCE(p.nickname,'用户') ILIKE ? OR COALESCE(c.order_id::text,'') ILIKE ?)
                            ORDER BY inbox_updated DESC, c.conversation_id DESC LIMIT ? OFFSET ?
                        )
                        SELECT page.*, last.message_id AS last_message_id, last.text AS last_text, last.author_kind AS last_kind,
                            last.attachment_id IS NOT NULL AS last_attachment, last.created_at AS last_created_at,
                            last_ev.event_type AS last_ev_type, last_ev.created_at AS last_ev_at,
                            message_unread.total+event_unread.total AS unread_count,
                            o.order_id AS summary_order_id, o.status AS order_status, o.fiat_amount, o.price
                        FROM page
                        LEFT JOIN LATERAL(SELECT message_id, text, author_kind, attachment_id, created_at FROM c2c_messages WHERE conversation_id=page.conversation_id ORDER BY message_id DESC LIMIT 1) last ON true
                        LEFT JOIN LATERAL(SELECT event_type, created_at FROM c2c_order_events WHERE order_id=page.order_id ORDER BY event_id DESC LIMIT 1) last_ev ON true
                        LEFT JOIN c2c_orders o ON o.order_id=page.order_id
                        LEFT JOIN c2c_message_reads r ON r.conversation_id=page.conversation_id AND r.user_id=?
                        LEFT JOIN LATERAL(SELECT count(*) AS total FROM c2c_messages m WHERE m.conversation_id=page.conversation_id AND m.sender_user_id IS DISTINCT FROM ? AND m.message_id>COALESCE(r.last_message_id,0)) message_unread ON true
                        LEFT JOIN LATERAL(SELECT count(*) AS total FROM c2c_order_events e WHERE e.order_id=page.order_id AND e.actor_user_id IS DISTINCT FROM ? AND e.event_id>COALESCE(r.last_event_id,0)) event_unread ON true
                        ORDER BY page.inbox_updated DESC, page.conversation_id DESC
                        """)
                .params(user, user, user, id, id, pattern, pattern, count, offset, user, user, user)
                .query(this::readInbox)
                .list();
    }

    /** 本人持久会话为消息关联根，只生成一次只读通知水位，仅用于唤醒补拉。 */
    public String signal(long user) {
        return jdbc.sql(
                        """
                        SELECT concat_ws(':',
                            (SELECT COALESCE(max(m.message_id),0) FROM c2c_messages m JOIN c2c_conversations c ON c.conversation_id=m.conversation_id WHERE c.low_user_id=? OR c.high_user_id=?),
                            (SELECT COALESCE(max(e.event_id),0) FROM c2c_order_events e JOIN c2c_orders o ON o.order_id=e.order_id WHERE o.buyer_user_id=? OR o.seller_user_id=?),
                            (SELECT COALESCE(sum(r.revision),0) FROM c2c_message_reads r WHERE r.user_id=?),
                            (SELECT COALESCE(max(c.updated_at)::text,'') FROM c2c_conversations c WHERE c.low_user_id=? OR c.high_user_id=?))
                        """)
                .params(user, user, user, user, user, user, user)
                .query(String.class)
                .single();
    }

    private Inbox readInbox(ResultSet r, int n) throws SQLException {
        var conv =
                new C2cConversation(
                        r.getObject("conversation_id", UUID.class),
                        r.getLong("low_user_id"),
                        r.getLong("high_user_id"),
                        r.getObject("order_id", UUID.class));
        var last =
                r.getObject("last_message_id") == null
                        ? null
                        : new LastMessage(
                                r.getLong("last_message_id"),
                                r.getString("last_text"),
                                r.getString("last_kind"),
                                r.getBoolean("last_attachment"),
                                JdbcRows.toInstant(r, "last_created_at"));
        String lastEvType = r.getString("last_ev_type");
        if (lastEvType != null) {
            var lastEvAt = JdbcRows.toInstant(r, "last_ev_at");
            if (last == null || (lastEvAt != null && lastEvAt.isAfter(last.createdAt()))) {
                last = new LastMessage(0L, eventSummary(lastEvType), "SYSTEM", false, lastEvAt);
            }
        }
        var order =
                r.getObject("summary_order_id") == null
                        ? null
                        : new OrderSummary(
                                r.getObject("summary_order_id", UUID.class),
                                C2cOrderStatus.valueOf(r.getString("order_status")),
                                r.getBigDecimal("fiat_amount"),
                                r.getBigDecimal("price"));
        return new Inbox(
                conv, r.getString("peer_nickname"), last, r.getLong("unread_count"), order);
    }

    private static String eventSummary(String eventType) {
        return switch (eventType) {
            case "ORDER_CREATED" -> "订单已创建，等待付款";
            case "ESCROW_CONFIRMED" -> "资产已托管，等待付款";
            case "BUYER_MARKED_PAID" -> "买家已标记付款，等待放币";
            case "SELLER_CONFIRMED_RECEIPT" -> "卖家已确认收款并放币";
            case "BUYER_CONFIRMED_RECEIPT" -> "买家已确认收到资产";
            case "COMPLETED" -> "订单已完成放币";
            case "CANCELED" -> "订单已取消";
            case "EXPIRED" -> "订单已超时关闭";
            case "APPEAL_OPENED" -> "订单已发起申诉";
            case "APPEAL_RELEASE_APPROVED" -> "申诉裁决：已放币";
            case "APPEAL_REFUND_APPROVED" -> "申诉裁决：已退款";
            default -> "订单状态已更新";
        };
    }
}
