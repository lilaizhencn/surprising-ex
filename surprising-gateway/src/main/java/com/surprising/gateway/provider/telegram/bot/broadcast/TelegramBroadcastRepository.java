package com.surprising.gateway.provider.telegram.bot.broadcast;

import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
public class TelegramBroadcastRepository {
    private static final String SELECT_BROADCAST =
            "SELECT broadcast_id, status, recipient_count, sent_count, failed_count, body_html,"
                    + " created_at, finished_at, error FROM gateway_telegram_broadcasts";
    private static final long CHAT_RECHECK_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_REMEMBERED_CHATS = 4096;
    private final JdbcClient jdbc;
    private final LongSupplier nanoTime;
    private final ConcurrentHashMap<String, RememberedChat> rememberedChats =
            new ConcurrentHashMap<>();

    private record RememberedChat(long chatId, long checkedAt) {}

    @Autowired
    public TelegramBroadcastRepository(JdbcClient jdbc) {
        this(jdbc, System::nanoTime);
    }

    TelegramBroadcastRepository(JdbcClient jdbc, LongSupplier nanoTime) {
        this.jdbc = jdbc;
        this.nanoTime = nanoTime;
    }

    public void rememberChat(String subject, long chatId) {
        long now = nanoTime.getAsLong();
        var prev = rememberedChats.get(subject);
        if (prev != null && prev.chatId() == chatId && now - prev.checkedAt() < CHAT_RECHECK_NANOS)
            return;
        jdbc.sql(
                        "INSERT INTO gateway_telegram_chats(subject, chat_id, updated_at) VALUES"
                            + " (?, ?, now()) ON CONFLICT (subject) DO UPDATE SET chat_id ="
                            + " EXCLUDED.chat_id, updated_at = now() WHERE"
                            + " gateway_telegram_chats.chat_id IS DISTINCT FROM EXCLUDED.chat_id")
                .params(subject, chatId)
                .update();
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            if (rememberedChats.size() >= MAX_REMEMBERED_CHATS) rememberedChats.clear();
            rememberedChats.put(subject, new RememberedChat(chatId, now));
        }
    }

    public long insert(long createdBy, String bodyHtml) {
        Long id =
                jdbc.sql(
                                "INSERT INTO gateway_telegram_broadcasts(body_html, status,"
                                        + " recipient_count, created_by) VALUES (?, 'QUEUED', 0, ?)"
                                        + " RETURNING broadcast_id")
                        .params(bodyHtml, createdBy)
                        .query(Long.class)
                        .single();
        Guards.rejectStateIf(id == null, "broadcast id was not returned");
        return id;
    }

    public int copyRecipients(long broadcastId) {
        return jdbc.sql(
                        """
                        INSERT INTO gateway_telegram_broadcast_recipients(broadcast_id, subject, user_id, chat_id, status)
                        SELECT ?, i.subject, i.user_id, COALESCE(c.chat_id, CASE WHEN i.subject ~ '^[0-9]{1,18}$' THEN i.subject::bigint END), 'PENDING'
                          FROM gateway_telegram_identities i LEFT JOIN gateway_telegram_chats c ON c.subject = i.subject
                         WHERE COALESCE(c.chat_id, CASE WHEN i.subject ~ '^[0-9]{1,18}$' THEN i.subject::bigint END) IS NOT NULL\
                        """)
                .params(broadcastId)
                .update();
    }

    public BroadcastRow require(long broadcastId) {
        return jdbc.sql(SELECT_BROADCAST + " WHERE broadcast_id = ?")
                .params(broadcastId)
                .query(JdbcRows.mapperFor(BroadcastRow.class))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("broadcast not found"));
    }

    public List<BroadcastRow> list() {
        return jdbc.sql(SELECT_BROADCAST + " ORDER BY broadcast_id DESC LIMIT 30")
                .query(JdbcRows.mapperFor(BroadcastRow.class))
                .list();
    }

    public void releaseStaleClaims() {
        jdbc.sql(
                        "UPDATE gateway_telegram_broadcast_recipients SET status = 'PENDING',"
                            + " claimed_at = NULL WHERE status = 'SENDING' AND claimed_at < now() -"
                            + " interval '2 minutes'")
                .update();
    }

    @Transactional
    public List<PendingSend> claim(int limit) {
        return jdbc.sql(
                        """
                        WITH picked AS (SELECT broadcast_id, subject FROM gateway_telegram_broadcast_recipients WHERE status = 'PENDING' ORDER BY broadcast_id, subject LIMIT ? FOR UPDATE SKIP LOCKED),
                        updated AS (UPDATE gateway_telegram_broadcast_recipients r SET status = 'SENDING', claimed_at = now() FROM picked WHERE r.broadcast_id = picked.broadcast_id AND r.subject = picked.subject RETURNING r.broadcast_id, r.subject, r.chat_id)
                        SELECT u.broadcast_id, u.subject, u.chat_id, b.body_html AS html FROM updated u JOIN gateway_telegram_broadcasts b ON b.broadcast_id = u.broadcast_id\
                        """)
                .params(limit)
                .query(JdbcRows.mapperFor(PendingSend.class))
                .list();
    }

    public void complete(long broadcastId, String subject, String status, String error) {
        jdbc.sql(
                        "UPDATE gateway_telegram_broadcast_recipients SET status = ?, error = ?,"
                            + " claimed_at = NULL WHERE broadcast_id = ? AND subject = ? AND status"
                            + " = 'SENDING'")
                .params(status, error, broadcastId, subject)
                .update();
    }

    public void seedCounts(long broadcastId, int recipientCount) {
        jdbc.sql(
                        "UPDATE gateway_telegram_broadcasts SET recipient_count = ?, status = ?,"
                                + " finished_at = CASE WHEN ? = 0 THEN now() ELSE NULL END WHERE"
                                + " broadcast_id = ?")
                .params(
                        recipientCount,
                        recipientCount == 0 ? "COMPLETED" : "QUEUED",
                        recipientCount,
                        broadcastId)
                .update();
    }

    public void failOutstanding(String error) {
        jdbc.sql(
                        "UPDATE gateway_telegram_broadcast_recipients SET status = 'FAILED', error"
                                + " = ?, claimed_at = NULL WHERE status IN ('PENDING', 'SENDING')")
                .params(error)
                .update();
        jdbc.sql(
                        "UPDATE gateway_telegram_broadcasts b SET failed_count = (SELECT count(*)"
                            + " FROM gateway_telegram_broadcast_recipients r WHERE r.broadcast_id ="
                            + " b.broadcast_id AND r.status = 'FAILED'), status = 'COMPLETED',"
                            + " error = ?, finished_at = COALESCE(b.finished_at, now()) WHERE"
                            + " b.status IN ('QUEUED', 'SENDING')")
                .params(error)
                .update();
    }

    @Transactional
    public void refresh(long broadcastId) {
        jdbc.sql(
                        "SELECT broadcast_id FROM gateway_telegram_broadcasts WHERE broadcast_id ="
                                + " ? FOR UPDATE")
                .params(broadcastId)
                .query(Long.class)
                .single();
        jdbc.sql(
                        """
                        UPDATE gateway_telegram_broadcasts b
                           SET sent_count = c.sent, failed_count = c.failed,
                               status = CASE WHEN c.outstanding > 0 THEN 'SENDING' ELSE 'COMPLETED' END,
                               finished_at = CASE WHEN c.outstanding > 0 THEN NULL ELSE COALESCE(b.finished_at, now()) END
                          FROM (SELECT count(*) FILTER (WHERE status = 'SENT') AS sent, count(*) FILTER (WHERE status = 'FAILED') AS failed,
                                       count(*) FILTER (WHERE status IN ('PENDING', 'SENDING')) AS outstanding
                                  FROM gateway_telegram_broadcast_recipients WHERE broadcast_id = ?) c WHERE b.broadcast_id = ?\
                        """)
                .params(broadcastId, broadcastId)
                .update();
    }

    public record BroadcastRow(
            long broadcastId,
            String status,
            int recipientCount,
            int sentCount,
            int failedCount,
            String bodyHtml,
            Instant createdAt,
            Instant finishedAt,
            String error) {}

    public record PendingSend(long broadcastId, String subject, long chatId, String html) {}
}
